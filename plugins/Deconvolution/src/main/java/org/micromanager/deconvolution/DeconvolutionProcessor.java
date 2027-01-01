package org.micromanager.deconvolution;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import org.micromanager.PropertyMap;
import org.micromanager.PropertyMaps;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorContext;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.PixelType;
import org.micromanager.data.internal.PropertyKey;

/**
 * Passes all images through unchanged and, for each complete z-stack, writes the
 * deconvolved stack to a separate datastore, as 32-bit images in photons.
 *
 * <p>Stacks are collected and deconvolved as a whole, on a thread of their own.
 * Deconvolution takes many times longer than acquiring a stack: when it can not keep up,
 * the acquisition is slowed down rather than letting images pile up in memory.</p>
 *
 * <p>When asked for in the settings and possible on this computer, stacks are deconvolved
 * on an NVIDIA GPU (see {@link CudaRichardsonLucy}).  Should the GPU fail, the stack at
 * hand and all later ones are deconvolved on the CPU.</p>
 */
class DeconvolutionProcessor implements Processor {
   /** Images waiting for deconvolution before the acquisition is held up. */
   private static final int QUEUE_CAPACITY = 32;
   private static final long CLEANUP_TIMEOUT_HOURS = 24;

   private final PropertyMap settings_;
   private final Studio studio_;
   private final DeconvolutionFactory factory_;
   private final DeconvolutionOutputManager outputManager_;
   private final ThreadPoolExecutor executor_;

   // Set from the summary metadata; read by the worker thread.
   private volatile SummaryMetadata summary_;
   private volatile boolean disabled_ = false;
   private volatile boolean aborted_ = false;
   private volatile Consumer<String> statusListener_;

   // The fields below are used by the worker thread only.
   private boolean initialized_ = false;
   private int nSlices_;
   private int width_;
   private int height_;
   private double pixelSizeUm_;
   private double zStepUm_;
   /** Channel index to process, or -1 for all channels. */
   private int channelIndex_ = -1;
   private List<String> channelNames_;
   private List<String> outputChannelNames_;
   private RichardsonLucy.Geometry geometry_;
   private RichardsonLucy.Settings rlSettings_;
   private Datastore store_;
   private final Map<Coords, Stack> stacks_ = new HashMap<>();
   private int stacksDone_ = 0;
   // Closed by cleanup(), after the worker thread has stopped.
   private CudaRichardsonLucy cuda_;
   private CpuRichardsonLucy cpu_;

   /** The slices of one z-stack collected so far. */
   private static final class Stack {
      final float[][] slices;
      final Coords[] coords;
      final Metadata[] metadata;
      int count = 0;

      Stack(int nSlices) {
         slices = new float[nSlices][];
         coords = new Coords[nSlices];
         metadata = new Metadata[nSlices];
      }
   }

