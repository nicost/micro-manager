package org.micromanager.deconvolution;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * Tests the preparation of measured point spread functions, and their extraction from
 * images of beads.
 */
public class MeasuredPsfTest {
   /** Correlation of a prepared PSF with the PSF that the data was made with. */
   private static double correlation(Psf measured, PsfModel truth) {
      final Psf reference = Psf.render(truth, measured.nz, measured.ny, measured.nx,
            measured.pixelSizeUm, measured.zStepUm);
      double product = 0.0;
      double squares1 = 0.0;
      double squares2 = 0.0;
      for (int z = 0; z < measured.nz; z++) {
         for (int i = 0; i < measured.ny * measured.nx; i++) {
            final double a = measured.planes[z][i];
            final double b = reference.planes[z][i];
            product += a * b;
            squares1 += a * a;
            squares2 += b * b;
         }
      }
      return product / Math.sqrt(squares1 * squares2);
   }

   /** A stack with beads at the given positions (z, y, x, brightness). */
   private static float[][] beads(TheoreticalPsf.Radial psf, int nz, int ny, int nx,
                                  double[][] positions, float background, float photons,
                                  long seed) {
      final Random random = new Random(seed);
      final float[][] stack = new float[nz][ny * nx];
      for (int z = 0; z < nz; z++) {
         for (int y = 0; y < ny; y++) {
            for (int x = 0; x < nx; x++) {
               double v = 0.0;
               for (double[] p : positions) {
                  final double dz = z - p[0];
                  final double dy = y - p[1];
                  final double dx = x - p[2];
                  if (Math.abs(dy) < 30.0 && Math.abs(dx) < 30.0) {
                     final int plane = (int) Math.floor(dz);
                     final double f = dz - plane;
                     final double r = Math.hypot(dy, dx);
                     v += p[3] * ((1.0 - f) * psf.value(plane, r) + f * psf.value(plane + 1, r));
                  }
               }
               stack[z][y * nx + x] = 100.0f
                     + HelperSynthetic.poisson(random, background + photons * v);
            }
         }
      }
      return stack;
   }

   @Test
   public void preparedPsfIsCenteredAndNormalized() {
      final TheoreticalPsf.Radial truth =
            HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      // one bead, off center by a fraction of a voxel, on a background
      final float[][] stack = beads(truth, 21, 41, 41,
            new double[][] {{10.3, 21.4, 19.7, 1.0}}, 20.0f, 20000.0f, 1);
      final MeasuredPsf measured = MeasuredPsf.prepare(new Psf(21, 41, 41, stack,
            HelperSynthetic.PIXEL_SIZE_UM, HelperSynthetic.Z_STEP_UM),
            HelperSynthetic.PIXEL_SIZE_UM, HelperSynthetic.Z_STEP_UM, "test");
      final Psf psf = measured.psf();
      assertEquals(1.0, psf.sum(), 1e-5);
      assertTrue(psf.nz % 2 == 1 && psf.ny % 2 == 1 && psf.nx % 2 == 1);
      // moving the bead to the center of a voxel blurs it a little
      assertTrue("correlation " + correlation(psf, truth), correlation(psf, truth) > 0.96);
      // the brightest voxel is the center
      float max = 0.0f;
      for (float[] plane : psf.planes) {
         for (float v : plane) {
            max = Math.max(max, v);
         }
      }
      assertEquals(max, psf.planes[psf.nz / 2][(psf.ny / 2) * psf.nx + psf.nx / 2], 0.0f);
      // and that is where fillPlane puts the origin
      final float[] plane = new float[32 * 32];
      measured.fillPlane(0, 32, 32, plane);
      assertEquals(max, plane[0], 0.0f);
      assertEquals(psf.planes[psf.nz / 2][(psf.ny / 2 - 1) * psf.nx + psf.nx / 2 + 2],
            plane[31 * 32 + 2], 0.0f);
      measured.fillPlane(psf.nz, 32, 32, plane);
      assertEquals(0.0f, plane[0], 0.0f);
   }

   @Test
   public void preparedPsfIsResampledToTheData() {
      final TheoreticalPsf.Radial truth =
            HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      final Psf raw = Psf.render(truth, 21, 41, 41, HelperSynthetic.PIXEL_SIZE_UM,
            HelperSynthetic.Z_STEP_UM);
      // data with pixels and z steps of twice the size
      final Psf coarse = MeasuredPsf.prepare(raw, 2.0 * HelperSynthetic.PIXEL_SIZE_UM,
            2.0 * HelperSynthetic.Z_STEP_UM, "test").psf();
      assertEquals(11, coarse.nz);
      assertEquals(21, coarse.ny);
      assertEquals(1.0, coarse.sum(), 1e-5);
      final float scale = coarse.planes[5][10 * 21 + 10] / raw.planes[10][20 * 41 + 20];
      assertEquals(raw.planes[10][20 * 41 + 24] * scale, coarse.planes[5][10 * 21 + 12],
            1e-3f * coarse.planes[5][10 * 21 + 10]);
      // a difference of less than 1 % is left alone
      final Psf same = MeasuredPsf.prepare(raw, 1.005 * HelperSynthetic.PIXEL_SIZE_UM,
            HelperSynthetic.Z_STEP_UM, "test").psf();
      assertEquals(41, same.nx);
      // unknown sampling is taken to be that of the data
      final Psf unknown = MeasuredPsf.prepare(new Psf(21, 41, 41, raw.planes, 0.0, 0.0),
            0.3, 0.7, "test").psf();
      assertEquals(41, unknown.nx);
      assertEquals(0.3, unknown.pixelSizeUm, 0.0);
   }

