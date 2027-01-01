package org.micromanager.deconvolution;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import org.junit.Test;

/**
 * Tests the deconvolution on the CPU with synthetic images.
 */
public class RichardsonLucyTest {
   private static final int NZ = 24;
   private static final int NY = 64;
   private static final int NX = 64;
   private static final float OFFSET = 100.0f;
   private static final float PHOTONS_PER_COUNT = 0.5f;

   private static float[][] photons(float[][] counts) {
      final float[][] photons = new float[counts.length][];
      for (int z = 0; z < counts.length; z++) {
         photons[z] = new float[counts[z].length];
         for (int i = 0; i < photons[z].length; i++) {
            photons[z][i] = RichardsonLucy.toPhotons(counts[z][i], OFFSET, PHOTONS_PER_COUNT);
         }
      }
      return photons;
   }

   private static RichardsonLucy.Result run(float[][] counts, PsfModel psf,
                                            boolean consensus, int iterations,
                                            boolean either) throws IOException {
      final RichardsonLucy.Geometry g = new RichardsonLucy.Geometry(NZ, NY, NX, 6, 12);
      try (CpuRichardsonLucy cpu = new CpuRichardsonLucy(g)) {
         return RichardsonLucy.run(cpu, counts, psf, new RichardsonLucy.Settings(OFFSET,
               PHOTONS_PER_COUNT, consensus, iterations, either, 0), null);
      }
   }

   @Test
   public void sizesAndMirrors() {
      assertEquals(1, RichardsonLucy.fastSize(0));
      assertEquals(64, RichardsonLucy.fastSize(64));
      assertEquals(70, RichardsonLucy.fastSize(67));
      assertEquals(1024, RichardsonLucy.fastSize(1013));
      final int[] expected = {2, 1, 0, 0, 1, 2, 3, 3, 2, 1, 0, 0};
      for (int i = -3; i < 9; i++) {
         assertEquals(expected[i + 3], RichardsonLucy.reflect(i, 4));
      }
      assertEquals(0, RichardsonLucy.reflect(5, 1));
      final RichardsonLucy.Geometry g = new RichardsonLucy.Geometry(5, 7, 9, 2, 3);
      assertEquals(9, g.paddedNz);
      assertEquals(14, g.paddedNy);
      assertEquals(15, g.paddedNx);
      assertEquals(1, g.sourceSlice(0));
      assertEquals(0, g.sourceSlice(2));
      assertEquals(4, g.sourceSlice(7));
      final float[] slice = new float[7 * 9];
      for (int i = 0; i < slice.length; i++) {
         slice[i] = 10.0f + i;
      }
      final float[] padded = new float[14 * 15];
      final double sum = RichardsonLucy.paddedPlane(slice, g, 10.0f, 2.0f, padded);
      // row 0 and column 0 of the padded plane mirror row 2 and column 2 of the slice
      assertEquals(2.0f * (2 * 9 + 2), padded[0], 0.0f);
      assertEquals(2.0f * 0, padded[3 * 15 + 3], 0.0f);
      double expectedSum = 0.0;
      for (float v : padded) {
         expectedSum += v;
      }
      assertEquals(expectedSum, sum, 1e-6);
      final float[] cropped = RichardsonLucy.cropPlane(padded, g);
      for (int i = 0; i < slice.length; i++) {
         assertEquals(2.0f * i, cropped[i], 0.0f);
      }
   }

   @Test
   public void divergenceOfEqualImagesIsZero() {
      // p = {1, 3}, q = {2, 6}: the same after scaling
      final double[] sums = {4.0, 8.0, 8.0,
         1.0 * Math.log(1.0 / 2.0) + 3.0 * Math.log(3.0 / 6.0), 0.0};
      assertEquals(0.0, RichardsonLucy.divergence(sums, 0), 1e-12);
   }

   @Test
   public void gradientConsensusSharpensAndStopsByItself() throws IOException {
      for (TheoreticalPsf.Modality modality : TheoreticalPsf.Modality.values()) {
         final PsfModel psf = HelperSynthetic.psf(modality);
         final float[][] object = HelperSynthetic.object(NZ, NY, NX, 90000.0f, 1);
         final float[][] counts = HelperSynthetic.camera(
               HelperSynthetic.blur(object, NY, NX, psf, 60.0f), PHOTONS_PER_COUNT, OFFSET, 2);
         final float[][] recorded = photons(counts);
         final double before = HelperSynthetic.rmsDifference(recorded, object);
         for (boolean either : new boolean[] {true, false}) {
            final RichardsonLucy.Result result = run(counts, psf, true, 500, either);
            final String what = modality.name() + (either ? " either" : " both");
            assertTrue(what + " converged", result.converged);
            assertTrue(what + " iterations " + result.iterations,
                  result.iterations >= 5 && result.iterations < 500);
            final double after = HelperSynthetic.rmsDifference(result.slices, object);
            assertTrue(what + ": " + before + " -> " + after, after < 0.9 * before);
            assertEquals(what + " photons", HelperSynthetic.sum(recorded),
                  HelperSynthetic.sum(result.slices), 0.08 * HelperSynthetic.sum(recorded));
            for (float[] plane : result.slices) {
               for (float v : plane) {
                  assertTrue(v >= 0.0f && !Float.isInfinite(v));
               }
            }
         }
      }
   }

