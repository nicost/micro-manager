package org.micromanager.deconvolution;

import java.util.Arrays;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;
import org.jtransforms.fft.FloatFFT_3D;

/**
 * The arithmetic of {@link RichardsonLucy} on the CPU, with Fourier transforms by
 * JTransforms.  The loops over voxels run on all cores, plane by plane.
 *
 * <p>Complex images hold pairs of floats (real, imaginary).  {@link CudaRichardsonLucy}
 * and the kernels in decon_kernels.cu carry out the same steps on the GPU: keep them in
 * step with this class.
 */
final class CpuRichardsonLucy implements RichardsonLucy.Backend {
   /** Java arrays hold 2^31 - 1 elements at most, and a complex image takes 2 per voxel. */
   static final long MAX_VOXELS = 1L << 30;

   private final RichardsonLucy.Geometry g_;
   private final int voxels_;
   private final int planeSize_;
   private final FloatFFT_3D fft_;
   /** Recorded image in photons. */
   private final float[] data_;
   private float[] guess_;
   private float[] previous_;
   /** Starting point of the step at hand; turns into the guess. */
   private float[] start_;
   private float[] change_;
   private float[] previousChange_;
   /** Fourier transform of the PSF. */
   private final float[] otf_;
   private final float[] a_;
   private final float[] b_;
   private PsfModel psf_;

   /**
    * Allocates the images.
    *
    * @throws IllegalArgumentException when the padded stack is too large for Java arrays
    */
   CpuRichardsonLucy(RichardsonLucy.Geometry geometry) {
      g_ = geometry;
      if (g_.paddedVoxels() >= MAX_VOXELS) {
         throw new IllegalArgumentException("The stack is too large to deconvolve on the"
               + " CPU: " + g_ + " is more than " + MAX_VOXELS + " voxels");
      }
      voxels_ = (int) g_.paddedVoxels();
      planeSize_ = g_.paddedPlaneSize();
      data_ = new float[voxels_];
      guess_ = new float[voxels_];
      previous_ = new float[voxels_];
      start_ = new float[voxels_];
      change_ = new float[voxels_];
      previousChange_ = new float[voxels_];
      otf_ = new float[2 * voxels_];
      a_ = new float[2 * voxels_];
      b_ = new float[2 * voxels_];
      fft_ = new FloatFFT_3D(g_.paddedNz, g_.paddedNy, g_.paddedNx);
   }

   @Override
   public RichardsonLucy.Geometry geometry() {
      return g_;
   }

   @Override
   public String description() {
      return "CPU";
   }

   @Override
   public void close() {
      psf_ = null;
   }

   /** Runs the action for every plane of the padded stack, on all cores. */
   private void forPlanes(IntConsumer action) {
      IntStream.range(0, g_.paddedNz).parallel().forEach(action);
   }

   @Override
   public void setPsf(PsfModel psf) {
      if (psf == psf_) {
         return;
      }
      psf_ = null;
      final double[] sums = new double[g_.paddedNz];
      forPlanes(z -> {
         final float[] plane = new float[planeSize_];
         psf.fillPlane(PsfModel.signedOffset(z, g_.paddedNz), g_.paddedNy, g_.paddedNx,
               plane);
         final int base = 2 * z * planeSize_;
         double sum = 0.0;
         for (int i = 0; i < planeSize_; i++) {
            final float v = plane[i] > 0.0f ? plane[i] : 0.0f;
            otf_[base + 2 * i] = v;
            otf_[base + 2 * i + 1] = 0.0f;
            sum += v;
         }
         sums[z] = sum;
      });
      double sum = 0.0;
      for (double s : sums) {
         sum += s;
      }
      if (!(sum > 0.0) || Double.isInfinite(sum)) {
         throw new IllegalArgumentException("The point spread function is empty");
      }
      fft_.complexForward(otf_);
      final float scale = (float) (1.0 / sum);
      forPlanes(z -> {
         final int base = 2 * z * planeSize_;
         for (int i = base; i < base + 2 * planeSize_; i++) {
            otf_[i] *= scale;
         }
      });
      psf_ = psf;
   }

   @Override
   public double setData(float[][] slices, float offset, float photonsPerCount) {
      if (slices.length != g_.nz) {
         throw new IllegalArgumentException("Unexpected number of slices");
      }
      for (float[] slice : slices) {
         if (slice == null || slice.length != g_.ny * g_.nx) {
            throw new IllegalArgumentException("Unexpected image size");
         }
      }
      final double[] sums = new double[g_.paddedNz];
      forPlanes(z -> {
         final float[] plane = new float[planeSize_];
         sums[z] = RichardsonLucy.paddedPlane(slices[g_.sourceSlice(z)], g_, offset,
               photonsPerCount, plane);
         System.arraycopy(plane, 0, data_, z * planeSize_, planeSize_);
      });
      double sum = 0.0;
      for (double s : sums) {
         sum += s;
      }
      return sum / voxels_;
   }

   @Override
   public void start(float value) {
      Arrays.fill(guess_, value);
      Arrays.fill(previous_, value);
      Arrays.fill(change_, 0.0f);
      Arrays.fill(previousChange_, 0.0f);
   }

