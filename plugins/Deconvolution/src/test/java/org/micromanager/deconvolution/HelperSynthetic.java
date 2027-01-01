package org.micromanager.deconvolution;

import java.util.Arrays;
import java.util.Random;
import org.jtransforms.fft.FloatFFT_3D;

/**
 * Synthetic data for the tests: objects, their blurred images, and photon noise.
 */
final class HelperSynthetic {
   static final double PIXEL_SIZE_UM = 0.1;
   static final double Z_STEP_UM = 0.25;

   private HelperSynthetic() {
   }

   /**
    * A theoretical PSF of a 1.2 NA water objective on the sampling of the tests.
    */
   static TheoreticalPsf.Radial psf(TheoreticalPsf.Modality modality) {
      return TheoreticalPsf.compute(new TheoreticalPsf.Parameters(modality, 1.2, 1.33, 0.52,
            0.488, 0.5, 2.0, PIXEL_SIZE_UM, Z_STEP_UM, 20, 40));
   }

   /**
    * An object of points and two nearby lines on a weak background.
    *
    * @param brightness photons of a point; the lines have a quarter of that per voxel
    */
   static float[][] object(int nz, int ny, int nx, float brightness, long seed) {
      final Random random = new Random(seed);
      final float[][] object = new float[nz][ny * nx];
      for (float[] plane : object) {
         Arrays.fill(plane, brightness / 1500.0f);
      }
      for (int i = 0; i < 30; i++) {
         object[2 + random.nextInt(nz - 4)][(4 + random.nextInt(ny - 8)) * nx + 4
               + random.nextInt(nx - 8)] += brightness;
      }
      for (int x = 10; x < nx - 10; x++) {
         object[nz / 2][(ny / 3 + x / 4) * nx + x] += brightness / 4.0f;
         object[nz / 2][(ny / 3 + 4 + x / 4) * nx + x] += brightness / 4.0f;
      }
      return object;
   }

   /**
    * The image of an object: blurred with the PSF, as if the object continues as uniform
    * background outside the stack.
    *
    * @param outside value of the object outside the stack
    */
   static float[][] blur(float[][] object, int ny, int nx, PsfModel psf, float outside) {
      final int nz = object.length;
      final int bz = RichardsonLucy.fastSize(2 * nz);
      final int by = RichardsonLucy.fastSize(ny + 32);
      final int bx = RichardsonLucy.fastSize(nx + 32);
      final int oz = (bz - nz) / 2;
      final int oy = (by - ny) / 2;
      final int ox = (bx - nx) / 2;
      final float[] big = new float[2 * bz * by * bx];
      for (int i = 0; i < big.length; i += 2) {
         big[i] = outside;
      }
      for (int z = 0; z < nz; z++) {
         for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
               big[2 * (((z + oz) * by + y + oy) * bx + x + ox)] = object[z][y * nx + x];
            }
         }
      }
      final float[] otf = new float[2 * bz * by * bx];
      final float[] plane = new float[by * bx];
      double sum = 0.0;
      for (int z = 0; z < bz; z++) {
         psf.fillPlane(PsfModel.signedOffset(z, bz), by, bx, plane);
         for (int i = 0; i < by * bx; i++) {
            otf[2 * (z * by * bx + i)] = plane[i];
            sum += plane[i];
         }
      }
      final FloatFFT_3D fft = new FloatFFT_3D(bz, by, bx);
      fft.complexForward(big);
      fft.complexForward(otf);
      for (int i = 0; i < big.length; i += 2) {
         final float re = big[i] * otf[i] - big[i + 1] * otf[i + 1];
         final float im = big[i] * otf[i + 1] + big[i + 1] * otf[i];
         big[i] = (float) (re / sum);
         big[i + 1] = (float) (im / sum);
      }
      fft.complexInverse(big, true);
      final float[][] image = new float[nz][ny * nx];
      for (int z = 0; z < nz; z++) {
         for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
               image[z][y * nx + x] = Math.max(0.0f,
                     big[2 * (((z + oz) * by + y + oy) * bx + x + ox)]);
            }
         }
      }
      return image;
   }

   /**
    * What a camera makes of an image in photons: photon noise, a gain and an offset.
    *
    * @param photonsPerCount photons per camera count
    * @param offset          camera counts without light
    */
   static float[][] camera(float[][] photons, float photonsPerCount, float offset,
                           long seed) {
      final Random random = new Random(seed);
      final float[][] counts = new float[photons.length][];
      for (int z = 0; z < photons.length; z++) {
         counts[z] = new float[photons[z].length];
         for (int i = 0; i < counts[z].length; i++) {
            counts[z][i] = offset + poisson(random, photons[z][i]) / photonsPerCount;
         }
      }
      return counts;
   }

   static int poisson(Random random, double mean) {
      if (mean > 50.0) {
         return (int) Math.max(0.0,
               Math.rint(mean + Math.sqrt(mean) * random.nextGaussian()));
      }
      final double limit = Math.exp(-mean);
      double product = 1.0;
      int count = 0;
      do {
         count++;
         product *= random.nextDouble();
      } while (product > limit);
      return count - 1;
   }

   /** Root of the mean squared difference of two stacks. */
   static double rmsDifference(float[][] a, float[][] b) {
      double sum = 0.0;
      long count = 0;
      for (int z = 0; z < a.length; z++) {
         for (int i = 0; i < a[z].length; i++) {
            final double d = a[z][i] - b[z][i];
            sum += d * d;
            count++;
         }
      }
      return Math.sqrt(sum / count);
   }

   static double sum(float[][] stack) {
      double sum = 0.0;
      for (float[] plane : stack) {
         for (float v : plane) {
            sum += v;
         }
      }
      return sum;
   }
}
