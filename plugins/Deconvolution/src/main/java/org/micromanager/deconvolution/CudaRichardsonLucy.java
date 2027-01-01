package org.micromanager.deconvolution;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.micromanager.cuda.CudaContext;
import org.micromanager.cuda.CudaDriver;
import org.micromanager.cuda.CudaException;
import org.micromanager.cuda.CudaFft;

/**
 * The arithmetic of {@link RichardsonLucy} on an NVIDIA GPU, using the CUDA driver API
 * through the classes in org.micromanager.cuda.  Carries out the same steps as
 * {@link CpuRichardsonLucy}, with the kernels of decon_kernels.cu.
 *
 * <p>Use {@link #isAvailable()} before anything else: it is false (and never throws) on
 * machines without an NVIDIA driver, without a CUDA capable device, or when the
 * precompiled kernels are not part of the build.
 *
 * <p>An instance owns a CUDA context and the GPU memory for stacks of one size.  Use it
 * from one thread at a time.
 */
final class CudaRichardsonLucy implements RichardsonLucy.Backend {
   private static final String PTX_RESOURCE =
         "/org/micromanager/deconvolution/decon_kernels.ptx";
   private static final String[] FUNCTION_NAMES = {
      "decon_fill", "decon_accelerate", "decon_load", "decon_scale", "decon_multiply",
      "decon_split", "decon_ratios", "decon_consensus", "decon_update",
      "decon_divergence_sums", "decon_change_sums"};
   /** Threads per block of the kernels that add up; DECON_SUM_THREADS in decon_kernels.cu. */
   private static final int SUM_THREADS = 256;
   /** Number of blocks at most of the kernels that add up. */
   private static final int MAX_SUM_BLOCKS = 4096;
   /**
    * Bytes per voxel on the GPU: the images of the backend, and as much as a complex image
    * again for the Fourier transform to work in.
    */
   static final long BYTES_PER_VOXEL = RichardsonLucy.BYTES_PER_VOXEL + 8;

   // Set when the driver does not accept our kernels, see openContext().
   private static String kernelsUnusableReason_ = null;

   private final RichardsonLucy.Geometry g_;
   private final long voxels_;
   private final int planeSize_;
   private final CudaContext context_;
   private final CudaFft fft_;
   private final long perSumBlock_;
   private final int sumBlocks_;
   // device memory, named as the images of CpuRichardsonLucy
   private long data_ = 0;
   private long guess_ = 0;
   private long previous_ = 0;
   private long start_ = 0;
   private long change_ = 0;
   private long previousChange_ = 0;
   private long otf_ = 0;
   private long a_ = 0;
   private long b_ = 0;
   private long sums_ = 0;
   private PsfModel psf_;

   // ------------------------------------------------------------------------------------
   // Static part: detection of CUDA
   // ------------------------------------------------------------------------------------

   /**
    * Whether stacks can be deconvolved with CUDA on this computer.  Never throws.
    */
   static synchronized boolean isAvailable() {
      try {
         return CudaDriver.isAvailable() && kernelsPresent() && kernelsUnusableReason_ == null;
      } catch (LinkageError e) {
         return false;
      }
   }

   /**
    * Human readable explanation why CUDA can not be used, empty String when it can.
    */
   static synchronized String unavailableReason() {
      try {
         if (!CudaDriver.isAvailable()) {
            return CudaDriver.unavailableReason();
         }
      } catch (LinkageError e) {
         // the CUDA library of Micro-Manager (Cuda.jar) or JNA is missing
         return "CUDA not usable: " + e;
      }
      if (!kernelsPresent()) {
         return "CUDA GPU found, but the CUDA kernels of the Deconvolution plugin "
               + "(decon_kernels.ptx) are not included in this build";
      }
      return kernelsUnusableReason_ == null ? "" : kernelsUnusableReason_;
   }

   /**
    * Names of the CUDA devices, prefixed with their index (for instance
    * "0: NVIDIA RTX A4000").  Empty when CUDA is unavailable.
    */
   static synchronized List<String> deviceNames() {
      try {
         if (kernelsPresent()) {
            return CudaDriver.deviceNames();
         }
      } catch (LinkageError e) {
         // see unavailableReason()
      }
      return Collections.emptyList();
   }

   /**
    * Translates a name as returned by {@link #deviceNames()} into a device index.
    *
    * @param name device name, may be null
    * @return index of the device, 0 (the first device) if the name is not known
    */
   static int deviceIndex(String name) {
      return Math.max(deviceNames().indexOf(name), 0);
   }

   private static boolean kernelsPresent() {
      return CudaRichardsonLucy.class.getResource(PTX_RESOURCE) != null;
   }

   private static synchronized void markKernelsUnusable(String reason) {
      kernelsUnusableReason_ = reason;
   }

