package org.micromanager.deconvolution;

/**
 * Splits photon counts at random in two halves: every photon goes to the first half with
 * probability 1/2, so that both halves are independent measurements of the same object
 * with half the signal each.
 *
 * <p>The random numbers are a function of a key and the index of the voxel only, so that
 * voxels can be handled in any order and on any number of threads.  The kernel decon_split
 * in decon_kernels.cu is the same computation on the GPU: keep the two in step.
 */
final class PhotonSplit {
   /** Counts up to this number are split photon by photon, larger ones by approximation. */
   static final int EXACT_LIMIT = 64;
   private static final int GOLDEN = 0x9e3779b9;
   private static final float TWO_PI = 6.2831855f;
   private static final float INVERSE_2_POW_24 = 1.0f / 16777216.0f;

   private PhotonSplit() {
   }

   /**
    * Scrambles the bits of an integer (the finalizer of MurmurHash3).
    */
   static int mix(int h) {
      h ^= h >>> 16;
      h *= 0x85ebca6b;
      h ^= h >>> 13;
      h *= 0xc2b2ae35;
      h ^= h >>> 16;
      return h;
   }

   /**
    * The key for one split of a whole image.
    *
    * @param seed      chosen by the user; the same seed gives the same splits
    * @param iteration number of the split
    */
   static int key(long seed, int iteration) {
      return mix(mix(mix((int) seed) + (int) (seed >>> 32)) + iteration);
   }

   /**
    * The number of photons of a voxel that go to the first half.
    *
    * @param photons number of photons of the voxel, a whole number
    * @param key     result of {@link #key}
    * @param index   index of the voxel in the image
    * @return a whole number between 0 and photons; 0 when photons is less than 1
    */
   static float split(float photons, int key, long index) {
      if (!(photons >= 1.0f)) {
         return 0.0f;
      }
      final int h = mix(mix(key ^ (int) index) + GOLDEN * ((int) (index >>> 32) + 1));
      final int r1 = mix(h + GOLDEN);
      final int r2 = mix(h + 2 * GOLDEN);
      if (photons <= EXACT_LIMIT) {
         // one random bit per photon
         final int count = (int) photons;
         if (count <= 32) {
            return Integer.bitCount(r1 >>> (32 - count));
         }
         return Integer.bitCount(r1) + Integer.bitCount(r2 >>> (64 - count));
      }
      // normal approximation of the binomial distribution (Box-Muller)
      final float u1 = ((r1 >>> 8) + 1) * INVERSE_2_POW_24;
      final float u2 = (r2 >>> 8) * INVERSE_2_POW_24;
      final float z = (float) (Math.sqrt(-2.0 * Math.log(u1)) * Math.cos(TWO_PI * u2));
      final float half = (float) Math.rint(0.5f * photons
            + 0.5f * (float) Math.sqrt(photons) * z);
      return Math.min(Math.max(half, 0.0f), photons);
   }
}
