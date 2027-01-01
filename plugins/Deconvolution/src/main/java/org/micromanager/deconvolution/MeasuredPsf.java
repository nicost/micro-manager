package org.micromanager.deconvolution;

import java.util.Arrays;

/**
 * A measured point spread function, such as the image of a bead much smaller than the
 * resolution of the microscope, made ready for deconvolution: without background, with
 * its center on a voxel, and on the sampling grid of the data.
 */
final class MeasuredPsf implements PsfModel {
   /** Largest difference in sampling that is left alone, as a fraction. */
   static final double SAMPLING_TOLERANCE = 0.01;

   private final Psf psf_;
   private final String description_;

   private MeasuredPsf(Psf psf, String description) {
      psf_ = psf;
      description_ = description;
   }

   /**
    * Prepares a measured PSF.
    *
    * @param raw         the measurement; when its pixel size or z step is not known (0),
    *                    that of the data is assumed
    * @param pixelSizeUm pixel size of the data to deconvolve
    * @param zStepUm     z step of the data to deconvolve
    * @param name        where the measurement came from, for the log
    * @throws IllegalArgumentException when the measurement is empty
    */
   static MeasuredPsf prepare(Psf raw, double pixelSizeUm, double zStepUm, String name) {
      final float[][] planes = new float[raw.nz][];
      for (int z = 0; z < raw.nz; z++) {
         planes[z] = raw.planes[z].clone();
      }
      subtractBackground(planes, raw.ny, raw.nx);
      final double[] center = center(planes, raw.nz, raw.ny, raw.nx);

      // Size of a voxel of the result, in voxels of the measurement.
      double stepXy = raw.pixelSizeUm > 0.0 ? pixelSizeUm / raw.pixelSizeUm : 1.0;
      double stepZ = raw.zStepUm > 0.0 ? zStepUm / raw.zStepUm : 1.0;
      if (Math.abs(stepXy - 1.0) <= SAMPLING_TOLERANCE) {
         stepXy = 1.0;
      }
      if (Math.abs(stepZ - 1.0) <= SAMPLING_TOLERANCE) {
         stepZ = 1.0;
      }
      // As far from the center as the measurement reaches in both directions.
      final int halfZ = (int) Math.floor(Math.min(center[0], raw.nz - 1 - center[0]) / stepZ);
      final int halfY = (int) Math.floor(Math.min(center[1], raw.ny - 1 - center[1]) / stepXy);
      final int halfX = (int) Math.floor(Math.min(center[2], raw.nx - 1 - center[2]) / stepXy);
      if (halfY < 1 || halfX < 1) {
         throw new IllegalArgumentException("The measured point spread function is too small,"
               + " or its brightest spot is at the edge of the image");
      }
      final int nz = 2 * Math.max(halfZ, 0) + 1;
      final int ny = 2 * halfY + 1;
      final int nx = 2 * halfX + 1;
      final float[][] result = new float[nz][ny * nx];
      for (int z = 0; z < nz; z++) {
         final double sz = center[0] + (z - nz / 2) * stepZ;
         for (int y = 0; y < ny; y++) {
            final double sy = center[1] + (y - ny / 2) * stepXy;
            for (int x = 0; x < nx; x++) {
               final double sx = center[2] + (x - nx / 2) * stepXy;
               result[z][y * nx + x] = Math.max(0.0f,
                     Psf.sample(planes, raw.nz, raw.ny, raw.nx, sz, sy, sx));
            }
         }
      }
      final Psf psf = new Psf(nz, ny, nx, result, pixelSizeUm, zStepUm);
      psf.normalize();
      final boolean resampled = stepXy != 1.0 || stepZ != 1.0;
      return new MeasuredPsf(psf, "measured PSF " + name + " (" + nz + " x " + ny + " x " + nx
            + " voxels" + (resampled ? String.format(", resampled from %.4g um pixels and"
            + " %.4g um z steps", raw.pixelSizeUm, raw.zStepUm) : "") + ")");
   }

   /**
    * The prepared measurement, with its center in the middle of the stack.
    */
   Psf psf() {
      return psf_;
   }