   @Test
   public void sameSeedSameResult() throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final float[][] counts = HelperSynthetic.camera(HelperSynthetic.blur(
            HelperSynthetic.object(NZ, NY, NX, 3000.0f, 1), NY, NX, psf, 2.0f),
            PHOTONS_PER_COUNT, OFFSET, 2);
      final RichardsonLucy.Result first = run(counts, psf, true, 100, true);
      final RichardsonLucy.Result second = run(counts, psf, true, 100, true);
      assertEquals(first.iterations, second.iterations);
      assertEquals(0.0, HelperSynthetic.rmsDifference(first.slices, second.slices), 0.0);
   }

   @Test
   public void plainIterationsAreCarriedOutAsAsked() throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final float[][] object = HelperSynthetic.object(NZ, NY, NX, 90000.0f, 1);
      final float[][] counts = HelperSynthetic.camera(
            HelperSynthetic.blur(object, NY, NX, psf, 60.0f), PHOTONS_PER_COUNT, OFFSET, 2);
      final double before = HelperSynthetic.rmsDifference(photons(counts), object);
      final RichardsonLucy.Result few = run(counts, psf, false, 5, true);
      final RichardsonLucy.Result more = run(counts, psf, false, 30, true);
      assertEquals(5, few.iterations);
      assertEquals(30, more.iterations);
      assertFalse(more.converged);
      final double afterFew = HelperSynthetic.rmsDifference(few.slices, object);
      final double afterMore = HelperSynthetic.rmsDifference(more.slices, object);
      assertTrue(afterFew < before);
      assertTrue(afterMore < 0.5 * afterFew);
   }

   @Test
   public void lightDoesNotWrapAroundTheEdges() throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      // one bright point close to the left edge and the first slice
      final float background = 5.0f;
      final float[][] object = new float[NZ][NY * NX];
      for (float[] plane : object) {
         Arrays.fill(plane, background);
      }
      object[1][(NY / 2) * NX + 1] = 500000.0f;
      final float[][] counts = HelperSynthetic.camera(
            HelperSynthetic.blur(object, NY, NX, psf, 5.0f), PHOTONS_PER_COUNT, OFFSET, 3);
      final RichardsonLucy.Result result = run(counts, psf, false, 40, true);
      double near = 0.0;
      double far = 0.0;
      for (int z = 0; z < NZ; z++) {
         for (int y = 0; y < NY; y++) {
            for (int x = 0; x < 4; x++) {
               near += result.slices[z][y * NX + x];
               far += result.slices[z][y * NX + NX - 1 - x];
            }
         }
      }
      // at the far side there is the background, and no more than that
      assertTrue(near > 400000.0);
      assertTrue("near " + near + " far " + far, far < 1.3 * background * NZ * NY * 4);
      double last = 0.0;
      for (float v : result.slices[NZ - 1]) {
         last += v;
      }
      assertTrue("last slice " + last, last < 1.3 * background * NY * NX);
   }

   @Test
   public void progressCanGiveUp() throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final float[][] counts = HelperSynthetic.camera(HelperSynthetic.blur(
            HelperSynthetic.object(NZ, NY, NX, 3000.0f, 1), NY, NX, psf, 2.0f),
            PHOTONS_PER_COUNT, OFFSET, 2);
      final RichardsonLucy.Geometry g = new RichardsonLucy.Geometry(NZ, NY, NX, 6, 12);
      try (CpuRichardsonLucy cpu = new CpuRichardsonLucy(g)) {
         assertNull(RichardsonLucy.run(cpu, counts, psf, new RichardsonLucy.Settings(OFFSET,
               PHOTONS_PER_COUNT, false, 50, true, 0), iteration -> iteration < 3));
      }
   }

   @Test
   public void darkImageGivesDarkResult() throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      final float[][] counts = new float[NZ][NY * NX];
      for (float[] plane : counts) {
         Arrays.fill(plane, OFFSET - 1.0f);
      }
      final RichardsonLucy.Result result = run(counts, psf, true, 20, true);
      assertEquals(0.0, HelperSynthetic.sum(result.slices), 0.0);
   }
}