   DeconvolutionProcessor(PropertyMap settings, Studio studio, DeconvolutionFactory factory,
                          DeconvolutionOutputManager outputManager) {
      settings_ = settings;
      studio_ = studio;
      factory_ = factory;
      outputManager_ = outputManager;
      // One worker thread and a bounded queue: when deconvolution can not keep up,
      // submitting blocks, which slows the pipeline down instead of accumulating images
      // without limit.
      executor_ = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            r -> {
               Thread t = new Thread(r, "Deconvolution");
               t.setDaemon(true);
               return t;
            },
            (r, executor) -> {
               try {
                  executor.getQueue().put(r);
               } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
               }
            });
   }

   /**
    * Has the given listener told what the processor is doing, in a few words.  The
    * listener is called on the thread that deconvolves.
    */
   void setStatusListener(Consumer<String> listener) {
      statusListener_ = listener;
   }

   /**
    * Ends the deconvolution at hand as soon as possible and skips what is waiting.
    * Images still pass through.
    */
   void abort() {
      aborted_ = true;
      disabled_ = true;
   }

   private void status(String text) {
      final Consumer<String> listener = statusListener_;
      if (listener != null) {
         listener.accept(text);
      }
   }

   @Override
   public SummaryMetadata processSummaryMetadata(SummaryMetadata summary) {
      summary_ = summary;
      return summary;
   }

   @Override
   public void processImage(Image image, ProcessorContext context) {
      context.outputImage(image);
      if (disabled_ || executor_.isShutdown()) {
         return;
      }
      if (summary_ == null) {
         summary_ = context.getSummaryMetadata();
      }
      if (image.getNumComponents() != 1 || !(image.getRawPixels() instanceof byte[]
            || image.getRawPixels() instanceof short[]
            || image.getRawPixels() instanceof float[])) {
         return;
      }
      executor_.execute(() -> {
         try {
            handleImage(image);
         } catch (Throwable t) { // includes OutOfMemoryError
            disable("Deconvolution failed and is switched off for this acquisition: " + t, t);
         }
      });
   }

   /** Reports a problem once and stops deconvolving; images still pass through. */
   private void disable(String message, Throwable t) {
      if (!disabled_) {
         disabled_ = true;
         stacks_.clear();
         if (t != null) {
            studio_.logs().logError(t instanceof Exception
                  ? (Exception) t : new RuntimeException(t), message);
         }
         studio_.logs().showError(message);
      }
   }

   /**
    * Switches deconvolution off before telling the user why, so that the acquisition is
    * not held up while the message is on screen.
    *
    * @return false, for use in initialize()
    */
   private boolean fail(String message) {
      disabled_ = true;
      studio_.logs().showError(message);
      return false;
   }

   private void handleImage(Image image) throws IOException {
      if (disabled_) {
         return;
      }
      if (!initialized_) {
         initialized_ = true;
         if (!initialize(image)) {
            disabled_ = true;
            return;
         }
      }
      final Coords coords = image.getCoords();
      if (channelIndex_ >= 0 && coords.getC() != channelIndex_) {
         return;
      }
      if (image.getWidth() != width_ || image.getHeight() != height_) {
         return;
      }
      final int z = coords.getZ();
      if (z < 0 || z >= nSlices_) {
         return;
      }
      final Coords key = coords.copyRemovingAxes(Coords.Z);
      Stack stack = stacks_.get(key);
      if (stack == null) {
         stack = new Stack(nSlices_);
         stacks_.put(key, stack);
      }
      if (stack.slices[z] != null) {
         throw new IllegalStateException("Slice " + z + " was already added");
      }
      stack.slices[z] = toFloat(image);
      stack.coords[z] = coords;
      stack.metadata[z] = image.getMetadata();
      stack.count++;
      if (stack.count == nSlices_) {
         stacks_.remove(key);
         final float[][] result = deconvolve(stack.slices, key);
         for (int i = 0; result != null && i < nSlices_ && !disabled_; i++) {
            output(result[i], stack.coords[i], stack.metadata[i]);
         }
      }
   }

   /**
    * Deconvolves a complete stack: on the GPU, or else on the CPU.
    *
    * @param key coordinates of the stack (without z)
    * @return the deconvolved slices, or null when the deconvolution was ended by
    *         {@link #abort}
    */
   private float[][] deconvolve(float[][] slices, Coords key) throws IOException {
      final int channel = Math.max(key.getC(), 0);
      final String channelName = channel < channelNames_.size()
            ? channelNames_.get(channel) : "";
      final PsfModel psf = factory_.getPsf(channelName, geometry_, pixelSizeUm_, zStepUm_);
      final String label = "stack " + (stacksDone_ + 1) + " (" + key + ")";
      final RichardsonLucy.Progress progress = iteration -> {
         status("Deconvolving " + label + ", iteration " + (iteration + 1));
         return !aborted_;
      };
      final long start = System.currentTimeMillis();
      RichardsonLucy.Result result = null;
      RichardsonLucy.Backend used = cuda_;
      boolean done = false;
      if (cuda_ != null) {
         try {
            result = RichardsonLucy.run(cuda_, slices, psf, rlSettings_, progress);
            done = true;
         } catch (IOException | RuntimeException | LinkageError e) {
            cudaFailed(e);
         }
      }
      if (!done) {
         if (cpu_ == null) {
            final String problem = memoryProblem(geometry_);
            if (problem != null) {
               disable(problem, null);
               return null;
            }
            cpu_ = new CpuRichardsonLucy(geometry_);
         }
         used = cpu_;
         result = RichardsonLucy.run(cpu_, slices, psf, rlSettings_, progress);
      }
      if (result == null) {
         return null;
      }
      stacksDone_++;
      studio_.logs().logMessage(String.format("Deconvolution: %s with %s on %s: %d"
            + " iterations in %.1f s (%s)", label, psf.description(), used.description(),
            result.iterations, (System.currentTimeMillis() - start) / 1000.0,
            result.converged ? "more iterations would not improve the result"
                  : rlSettings_.gradientConsensus ? "the maximum number of iterations"
                  : "as asked for"));
      return result.slices;
   }

   /**
    * Prepares deconvolution on the GPU.  When that is not possible, the reason is logged
    * and the CPU is used.
    */
   private void openCuda() {
      if (!CudaRichardsonLucy.isAvailable()) {
         studio_.logs().logMessage("Deconvolution: CUDA not available ("
               + CudaRichardsonLucy.unavailableReason() + "), using the CPU.");
         return;
      }
      try {
         cuda_ = new CudaRichardsonLucy(CudaRichardsonLucy.deviceIndex(
               settings_.getString(DeconvolutionPlugin.CUDA_DEVICE, null)), geometry_, true);
         studio_.logs().logMessage("Deconvolution: using " + cuda_.description());
      } catch (IOException | RuntimeException | LinkageError e) {
         studio_.logs().logMessage("Deconvolution: CUDA can not be used (" + e.getMessage()
               + "), using the CPU.");
      }
   }

   /** Gives up on the GPU for the rest of this acquisition. */
   private void cudaFailed(Throwable t) {
      studio_.logs().logError(t instanceof Exception ? (Exception) t : new RuntimeException(t),
            "Deconvolution with CUDA failed, continuing on the CPU.");
      closeCuda();
   }

   private void closeCuda() {
      final CudaRichardsonLucy cuda = cuda_;
      cuda_ = null;
      if (cuda != null) {
         try {
            cuda.close();
         } catch (RuntimeException | LinkageError e) {
            studio_.logs().logError(e instanceof Exception
                  ? (Exception) e : new RuntimeException(e),
                  "Deconvolution: closing CUDA failed.");
         }
      }
   }

   /**
    * Reads the acquisition and plugin settings.  Runs on the worker thread when the first
    * image arrives.
    *
    * @return false when there is nothing to deconvolve; the reason has been logged or
    *         shown.
    */
   private boolean initialize(Image image) {
      final SummaryMetadata summary = summary_;
      if (summary == null) {
         studio_.logs().logMessage("Deconvolution: no summary metadata, not deconvolving.");
         return false;
      }
      nSlices_ = summary.getIntendedDimensions().getZ();
      if (nSlices_ < 2) {
         // Snap, live, or an acquisition without z-stack: nothing to do.
         studio_.logs().logMessage("Deconvolution: no z-stack, not deconvolving.");
         return false;
      }
      width_ = image.getWidth();
      height_ = image.getHeight();

      // Pixel size and z step always come from the acquisition itself.
      final Double pixelSizeFromImage = image.getMetadata().getPixelSizeUm();
      pixelSizeUm_ = pixelSizeFromImage == null ? 0.0 : pixelSizeFromImage;
      if (!(pixelSizeUm_ > 0.0)) {
         return fail("The images have no pixel size, which the Deconvolution plugin needs.\n"
               + "Please run the pixel size calibration (Devices > Pixel Size Calibration)"
               + " before using the Deconvolution plugin.");
      }
      final Double zStepFromSummary = summary.getZStepUm();
      zStepUm_ = zStepFromSummary == null ? 0.0 : Math.abs(zStepFromSummary);
      if (!(zStepUm_ > 0.0)) {
         return fail("Deconvolution: the acquisition does not record its z step,"
               + " so its z-stacks can not be deconvolved.");
      }

      // Channel selection.
      final String channel = settings_.getString(DeconvolutionPlugin.CHANNEL, "");
      channelNames_ = summary.getChannelNameList();
      if (channelNames_ == null) {
         channelNames_ = Collections.emptyList();
      }
      channelIndex_ = -1;
      if (!channel.isEmpty()) {
         channelIndex_ = channelNames_.indexOf(channel);
         if (channelIndex_ < 0 && channelNames_.size() > 1) {
            return fail("Deconvolution: channel \"" + channel
                  + "\" is not part of this acquisition.");
         }
         // With a single (possibly unnamed) channel there is no ambiguity:
         // process it, whatever it is called.
      }
      outputChannelNames_ = new ArrayList<>();
      if (channelIndex_ >= 0) {
         outputChannelNames_.add(channelNames_.get(channelIndex_));
      } else {
         outputChannelNames_.addAll(channelNames_);
      }
      if (outputChannelNames_.isEmpty()) {
         outputChannelNames_.add("Deconvolved");
      }

      try {
         rlSettings_ = new RichardsonLucy.Settings(
               settings_.getDouble(DeconvolutionPlugin.CAMERA_OFFSET,
                     DeconvolutionPlugin.DEFAULT_CAMERA_OFFSET),
               settings_.getDouble(DeconvolutionPlugin.PHOTONS_PER_COUNT,
                     DeconvolutionPlugin.DEFAULT_PHOTONS_PER_COUNT),
               settings_.getBoolean(DeconvolutionPlugin.GRADIENT_CONSENSUS, true),
               (int) Math.round(settings_.getDouble(DeconvolutionPlugin.MAX_ITERATIONS,
                     DeconvolutionPlugin.DEFAULT_MAX_ITERATIONS)),
               settings_.getBoolean(DeconvolutionPlugin.STOP_WHEN_EITHER, true),
               Math.round(settings_.getDouble(DeconvolutionPlugin.SEED, 0.0)));
         geometry_ = DeconvolutionFactory.geometry(settings_, nSlices_, height_, width_,
               pixelSizeUm_, zStepUm_);
      } catch (IllegalArgumentException e) {
         return fail("Deconvolution: " + e.getMessage());
      }
      if (settings_.getBoolean(DeconvolutionPlugin.USE_CUDA, false)) {
         openCuda();
      }
      if (cuda_ == null) {
         // Check before allocating: running out of memory half-way would leave the
         // whole application short of memory.
         final String problem = memoryProblem(geometry_);
         if (problem != null) {
            return fail(problem);
         }
      }
      studio_.logs().logMessage(String.format("Deconvolution: stacks of %s, pixel size"
            + " %.4g um, z step %.4g um", geometry_, pixelSizeUm_, zStepUm_));
      return true;
   }

   /**
    * Compares the memory that deconvolution on the CPU needs with what is free.
    *
    * @return a message for the user, or null when there is enough memory
    */
   private static String memoryProblem(RichardsonLucy.Geometry g) {
      if (g.paddedVoxels() >= CpuRichardsonLucy.MAX_VOXELS) {
         return "Deconvolution: stacks of " + g + " are too large to deconvolve on the CPU."
               + "\nUse a smaller region of interest or fewer slices.";
      }
      final long needed = RichardsonLucy.BYTES_PER_VOXEL * g.paddedVoxels();
      final Runtime runtime = Runtime.getRuntime();
      long available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
      if (needed > available) {
         // Unreferenced data still counts as used until it is collected.
         System.gc();
         available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
      }
      if (needed <= available) {
         return null;
      }
      final double gb = 1024.0 * 1024.0 * 1024.0;
      return String.format("Deconvolution: not enough memory for stacks of %s:\n"
            + "about %.1f GB is needed and %.1f GB is free.\n"
            + "Use a smaller region of interest or fewer slices, or give Micro-Manager"
            + " more memory\n(Edit > Options > Memory & Threads in the ImageJ window).",
            g, needed / gb, available / gb);
   }

   /** Converts 8 or 16 bit or floating point grayscale pixels to float. */
   static float[] toFloat(Image image) {
      final Object raw = image.getRawPixels();
      final float[] result;
      if (raw instanceof short[]) {
         final short[] pixels = (short[]) raw;
         result = new float[pixels.length];
         for (int i = 0; i < pixels.length; i++) {
            result[i] = pixels[i] & 0xffff;
         }
      } else if (raw instanceof byte[]) {
         final byte[] pixels = (byte[]) raw;
         result = new float[pixels.length];
         for (int i = 0; i < pixels.length; i++) {
            result[i] = pixels[i] & 0xff;
         }
      } else if (raw instanceof float[]) {
         result = ((float[]) raw).clone();
      } else {
         throw new IllegalArgumentException("Unsupported pixel type");
      }
      return result;
   }

   /**
    * Creates a 32-bit image.
    *
    * @param pixels   the width * height values, row after row
    * @param metadata metadata of an image to copy
    */
   static Image floatImage(float[] pixels, int width, int height, Coords coords,
                           Metadata metadata) {
      final PropertyMap format = PropertyMaps.builder()
            .putInteger(PropertyKey.WIDTH.key(), width)
            .putInteger(PropertyKey.HEIGHT.key(), height)
            .putString(PropertyKey.PIXEL_TYPE.key(), PixelType.GRAY32.toString())
            .build();
      return new DefaultImage(pixels, format, coords, metadata);
   }

   /**
    * Writes one deconvolved slice to the output datastore, creating it when needed.
    *
    * @param imageCoords   coordinates of the corresponding slice of the input
    * @param inputMetadata metadata of the input image to copy
    */
   private void output(float[] pixels, Coords imageCoords, Metadata inputMetadata)
         throws IOException {
      if (store_ == null) {
         store_ = outputManager_.createStoreAndDisplay(settings_, summary_,
               outputChannelNames_, nSlices_);
         if (store_ == null) {
            disabled_ = true;
            return;
         }
      }
      Coords coords = imageCoords;
      if (channelIndex_ >= 0) {
         coords = coords.copyBuilder().c(0).build();
      }
      store_.putImage(floatImage(pixels, width_, height_, coords,
            inputMetadata.copyBuilderWithNewUUID().build()));
   }

   @Override
   public void cleanup(ProcessorContext context) {
      executor_.shutdown();
      try {
         if (!executor_.awaitTermination(CLEANUP_TIMEOUT_HOURS, TimeUnit.HOURS)) {
            studio_.logs().logError("Deconvolution did not finish in time.");
            aborted_ = true;
            executor_.shutdownNow();
         }
      } catch (InterruptedException e) {
         aborted_ = true;
         executor_.shutdownNow();
         Thread.currentThread().interrupt();
      }
      // The worker has stopped, so its fields can be used here.
      if (!stacks_.isEmpty()) {
         if (!aborted_) {
            studio_.logs().logMessage("Deconvolution: " + stacks_.size()
                  + " incomplete z-stack(s) were not deconvolved.");
         }
         stacks_.clear();
      }
      closeCuda();
      if (cpu_ != null) {
         cpu_.close();
         cpu_ = null;
      }
      final Datastore store = store_;
      if (store != null) {
         try {
            store.freeze();
            if (store.getNumImages() == 0) {
               SwingUtilities.invokeLater(() -> {
                  outputManager_.closeViewerFor(store);
                  studio_.displays().closeDisplaysFor(store);
                  try {
                     store.close();
                  } catch (IOException e) {
                     studio_.logs().logError(e);
                  }
               });
            }
         } catch (IOException e) {
            studio_.logs().logError(e);
         }
      }
   }
}