   @Override
   public void accelerate(float alpha) {
      final float[] guess = guess_;
      final float[] previous = previous_;
      final float[] start = start_;
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            final float v = guess[i] + alpha * (guess[i] - previous[i]);
            start[i] = v > 0.0f ? v : 0.0f;
         }
      });
   }

   @Override
   public void predict() {
      final float[] start = start_;
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            a_[2 * i] = start[i];
            a_[2 * i + 1] = 0.0f;
         }
      });
      convolve(a_, 0);
   }

   /**
    * Multiplies the Fourier transform of an image by that of the PSF (mode 0), by its
    * complex conjugate (mode 1: blurs with the mirrored PSF) or by its squared magnitude
    * (mode 2: both).
    */
   private void convolve(float[] image, int mode) {
      fft_.complexForward(image);
      final float scale = (float) (1.0 / voxels_);
      forPlanes(z -> {
         final int base = 2 * z * planeSize_;
         for (int i = base; i < base + 2 * planeSize_; i += 2) {
            final float re = image[i];
            final float im = image[i + 1];
            final float hr = otf_[i];
            final float hi = otf_[i + 1];
            if (mode == 0) {
               image[i] = (re * hr - im * hi) * scale;
               image[i + 1] = (re * hi + im * hr) * scale;
            } else if (mode == 1) {
               image[i] = (re * hr + im * hi) * scale;
               image[i + 1] = (im * hr - re * hi) * scale;
            } else {
               final float h2 = (hr * hr + hi * hi) * scale;
               image[i] = re * h2;
               image[i + 1] = im * h2;
            }
         }
      });
      fft_.complexInverse(image, false);
   }

   @Override
   public void split(int key) {
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            b_[2 * i] = PhotonSplit.split(data_[i], key, i);
            b_[2 * i + 1] = 0.0f;
         }
      });
   }

   @Override
   public double[] divergenceSums() {
      final double[][] sums = new double[g_.paddedNz][5];
      forPlanes(z -> {
         final double[] s = sums[z];
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            final float prediction = a_[2 * i];
            final double p = (prediction > 0.0f ? prediction : 0.0f)
                  + RichardsonLucy.DIVERGENCE_FLOOR;
            final float half1 = b_[2 * i];
            final double q1 = half1 + RichardsonLucy.DIVERGENCE_FLOOR;
            final double q2 = (data_[i] - half1) + RichardsonLucy.DIVERGENCE_FLOOR;
            final double logP = Math.log(p);
            s[0] += p;
            s[1] += q1;
            s[2] += q2;
            s[3] += p * (logP - Math.log(q1));
            s[4] += p * (logP - Math.log(q2));
         }
      });
      return total(sums, 5);
   }

   private static double[] total(double[][] sums, int count) {
      final double[] result = new double[count];
      for (double[] s : sums) {
         for (int k = 0; k < count; k++) {
            result[k] += s[k];
         }
      }
      return result;
   }

   @Override
   public void ratios(boolean split) {
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            final float prediction = a_[2 * i];
            final float p = (prediction > 0.0f ? prediction : 0.0f)
                  + RichardsonLucy.RATIO_FLOOR;
            if (split) {
               // The two halves travel together as real and imaginary part.  Half the
               // prediction is what to expect of half the photons.
               final float half1 = b_[2 * i];
               a_[2 * i] = half1 / (0.5f * p);
               a_[2 * i + 1] = (data_[i] - half1) / (0.5f * p);
            } else {
               a_[2 * i] = data_[i] / p;
               a_[2 * i + 1] = 0.0f;
            }
         }
      });
      convolve(a_, 1);
   }

   @Override
   public void consensus() {
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            // positive where both halves want to change the guess in the same direction
            b_[2 * i] = (a_[2 * i] - 1.0f) * (a_[2 * i + 1] - 1.0f);
            b_[2 * i + 1] = 0.0f;
         }
      });
      convolve(b_, 2);
   }

   @Override
   public void update(boolean consensus) {
      final float[] oldPrevious = previous_;
      previous_ = guess_;
      guess_ = start_;
      start_ = oldPrevious;
      final float[] oldChange = previousChange_;
      previousChange_ = change_;
      change_ = oldChange;
      final float[] guess = guess_;
      final float[] change = change_;
      forPlanes(z -> {
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            final float start = guess[i];
            float next;
            if (consensus) {
               next = start * (0.5f * (a_[2 * i] + a_[2 * i + 1]));
               if (b_[2 * i] < 0.0f) {
                  next = start;
               }
            } else {
               next = start * a_[2 * i];
            }
            next = next > 0.0f ? next : 0.0f;
            change[i] = next - start;
            guess[i] = next;
         }
      });
   }

   @Override
   public double[] changeProducts() {
      final float[] change = change_;
      final float[] previousChange = previousChange_;
      final double[][] sums = new double[g_.paddedNz][2];
      forPlanes(z -> {
         final double[] s = sums[z];
         final int base = z * planeSize_;
         for (int i = base; i < base + planeSize_; i++) {
            final double c = previousChange[i];
            s[0] += change[i] * c;
            s[1] += c * c;
         }
      });
      return total(sums, 2);
   }

   @Override
   public float[][] result(boolean previous) {
      final float[] source = previous ? previous_ : guess_;
      final float[][] result = new float[g_.nz][];
      final float[] plane = new float[planeSize_];
      for (int z = 0; z < g_.nz; z++) {
         System.arraycopy(source, (z + g_.padZ) * planeSize_, plane, 0, planeSize_);
         result[z] = RichardsonLucy.cropPlane(plane, g_);
      }
      return result;
   }
}
