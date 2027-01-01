package org.micromanager.deconvolution;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.apache.commons.math3.special.BesselJ;
import org.junit.Test;

/**
 * Tests the theoretical point spread functions against what is known in closed form.
 */
public class TheoreticalPsfTest {
   private static final double WAVELENGTH = 0.6;
   private static final double NA = 1.2;
   private static final double INDEX = 1.33;

   @Test
   public void inFocusIsTheAiryPattern() {
      final double dr = 0.02;
      final int nr = 200;
      final double[][] intensity = TheoreticalPsf.idealIntensity(WAVELENGTH, NA, INDEX, dr,
            nr, 0.2, 0);
      for (int i = 1; i < nr; i++) {
         final double v = 2.0 * Math.PI / WAVELENGTH * i * dr * NA;
         final double airy = Math.pow(2.0 * BesselJ.value(1.0, v) / v, 2);
         assertEquals("radius " + i, airy, intensity[0][i] / intensity[0][0], 1e-4);
      }
      // the first dark ring
      final int ring = (int) Math.round(TheoreticalPsf.airyRadiusUm(WAVELENGTH, NA) / dr);
      assertTrue(intensity[0][ring] / intensity[0][0] < 1e-3);
   }

   @Test
   public void onAxisMatchesTheIntegral() {
      final double dz = 0.2;
      final int halfPlanes = 12;
      final double[][] intensity = TheoreticalPsf.idealIntensity(WAVELENGTH, NA, INDEX, 0.05,
            4, dz, halfPlanes);
      // On the axis, with u = sqrt(n^2 - s^2): the integral of u exp(i k z u) from
      // sqrt(n^2 - NA^2) to n.
      final double k = 2.0 * Math.PI / WAVELENGTH;
      final double u0 = Math.sqrt(INDEX * INDEX - NA * NA);
      final double inFocus = (INDEX * INDEX - u0 * u0) / 2.0;
      final int steps = 100000;
      for (int z = 1; z <= halfPlanes; z++) {
         double re = 0.0;
         double im = 0.0;
         for (int j = 0; j < steps; j++) {
            final double u = u0 + (INDEX - u0) * (j + 0.5) / steps;
            re += u * Math.cos(k * z * dz * u);
            im += u * Math.sin(k * z * dz * u);
         }
         re *= (INDEX - u0) / steps;
         im *= (INDEX - u0) / steps;
         assertEquals("plane " + z, (re * re + im * im) / (inFocus * inFocus),
               intensity[z][0] / intensity[0][0], 1e-4);
      }
   }

   @Test
   public void confocalAndLightSheetAreNarrowerAlongZ() {
      final TheoreticalPsf.Radial widefield =
            HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      final TheoreticalPsf.Radial confocal =
            HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final TheoreticalPsf.Radial lightSheet =
            HelperSynthetic.psf(TheoreticalPsf.Modality.LIGHT_SHEET);
      assertEquals(1.0, widefield.value(0, 0.0), 1e-6);
      assertEquals(1.0, confocal.value(0, 0.0), 1e-6);
      assertEquals(1.0, lightSheet.value(0, 0.0), 1e-6);
      // light in a plane, relative to the plane of focus
      for (int plane : new int[] {4, 8, 16}) {
         final double wide = planeSum(widefield, plane) / planeSum(widefield, 0);
         assertTrue("confocal, plane " + plane,
               planeSum(confocal, plane) / planeSum(confocal, 0) < 0.5 * wide);
         assertTrue("light sheet, plane " + plane,
               planeSum(lightSheet, plane) / planeSum(lightSheet, 0) < 0.9 * wide);
      }
      // a widefield microscope collects the same light in every plane
      assertEquals(1.0, planeSum(widefield, 4) / planeSum(widefield, 0), 0.05);
   }

   private static double planeSum(TheoreticalPsf.Radial psf, int plane) {
      double sum = 0.0;
      for (double r = 0.125; r < 40.0; r += 0.25) {
         sum += psf.value(plane, r) * r;
      }
      return sum;
   }

   @Test
   public void fillPlaneWrapsAroundTheOrigin() {
      final TheoreticalPsf.Radial psf = HelperSynthetic.psf(TheoreticalPsf.Modality.WIDEFIELD);
      final int ny = 16;
      final int nx = 20;
      final float[] plane = new float[ny * nx];
      psf.fillPlane(0, ny, nx, plane);
      assertEquals(1.0f, plane[0], 1e-6f);
      assertEquals(psf.value(0, 1.0), plane[1], 1e-6f);
      assertEquals(psf.value(0, 1.0), plane[nx - 1], 1e-6f);
      assertEquals(psf.value(0, 2.0), plane[(ny - 2) * nx], 1e-6f);
      assertEquals(psf.value(0, Math.sqrt(2.0)), plane[(ny - 1) * nx + nx - 1], 1e-6f);
      psf.fillPlane(100, ny, nx, plane);
      assertEquals(0.0f, plane[0], 0.0f);
   }

   @Test
   public void keyTellsParametersApart() {
      final TheoreticalPsf.Parameters a = new TheoreticalPsf.Parameters(
            TheoreticalPsf.Modality.WIDEFIELD, 1.2, 1.33, 0.52, 0.488, 0.5, 2.0, 0.1, 0.25,
            10, 20);
      // excitation, pinhole and sheet do not matter for widefield
      final TheoreticalPsf.Parameters b = new TheoreticalPsf.Parameters(
            TheoreticalPsf.Modality.WIDEFIELD, 1.2, 1.33, 0.52, 0.561, 1.0, 3.0, 0.1, 0.25,
            10, 20);
      final TheoreticalPsf.Parameters c = new TheoreticalPsf.Parameters(
            TheoreticalPsf.Modality.CONFOCAL, 1.2, 1.33, 0.52, 0.561, 1.0, 3.0, 0.1, 0.25,
            10, 20);
      assertEquals(a.key(), b.key());
      assertNotEquals(a.key(), c.key());
   }

   @Test(expected = IllegalArgumentException.class)
   public void numericalApertureMustBeBelowTheIndex() {
      new TheoreticalPsf.Parameters(TheoreticalPsf.Modality.WIDEFIELD, 1.4, 1.33, 0.52, 0.488,
            0.5, 2.0, 0.1, 0.25, 10, 20);
   }
}