   /**
    * Creates a CUDA context on the given device and loads the kernels of this plugin.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @return the context, to be closed by the caller
    * @throws IOException when CUDA is not available, or the context or kernels can not
    *                     be created
    */
   static CudaContext openContext(int deviceIndex) throws IOException {
      if (!isAvailable()) {
         throw new IOException(unavailableReason());
      }
      final CudaContext context = new CudaContext(deviceIndex);
      boolean success = false;
      try {
         context.loadModule(CudaDriver.readKernels(CudaRichardsonLucy.class, PTX_RESOURCE),
               FUNCTION_NAMES);
         success = true;
         return context;
      } catch (CudaException e) {
         final int code = e.code();
         if (!e.getMessage().contains("cuModuleLoadData")) {
            throw e;
         }
         final String message = "The CUDA kernels of the Deconvolution plugin can not be"
               + " loaded on " + context.deviceName() + " (" + CudaDriver.errorName(code)
               + ").  The NVIDIA driver may be too old for these kernels.";
         if (code == 200 || code == 218 || code == 222) {
            // The driver does not accept our kernels.  That will not change, so do
            // no longer offer CUDA (isAvailable() returns false from now on).
            markKernelsUnusable(message);
         }
         throw new CudaException(message, code);
      } finally {
         if (!success) {
            context.close();
         }
      }
   }

   // ------------------------------------------------------------------------------------
   // Instance
   // ------------------------------------------------------------------------------------

   /**
    * Prepares the deconvolution of stacks of one size.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @param allowCufft  false to use the FFT kernels of Micro-Manager even when cuFFT is
    *                    present
    * @throws IOException when CUDA is not available or does not have enough memory
    */
   CudaRichardsonLucy(int deviceIndex, RichardsonLucy.Geometry geometry, boolean allowCufft)
         throws IOException {
      g_ = geometry;
      voxels_ = g_.paddedVoxels();
      planeSize_ = g_.paddedPlaneSize();
      perSumBlock_ = Math.max(SUM_THREADS, (voxels_ + MAX_SUM_BLOCKS - 1) / MAX_SUM_BLOCKS);
      sumBlocks_ = (int) ((voxels_ + perSumBlock_ - 1) / perSumBlock_);
      context_ = openContext(deviceIndex);
      CudaFft fft = null;
      boolean success = false;
      try {
         final long needed = BYTES_PER_VOXEL * voxels_;
         final long free = context_.freeMemory();
         if (needed > free) {
            final double gb = 1024.0 * 1024.0 * 1024.0;
            throw new IOException(String.format("not enough GPU memory on %s for %s:"
                  + " about %.1f GB is needed and %.1f GB is free", context_.deviceName(),
                  g_, needed / gb, free / gb));
         }
         // cuFFT advises to create the plan before allocating memory
         fft = new CudaFft(context_, g_.paddedNz, g_.paddedNy, g_.paddedNx, allowCufft);
         data_ = context_.alloc(4L * voxels_);
         guess_ = context_.alloc(4L * voxels_);
         previous_ = context_.alloc(4L * voxels_);
         start_ = context_.alloc(4L * voxels_);
         change_ = context_.alloc(4L * voxels_);
         previousChange_ = context_.alloc(4L * voxels_);
         otf_ = context_.alloc(8L * voxels_);
         a_ = context_.alloc(8L * voxels_);
         b_ = context_.alloc(8L * voxels_);
         sums_ = context_.alloc(4L * 10 * sumBlocks_);
         success = true;
      } finally {
         if (!success) {
            // closing the context releases everything that was allocated in it
            context_.close();
         }
      }
      fft_ = fft;
   }

   @Override
   public RichardsonLucy.Geometry geometry() {
      return g_;
   }

   /**
    * Name of the GPU and how Fourier transforms are carried out, for the log.
    */
   @Override
   public String description() {
      return "CUDA on " + context_.deviceName() + ", " + fft_.method();
   }

   /** For tests. */
   CudaFft fft() {
      return fft_;
   }

   /**
    * Destroys the CUDA context, which releases all GPU memory of this instance.
    */
   @Override
   public void close() {
      psf_ = null;
      if (fft_ != null) {
         fft_.close();
      }
      context_.close();
   }

   private void launch(String name, Object... args) throws IOException {
      CudaFft.launch(context_, name, voxels_, args);
   }

