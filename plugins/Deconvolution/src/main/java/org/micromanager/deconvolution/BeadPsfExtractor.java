package org.micromanager.deconvolution;

import java.util.ArrayList;
import java.util.List;

/**
 * Distills a point spread function from a z-stack of a field of beads that are much
 * smaller than the resolution of the microscope: finds the beads, leaves out those that
 * can not be trusted, lines the others up and averages them.
 */
final class BeadPsfExtractor {
   /** Candidates must exceed the background by this many times the noise. */
   private static final double NOISE_FACTOR = 10.0;
   /** And by this fraction of the brightest spot. */
   private static final double PEAK_FRACTION = 0.05;
   /** Beads are used when their brightness is within these factors of the median. */
   private static final double MIN_BRIGHTNESS = 0.6;
   private static final double MAX_BRIGHTNESS = 1.6;
   private static final int MAX_SAMPLES = 1000000;

   private BeadPsfExtractor() {
   }

   /**
    * What was found.
    */
   static final class Result {
      /** The average bead, its values adding up to 1; null when no bead could be used. */
      final Psf psf;
      final int candidates;
      final int nearEdge;
      final int nearNeighbor;
      final int saturated;
      final int oddBrightness;
      final int used;

      Result(Psf psf, int candidates, int nearEdge, int nearNeighbor, int saturated,
             int oddBrightness, int used) {
         this.psf = psf;
         this.candidates = candidates;
         this.nearEdge = nearEdge;
         this.nearNeighbor = nearNeighbor;
         this.saturated = saturated;
         this.oddBrightness = oddBrightness;
         this.used = used;
      }

      /**
       * The numbers in words, for the user.
       */
      String summary() {
         return "Found " + candidates + " bright spot(s), used " + used + ".\nLeft out: "
               + nearEdge + " too close to the edge of the stack, " + nearNeighbor
               + " too close to another spot,\n" + saturated + " saturated, " + oddBrightness
               + " much brighter or dimmer than most.";
      }
   }

   private static final class Bead {
      final int z;
      final int y;
      final int x;
      float[][] box;
      double brightness;

      Bead(int z, int y, int x) {
         this.z = z;
         this.y = y;
         this.x = x;
      }
   }

   /**
    * Extracts the PSF.
    *
    * @param stack       the slices, each ny * nx values row after row
    * @param pixelSizeUm pixel size of the stack, recorded in the result
    * @param zStepUm     z step of the stack, recorded in the result
    * @param halfXy      pixels to keep on all sides of the center of a bead
    * @param halfZ       planes to keep above and below the center of a bead
    * @param saturation  camera value at which pixels are saturated; 0 when not known
    */
   static Result extract(float[][] stack, int ny, int nx, double pixelSizeUm, double zStepUm,
                         int halfXy, int halfZ, float saturation) {
      final int nz = stack.length;
      if (halfXy < 2 || halfZ < 0 || 2 * halfXy + 1 > Math.min(ny, nx)
            || 2 * halfZ + 1 > nz) {
         throw new IllegalArgumentException("The size asked for the point spread function"
               + " does not fit in the stack");
      }
      // Background and noise of the whole stack, from a sample of its voxels.
      final long total = (long) nz * ny * nx;
      final int stride = (int) Math.max(1L, total / MAX_SAMPLES);
      final float[] sample = new float[(int) (total / stride) + 1];
      int count = 0;
      for (long i = 0; i < total; i += stride) {
         sample[count++] = stack[(int) (i / (ny * nx))][(int) (i % (ny * nx))];
      }
      final float background = MeasuredPsf.median(sample, count);
      for (int i = 0; i < count; i++) {
         sample[i] = Math.abs(sample[i] - background);
      }
      final double noise = 1.4826 * MeasuredPsf.median(sample, count);

      // Brightest value along z of every pixel, after averaging over 3 x 3 pixels, and the
      // slice where it is found.
      final float[] projection = new float[ny * nx];
      final int[] slice = new int[ny * nx];
      final float[] smooth = new float[ny * nx];
      float peak = Float.NEGATIVE_INFINITY;
      for (int z = 0; z < nz; z++) {
         smooth3x3(stack[z], ny, nx, smooth);
         for (int i = 0; i < ny * nx; i++) {
            if (z == 0 || smooth[i] > projection[i]) {
               projection[i] = smooth[i];
               slice[i] = z;
            }
            peak = Math.max(peak, smooth[i]);
         }
      }
      final double threshold = background
            + Math.max(NOISE_FACTOR * noise, PEAK_FRACTION * (peak - background));

      // Candidates: pixels above the threshold that are the brightest of their surroundings.
      final int reach = Math.max(3, halfXy / 2);
      final List<Bead> candidates = new ArrayList<>();
      for (int y = 0; y < ny; y++) {
         for (int x = 0; x < nx; x++) {
            final float v = projection[y * nx + x];
            if (v > threshold && isLocalMaximum(projection, ny, nx, y, x, reach)) {
               candidates.add(new Bead(slice[y * nx + x], y, x));
            }
         }
      }

      int nearEdge = 0;
      int nearNeighbor = 0;
      int saturated = 0;
      final List<Bead> beads = new ArrayList<>();
      for (Bead bead : candidates) {
         if (bead.y < halfXy || bead.y >= ny - halfXy || bead.x < halfXy
               || bead.x >= nx - halfXy || bead.z < halfZ || bead.z >= nz - halfZ) {
            nearEdge++;
            continue;
         }
         boolean alone = true;
         for (Bead other : candidates) {
            if (other != bead && Math.abs(other.y - bead.y) <= halfXy
                  && Math.abs(other.x - bead.x) <= halfXy) {
               alone = false;
               break;
            }
         }
         if (!alone) {
            nearNeighbor++;
            continue;
         }
         bead.box = cut(stack, nx, bead, halfXy, halfZ);
         if (saturation > 0.0f && max(bead.box) >= saturation) {
            saturated++;
            continue;
         }
         MeasuredPsf.subtractBackground(bead.box, 2 * halfXy + 1, 2 * halfXy + 1);
         bead.brightness = sum(bead.box);
         beads.add(bead);
      }

      // Clusters of beads are brighter than single beads, dirt is usually dimmer.
      int oddBrightness = 0;
      if (beads.size() >= 3) {
         final float[] brightness = new float[beads.size()];
         for (int i = 0; i < brightness.length; i++) {
            brightness[i] = (float) beads.get(i).brightness;
         }
         final double median = MeasuredPsf.median(brightness, brightness.length);
         final List<Bead> kept = new ArrayList<>();
         for (Bead bead : beads) {
            if (bead.brightness >= MIN_BRIGHTNESS * median
                  && bead.brightness <= MAX_BRIGHTNESS * median) {
               kept.add(bead);
            } else {
               oddBrightness++;
            }
         }
         beads.clear();
         beads.addAll(kept);
      }
      if (beads.isEmpty()) {
         return new Result(null, candidates.size(), nearEdge, nearNeighbor, saturated,
               oddBrightness, 0);
      }

      // Average, each bead shifted such that its center falls on the center voxel.  The
      // outermost voxels of the boxes are given up for the shift.
      final int boxXy = 2 * halfXy + 1;
      final int boxZ = 2 * halfZ + 1;
      final int outHalfXy = halfXy - 1;
      final int outHalfZ = Math.max(halfZ - 1, 0);
      final int outXy = 2 * outHalfXy + 1;
      final int outZ = 2 * outHalfZ + 1;
      final double[][] sum = new double[outZ][outXy * outXy];
      for (Bead bead : beads) {
         final double[] center = MeasuredPsf.center(bead.box, boxZ, boxXy, boxXy);
         // a center far from the middle of the box means that something else is in it
         center[0] = clamp(center[0], halfZ - 1.0, halfZ + 1.0);
         center[1] = clamp(center[1], halfXy - 1.0, halfXy + 1.0);
         center[2] = clamp(center[2], halfXy - 1.0, halfXy + 1.0);
         for (int z = 0; z < outZ; z++) {
            for (int y = 0; y < outXy; y++) {
               for (int x = 0; x < outXy; x++) {
                  sum[z][y * outXy + x] += Psf.sample(bead.box, boxZ, boxXy, boxXy,
                        center[0] + z - outHalfZ, center[1] + y - outHalfXy,
                        center[2] + x - outHalfXy);
               }
            }
         }
      }
      final float[][] planes = new float[outZ][outXy * outXy];
      for (int z = 0; z < outZ; z++) {
         for (int i = 0; i < outXy * outXy; i++) {
            planes[z][i] = (float) (sum[z][i] / beads.size());
         }
      }
      final Psf psf = new Psf(outZ, outXy, outXy, planes, pixelSizeUm, zStepUm);
      psf.normalize();
      return new Result(psf, candidates.size(), nearEdge, nearNeighbor, saturated,
            oddBrightness, beads.size());
   }

