package org.micromanager.deconvolution;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests the random division of photons over two halves.
 */
public class PhotonSplitTest {
   @Test
   public void halvesFollowTheBinomialDistribution() {
      final int samples = 200000;
      final int key = PhotonSplit.key(0, 3);
      for (float photons : new float[] {1, 2, 5, 31, 32, 33, 64, 65, 300, 20000}) {
         double sum = 0.0;
         double sumOfSquares = 0.0;
         for (int i = 0; i < samples; i++) {
            final float half = PhotonSplit.split(photons, key, i);
            assertTrue(half >= 0.0f && half <= photons);
            assertEquals(Math.rint(half), half, 0.0);
            sum += half;
            sumOfSquares += (double) half * half;
         }
         final double mean = sum / samples;
         final double variance = sumOfSquares / samples - mean * mean;
         final double sd = Math.sqrt(photons / 4.0);
         assertEquals("mean of " + photons, photons / 2.0, mean, 5.0 * sd / Math.sqrt(samples));
         assertEquals("variance of " + photons, photons / 4.0, variance, 0.02 * photons / 4.0);
      }
   }

   @Test
   public void nothingToSplit() {
      assertEquals(0.0f, PhotonSplit.split(0.0f, 1, 0), 0.0f);
      assertEquals(0.0f, PhotonSplit.split(-3.0f, 1, 0), 0.0f);
      assertEquals(0.0f, PhotonSplit.split(Float.NaN, 1, 0), 0.0f);
   }

   @Test
   public void sameKeySameSplit() {
      final int key = PhotonSplit.key(42, 7);
      assertEquals(key, PhotonSplit.key(42, 7));
      assertNotEquals(key, PhotonSplit.key(42, 8));
      assertNotEquals(key, PhotonSplit.key(43, 7));
      int different = 0;
      for (long i = 0; i < 1000; i++) {
         assertEquals(PhotonSplit.split(40.0f, key, i), PhotonSplit.split(40.0f, key, i), 0.0f);
         if (PhotonSplit.split(40.0f, key, i) != PhotonSplit.split(40.0f, key + 1, i)) {
            different++;
         }
         // voxels beyond 2^32 differ from those before
         if (PhotonSplit.split(40.0f, key, i) != PhotonSplit.split(40.0f, key, i + (1L << 32))) {
            different++;
         }
      }
      assertTrue(different > 1500);
   }
}