   @Test
   public void beadsAreFoundAndAveraged() {
      final TheoreticalPsf.Radial truth =
            HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      final Random random = new Random(5);
      // a grid of 12 beads; one of them is a cluster, five times as bright
      final double[][] positions = new double[14][];
      for (int b = 0; b < 12; b++) {
         positions[b] = new double[] {15.0 + 2.0 * random.nextDouble() - 1.0,
            30.0 + (b / 4) * 55 + random.nextDouble(), 30.0 + (b % 4) * 45 + random.nextDouble(),
            b == 5 ? 5.0 : 1.0};
      }
      // a bead at the edge, and one close to the first bead
      positions[12] = new double[] {15.0, 100.0, 4.0, 1.0};
      positions[13] = new double[] {15.0, positions[0][1] + 8.0, positions[0][2] + 6.0, 1.0};
      final float[][] stack = beads(truth, 31, 200, 200, positions, 5.0f, 3000.0f, 2);
      final BeadPsfExtractor.Result result = BeadPsfExtractor.extract(stack, 200, 200,
            HelperSynthetic.PIXEL_SIZE_UM, HelperSynthetic.Z_STEP_UM, 13, 11, 65535.0f);
      assertEquals(result.summary(), 14, result.candidates);
      assertEquals(result.summary(), 1, result.nearEdge);
      assertEquals(result.summary(), 2, result.nearNeighbor);
      assertEquals(result.summary(), 1, result.oddBrightness);
      assertEquals(result.summary(), 0, result.saturated);
      assertEquals(result.summary(), 10, result.used);
      assertEquals(21, result.psf.nz);
      assertEquals(25, result.psf.nx);
      assertEquals(1.0, result.psf.sum(), 1e-5);
      final Psf prepared = MeasuredPsf.prepare(result.psf, HelperSynthetic.PIXEL_SIZE_UM,
            HelperSynthetic.Z_STEP_UM, "beads").psf();
      assertTrue(correlation(prepared, truth) > 0.98);

      // with saturation at a level that only the cluster reaches
      float max = 0.0f;
      for (float[] plane : stack) {
         for (float v : plane) {
            max = Math.max(max, v);
         }
      }
      final BeadPsfExtractor.Result saturated = BeadPsfExtractor.extract(stack, 200, 200,
            HelperSynthetic.PIXEL_SIZE_UM, HelperSynthetic.Z_STEP_UM, 13, 11, 0.8f * max);
      assertEquals(saturated.summary(), 1, saturated.saturated);
      assertEquals(saturated.summary(), 0, saturated.oddBrightness);
   }

   @Test
   public void emptyStackHasNoBeads() {
      final float[][] stack = new float[9][64 * 64];
      final Random random = new Random(1);
      for (float[] plane : stack) {
         for (int i = 0; i < plane.length; i++) {
            plane[i] = 100.0f + HelperSynthetic.poisson(random, 10.0);
         }
      }
      final BeadPsfExtractor.Result result = BeadPsfExtractor.extract(stack, 64, 64, 0.1, 0.25,
            8, 2, 0.0f);
      assertNull(result.psf);
      assertEquals(0, result.used);
   }

   @Test
   public void channelSettingsSurviveStorage() {
      final List<ChannelSettings> channels = new ArrayList<>();
      channels.add(new ChannelSettings("DAPI", 405.0, 450.5, ""));
      channels.add(new ChannelSettings("Cy3 wide", 561.0, 605.0, "C:\\data\\my psf.tif"));
      final List<ChannelSettings> read =
            ChannelSettings.parse(ChannelSettings.format(channels) + "garbage\n\tx\ty\n");
      assertEquals(2, read.size());
      assertEquals("DAPI", read.get(0).name);
      assertEquals(450.5, read.get(0).emissionNm, 0.0);
      assertEquals("", read.get(0).psfFile);
      assertEquals("C:\\data\\my psf.tif", ChannelSettings.find(read, "Cy3 wide").psfFile);
      assertNull(ChannelSettings.find(read, "GFP"));
      assertTrue(ChannelSettings.parse(null).isEmpty());
   }
}