   @Override
   public void setPsf(PsfModel psf) throws IOException {
      if (psf == psf_) {
         return;
      }
      psf_ = null;
      // The PSF goes to the GPU plane by plane, through the image "start", which is not
      // in use between deconvolutions.
      final float[] plane = new float[planeSize_];
      double sum = 0.0;
      for (int z = 0; z < g_.paddedNz; z++) {
         psf.fillPlane(PsfModel.signedOffset(z, g_.paddedNz), g_.paddedNy, g_.paddedNx,
               plane);
         for (int i = 0; i < planeSize_; i++) {
            final float v = plane[i] > 0.0f ? plane[i] : 0.0f;
            plane[i] = v;
            sum += v;
         }
         context_.upload(start_, 4L * planeSize_ * z, plane);
      }
      if (!(sum > 0.0) || Double.isInfinite(sum)) {
         throw new IllegalArgumentException("The point spread function is empty");
      }
      launch("decon_load", otf_, start_, voxels_);
      fft_.transform(otf_, true);
      launch("decon_scale", otf_, voxels_, (float) (1.0 / sum));
      psf_ = psf;
   }

   @Override
   public double setData(float[][] slices, float offset, float photonsPerCount)
         throws IOException {
      if (slices.length != g_.nz) {
         throw new IllegalArgumentException("Unexpected number of slices");
      }
      for (float[] slice : slices) {
         if (slice == null || slice.length != g_.ny * g_.nx) {
            throw new IllegalArgumentException("Unexpected image size");
         }
      }
      final float[] plane = new float[planeSize_];
      double sum = 0.0;
      for (int z = 0; z < g_.paddedNz; z++) {
         sum += RichardsonLucy.paddedPlane(slices[g_.sourceSlice(z)], g_, offset,
               photonsPerCount, plane);
         context_.upload(data_, 4L * planeSize_ * z, plane);
      }
      return sum / voxels_;
   }

   @Override
   public void start(float value) throws IOException {
      launch("decon_fill", guess_, voxels_, value);
      launch("decon_fill", previous_, voxels_, value);
      launch("decon_fill", change_, voxels_, 0.0f);
      launch("decon_fill", previousChange_, voxels_, 0.0f);
   }

   @Override
   public void accelerate(float alpha) throws IOException {
      launch("decon_accelerate", start_, guess_, previous_, voxels_, alpha);
   }

   @Override
   public void predict() throws IOException {
      launch("decon_load", a_, start_, voxels_);
      convolve(a_, 0);
   }

   /**
    * Multiplies the Fourier transform of an image by that of the PSF (mode 0), by its
    * complex conjugate (mode 1) or by its squared magnitude (mode 2).
    */
   private void convolve(long image, int mode) throws IOException {
      fft_.transform(image, true);
      launch("decon_multiply", image, otf_, voxels_, mode, (float) (1.0 / voxels_));
      fft_.transform(image, false);
   }

   @Override
   public void split(int key) throws IOException {
      launch("decon_split", b_, data_, voxels_, key);
   }

   @Override
   public double[] divergenceSums() throws IOException {
      context_.launch("decon_divergence_sums", new int[] {sumBlocks_, 1, 1},
            new int[] {SUM_THREADS, 1, 1}, a_, b_, data_, sums_, voxels_, perSumBlock_);
      return downloadSums(5);
   }

   /** Adds up what the blocks of a kernel that adds up left in sums_. */
   private double[] downloadSums(int count) throws IOException {
      final float[] parts = new float[2 * count * sumBlocks_];
      context_.download(sums_, 0, parts);
      final double[] result = new double[count];
      for (int block = 0; block < sumBlocks_; block++) {
         for (int k = 0; k < count; k++) {
            final int i = 2 * (block * count + k);
            result[k] += (double) parts[i] + (double) parts[i + 1];
         }
      }
      return result;
   }

   @Override
   public void ratios(boolean split) throws IOException {
      launch("decon_ratios", a_, b_, data_, voxels_, split ? 1 : 0);
      convolve(a_, 1);
   }

   @Override
   public void consensus() throws IOException {
      launch("decon_consensus", b_, a_, voxels_);
      convolve(b_, 2);
   }

   @Override
   public void update(boolean consensus) throws IOException {
      final long oldPrevious = previous_;
      previous_ = guess_;
      guess_ = start_;
      start_ = oldPrevious;
      final long oldChange = previousChange_;
      previousChange_ = change_;
      change_ = oldChange;
      launch("decon_update", guess_, change_, a_, b_, voxels_, consensus ? 1 : 0);
   }

   @Override
   public double[] changeProducts() throws IOException {
      context_.launch("decon_change_sums", new int[] {sumBlocks_, 1, 1},
            new int[] {SUM_THREADS, 1, 1}, change_, previousChange_, sums_, voxels_,
            perSumBlock_);
      return downloadSums(2);
   }

   @Override
   public float[][] result(boolean previous) throws IOException {
      final long source = previous ? previous_ : guess_;
      final float[][] result = new float[g_.nz][];
      final float[] plane = new float[planeSize_];
      for (int z = 0; z < g_.nz; z++) {
         context_.download(source, 4L * planeSize_ * (z + g_.padZ), plane);
         result[z] = RichardsonLucy.cropPlane(plane, g_);
      }
      return result;
   }
}