   private static double clamp(double value, double low, double high) {
      return Math.min(Math.max(value, low), high);
   }

   /** Mean of every pixel and its neighbors. */
   static void smooth3x3(float[] plane, int ny, int nx, float[] result) {
      for (int y = 0; y < ny; y++) {
         final int y0 = Math.max(0, y - 1);
         final int y1 = Math.min(ny - 1, y + 1);
         for (int x = 0; x < nx; x++) {
            final int x0 = Math.max(0, x - 1);
            final int x1 = Math.min(nx - 1, x + 1);
            float sum = 0.0f;
            for (int yy = y0; yy <= y1; yy++) {
               for (int xx = x0; xx <= x1; xx++) {
                  sum += plane[yy * nx + xx];
               }
            }
            result[y * nx + x] = sum / ((y1 - y0 + 1) * (x1 - x0 + 1));
         }
      }
   }

   /**
    * Whether no pixel within reach is brighter.  Of equally bright pixels, the first one
    * (in reading order) counts as the maximum.
    */
   private static boolean isLocalMaximum(float[] image, int ny, int nx, int y, int x,
                                         int reach) {
      final float v = image[y * nx + x];
      for (int yy = Math.max(0, y - reach); yy <= Math.min(ny - 1, y + reach); yy++) {
         for (int xx = Math.max(0, x - reach); xx <= Math.min(nx - 1, x + reach); xx++) {
            final float other = image[yy * nx + xx];
            if (other > v || (other == v && (yy < y || (yy == y && xx < x)))) {
               return false;
            }
         }
      }
      return true;
   }

   private static float[][] cut(float[][] stack, int nx, Bead bead, int halfXy, int halfZ) {
      final int size = 2 * halfXy + 1;
      final float[][] box = new float[2 * halfZ + 1][size * size];
      for (int z = 0; z < box.length; z++) {
         final float[] source = stack[bead.z - halfZ + z];
         for (int y = 0; y < size; y++) {
            System.arraycopy(source, (bead.y - halfXy + y) * nx + bead.x - halfXy, box[z],
                  y * size, size);
         }
      }
      return box;
   }

   private static float max(float[][] planes) {
      float max = Float.NEGATIVE_INFINITY;
      for (float[] plane : planes) {
         for (float v : plane) {
            max = Math.max(max, v);
         }
      }
      return max;
   }

   private static double sum(float[][] planes) {
      double sum = 0.0;
      for (float[] plane : planes) {
         for (float v : plane) {
            sum += v;
         }
      }
      return sum;
   }
}
