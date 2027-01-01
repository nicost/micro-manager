package org.micromanager.deconvolution;

/**
 * A point spread function as a stack of images, as it is measured, shown and saved: with
 * its center in the middle of the stack, at plane nz / 2, row ny / 2 and column nx / 2
 * (counting from 0).
 */
final class Psf {
   final int nz;
   final int ny;
   final int nx;
   /** The planes, each ny * nx values row after row. */
   final float[][] planes;
   /** Size of a pixel in microns; 0 when not known. */
   final double pixelSizeUm;
   /** Distance between planes in microns; 0 when not known. */
   final double zStepUm;

   Psf(int nz, int ny, int nx, float[][] planes, double pixelSizeUm, double zStepUm) {
      if (nz < 1 || ny < 1 || nx < 1 || planes.length != nz) {
         throw new IllegalArgumentException("Point spread function has no voxels");
      }
      for (float[] plane : planes) {
         if (plane == null || plane.length != ny * nx) {
            throw new IllegalArgumentException("Planes of different sizes");
         }
      }
      this.nz = nz;
      this.ny = ny;
      this.nx = nx;
      this.planes = planes;
      this.pixelSizeUm = pixelSizeUm;
      this.zStepUm = zStepUm;
   }

   /**
    * Samples a model on a stack of the given size, for display or saving.  The values of
    * the result add up to 1.
    *
    * @param nz number of planes
    * @param ny number of rows
    * @param nx number of columns
    */
   static Psf render(PsfModel model, int nz, int ny, int nx, double pixelSizeUm,
                     double zStepUm) {
      final float[][] planes = new float[nz][ny * nx];
      final float[] wrapped = new float[ny * nx];
      for (int z = 0; z < nz; z++) {
         model.fillPlane(z - nz / 2, ny, nx, wrapped);
         for (int y = 0; y < ny; y++) {
            final int sy = Math.floorMod(y - ny / 2, ny);
            for (int x = 0; x < nx; x++) {
               planes[z][y * nx + x] = wrapped[sy * nx + Math.floorMod(x - nx / 2, nx)];
            }
         }
      }
      final Psf result = new Psf(nz, ny, nx, planes, pixelSizeUm, zStepUm);
      result.normalize();
      return result;
   }

   double sum() {
      double sum = 0.0;
      for (float[] plane : planes) {
         for (float v : plane) {
            sum += v;
         }
      }
      return sum;
   }

   /**
    * Scales the values such that they add up to 1.
    *
    * @throws IllegalArgumentException when the values add up to nothing
    */
   void normalize() {
      final double sum = sum();
      if (!(sum > 0.0) || Double.isInfinite(sum)) {
         throw new IllegalArgumentException("The point spread function is empty");
      }
      final float scale = (float) (1.0 / sum);
      for (float[] plane : planes) {
         for (int i = 0; i < plane.length; i++) {
            plane[i] *= scale;
         }
      }
   }

   /**
    * The value at a position between voxels, by linear interpolation; 0 outside the stack.
    *
    * @param z plane, counting from 0
    * @param y row
    * @param x column
    */
   float sample(double z, double y, double x) {
      return sample(planes, nz, ny, nx, z, y, x);
   }

   /**
    * As {@link #sample(double, double, double)}, for any stack.
    */
   static float sample(float[][] planes, int nz, int ny, int nx, double z, double y,
                       double x) {
      final int z0 = (int) Math.floor(z);
      final int y0 = (int) Math.floor(y);
      final int x0 = (int) Math.floor(x);
      final double fz = z - z0;
      final double fy = y - y0;
      final double fx = x - x0;
      double result = 0.0;
      for (int dz = 0; dz < 2; dz++) {
         final int zz = z0 + dz;
         final double wz = dz == 0 ? 1.0 - fz : fz;
         if (zz < 0 || zz >= nz || wz == 0.0) {
            continue;
         }
         for (int dy = 0; dy < 2; dy++) {
            final int yy = y0 + dy;
            final double wy = dy == 0 ? 1.0 - fy : fy;
            if (yy < 0 || yy >= ny || wy == 0.0) {
               continue;
            }
            for (int dx = 0; dx < 2; dx++) {
               final int xx = x0 + dx;
               final double wx = dx == 0 ? 1.0 - fx : fx;
               if (xx >= 0 && xx < nx) {
                  result += wz * wy * wx * planes[zz][yy * nx + xx];
               }
            }
         }
      }
      return (float) result;
   }
}