   @Override
   public void fillPlane(int planeOffset, int ny, int nx, float[] plane) {
      Arrays.fill(plane, 0, ny * nx, 0.0f);
      final int z = planeOffset + psf_.nz / 2;
      if (z < 0 || z >= psf_.nz) {
         return;
      }
      final float[] source = psf_.planes[z];
      for (int y = 0; y < ny; y++) {
         final int sy = PsfModel.signedOffset(y, ny) + psf_.ny / 2;
         if (sy < 0 || sy >= psf_.ny) {
            continue;
         }
         for (int x = 0; x < nx; x++) {
            final int sx = PsfModel.signedOffset(x, nx) + psf_.nx / 2;
            if (sx >= 0 && sx < psf_.nx) {
               plane[y * nx + x] = source[sy * psf_.nx + sx];
            }
         }
      }
   }

   @Override
   public String description() {
      return description_;
   }

   /**
    * Subtracts the background, taken to be the median of the voxels along the four sides
    * of the planes, and sets what is below it to 0.
    */
   static void subtractBackground(float[][] planes, int ny, int nx) {
      final int border = Math.max(1, Math.min(ny, nx) / 16);
      final float[] values = new float[planes.length * ny * nx];
      int count = 0;
      for (float[] plane : planes) {
         for (int y = 0; y < ny; y++) {
            final boolean edgeRow = y < border || y >= ny - border;
            for (int x = 0; x < nx; x++) {
               if (edgeRow || x < border || x >= nx - border) {
                  values[count++] = plane[y * nx + x];
               }
            }
         }
      }
      final float background = median(values, count);
      for (float[] plane : planes) {
         for (int i = 0; i < plane.length; i++) {
            plane[i] = Math.max(0.0f, plane[i] - background);
         }
      }
   }

   /**
    * The median of the first count values; reorders the array.
    */
   static float median(float[] values, int count) {
      if (count < 1) {
         return 0.0f;
      }
      Arrays.sort(values, 0, count);
      return values[count / 2];
   }

   /**
    * The center of the brightest spot of a stack without background: the center of mass
    * of what is above half the maximum, in the neighborhood of the brightest voxel.
    *
    * @return plane, row and column, counting from 0
    */
   static double[] center(float[][] planes, int nz, int ny, int nx) {
      // The brightest voxel after averaging over 3 x 3 pixels, which suppresses noise.
      double best = -1.0;
      int bz = 0;
      int by = 0;
      int bx = 0;
      for (int z = 0; z < nz; z++) {
         for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
               final double v = boxSum(planes[z], ny, nx, y, x, 1);
               if (v > best) {
                  best = v;
                  bz = z;
                  by = y;
                  bx = x;
               }
            }
         }
      }
      final double half = 0.5 * planes[bz][by * nx + bx];
      final int reachXy = 3;
      final int reachZ = 2;
      double sum = 0.0;
      double sumZ = 0.0;
      double sumY = 0.0;
      double sumX = 0.0;
      for (int z = Math.max(0, bz - reachZ); z <= Math.min(nz - 1, bz + reachZ); z++) {
         for (int y = Math.max(0, by - reachXy); y <= Math.min(ny - 1, by + reachXy); y++) {
            for (int x = Math.max(0, bx - reachXy); x <= Math.min(nx - 1, bx + reachXy); x++) {
               final double w = planes[z][y * nx + x] - half;
               if (w > 0.0) {
                  sum += w;
                  sumZ += w * z;
                  sumY += w * y;
                  sumX += w * x;
               }
            }
         }
      }
      if (!(sum > 0.0)) {
         return new double[] {bz, by, bx};
      }
      return new double[] {sumZ / sum, sumY / sum, sumX / sum};
   }

   /**
    * Sum of the pixels within the given reach of a pixel.
    */
   static double boxSum(float[] plane, int ny, int nx, int y, int x, int reach) {
      double sum = 0.0;
      for (int yy = Math.max(0, y - reach); yy <= Math.min(ny - 1, y + reach); yy++) {
         for (int xx = Math.max(0, x - reach); xx <= Math.min(nx - 1, x + reach); xx++) {
            sum += plane[yy * nx + xx];
         }
      }
      return sum;
   }
}
