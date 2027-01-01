package org.micromanager.deconvolution;

import java.util.Arrays;
import java.util.stream.IntStream;
import org.apache.commons.math3.special.BesselJ;

/**
 * Point spread functions computed from the properties of the microscope.
 *
 * <p>The detection PSF is that of an ideal objective, by a scalar calculation: every wave
 * that the objective collects is described by s = n sin(angle), which runs from 0 (along
 * the optical axis) to the numerical aperture.  At a distance r from the axis and z from
 * focus, the field is the integral over s of J0(k r s) exp(i k z sqrt(n^2 - s^2)) s, with
 * k = 2 pi / wavelength, and the PSF its squared magnitude.  In focus this is the Airy
 * pattern.  Not included: aberrations (such as those caused by a sample with another
 * refractive index than the immersion medium), polarization, and the size of the pixels.
 *
 * <p>Widefield uses this detection PSF.  For a confocal or spinning disk microscope it is
 * blurred with the pinhole and multiplied by the PSF of the excitation light; for a
 * light sheet microscope it is multiplied by the profile of the sheet.
 */
final class TheoreticalPsf {
   /** Kind of microscope. */
   enum Modality {
      WIDEFIELD("Widefield"),
      CONFOCAL("Confocal / spinning disk"),
      LIGHT_SHEET("Light sheet");

      private final String label_;

      Modality(String label) {
         label_ = label;
      }

      @Override
      public String toString() {
         return label_;
      }

      /**
       * The modality with the given name (as returned by name()); widefield when there is
       * no such modality.
       */
      static Modality fromName(String name) {
         for (Modality modality : values()) {
            if (modality.name().equals(name)) {
               return modality;
            }
         }
         return WIDEFIELD;
      }
   }

   /** Samples of the radial profile per pixel. */
   static final int SAMPLES_PER_PIXEL = 4;
   private static final int MIN_APERTURE_SAMPLES = 400;

   private TheoreticalPsf() {
   }

   /**
    * What the PSF depends on.  Lengths are in microns.
    */
   static final class Parameters {
      final Modality modality;
      final double na;
      final double immersionIndex;
      final double emissionUm;
      /** Confocal only. */
      final double excitationUm;
      /** Confocal only: diameter of the pinhole, divided by the magnification. */
      final double pinholeUm;
      /** Light sheet only: thickness (full width at half maximum) of the sheet. */
      final double sheetFwhmUm;
      final double pixelSizeUm;
      final double zStepUm;
      /** Number of planes on either side of focus. */
      final int halfPlanes;
      /** Radius in pixels beyond which the PSF is taken to be 0. */
      final int radiusPixels;

      Parameters(Modality modality, double na, double immersionIndex, double emissionUm,
                 double excitationUm, double pinholeUm, double sheetFwhmUm,
                 double pixelSizeUm, double zStepUm, int halfPlanes, int radiusPixels) {
         if (!(na > 0.0) || !(immersionIndex > 0.0) || na >= immersionIndex) {
            throw new IllegalArgumentException("The numerical aperture must be positive and"
                  + " smaller than the refractive index of the immersion medium");
         }
         if (!(emissionUm > 0.0)) {
            throw new IllegalArgumentException("The emission wavelength must be positive");
         }
         if (modality == Modality.CONFOCAL && !(excitationUm > 0.0)) {
            throw new IllegalArgumentException("The excitation wavelength must be positive");
         }
         if (modality == Modality.CONFOCAL && !(pinholeUm >= 0.0)) {
            throw new IllegalArgumentException("The pinhole size can not be negative");
         }
         if (modality == Modality.LIGHT_SHEET && !(sheetFwhmUm > 0.0)) {
            throw new IllegalArgumentException("The sheet thickness must be positive");
         }
         if (!(pixelSizeUm > 0.0) || !(zStepUm > 0.0)) {
            throw new IllegalArgumentException("Pixel size and z step must be positive");
         }
         if (halfPlanes < 0 || radiusPixels < 1) {
            throw new IllegalArgumentException("The point spread function has no size");
         }
         this.modality = modality;
         this.na = na;
         this.immersionIndex = immersionIndex;
         this.emissionUm = emissionUm;
         this.excitationUm = excitationUm;
         this.pinholeUm = pinholeUm;
         this.sheetFwhmUm = sheetFwhmUm;
         this.pixelSizeUm = pixelSizeUm;
         this.zStepUm = zStepUm;
         this.halfPlanes = halfPlanes;
         this.radiusPixels = radiusPixels;
      }

      /**
       * All parameters that matter for the modality, as text: equal texts give equal PSFs.
       */
      String key() {
         final StringBuilder builder = new StringBuilder(modality.name());
         builder.append(' ').append(na).append(' ').append(immersionIndex)
               .append(' ').append(emissionUm).append(' ').append(pixelSizeUm)
               .append(' ').append(zStepUm).append(' ').append(halfPlanes)
               .append(' ').append(radiusPixels);
         if (modality == Modality.CONFOCAL) {
            builder.append(' ').append(excitationUm).append(' ').append(pinholeUm);
         } else if (modality == Modality.LIGHT_SHEET) {
            builder.append(' ').append(sheetFwhmUm);
         }
         return builder.toString();
      }
   }

   /**
    * A PSF that only depends on the distance to the optical axis and the distance to
    * focus, and is the same on both sides of focus.
    */
   static final class Radial implements PsfModel {
      /** Value per plane (0 is in focus) and per radius, in steps of 1 / SAMPLES_PER_PIXEL. */
      private final float[][] profile_;
      private final String description_;

      Radial(float[][] profile, String description) {
         profile_ = profile;
         description_ = description;
      }

      @Override
      public void fillPlane(int planeOffset, int ny, int nx, float[] plane) {
         final int p = Math.abs(planeOffset);
         if (p >= profile_.length) {
            Arrays.fill(plane, 0, ny * nx, 0.0f);
            return;
         }
         final float[] profile = profile_[p];
         final int last = profile.length - 1;
         for (int y = 0; y < ny; y++) {
            final double oy = PsfModel.signedOffset(y, ny);
            for (int x = 0; x < nx; x++) {
               final double ox = PsfModel.signedOffset(x, nx);
               final double r = Math.sqrt(ox * ox + oy * oy) * SAMPLES_PER_PIXEL;
               final int i = (int) r;
               float value = 0.0f;
               if (i < last) {
                  final float f = (float) (r - i);
                  value = profile[i] + f * (profile[i + 1] - profile[i]);
               }
               plane[y * nx + x] = value;
            }
         }
      }

      @Override
      public String description() {
         return description_;
      }

      /**
       * The value at the given plane from focus and radius in pixels.
       */
      float value(int planeOffset, double radiusPixels) {
         final int p = Math.abs(planeOffset);
         if (p >= profile_.length) {
            return 0.0f;
         }
         final double r = radiusPixels * SAMPLES_PER_PIXEL;
         final int i = (int) r;
         if (i >= profile_[p].length - 1) {
            return 0.0f;
         }
         return (float) (profile_[p][i] + (r - i) * (profile_[p][i + 1] - profile_[p][i]));
      }
   }

   /**
    * Computes the PSF for the given microscope on the given sampling grid.
    */
   static Radial compute(Parameters p) {
      final int nr = p.radiusPixels * SAMPLES_PER_PIXEL + 1;
      final double dr = p.pixelSizeUm / SAMPLES_PER_PIXEL;
      final double[][] detection = idealIntensity(p.emissionUm, p.na, p.immersionIndex,
            dr, nr, p.zStepUm, p.halfPlanes);
      final double[][] psf;
      String description;
      switch (p.modality) {
         case CONFOCAL:
            final double[][] excitation = idealIntensity(p.excitationUm, p.na,
                  p.immersionIndex, dr, nr, p.zStepUm, p.halfPlanes);
            psf = new double[detection.length][];
            IntStream.range(0, detection.length).parallel().forEach(z -> {
               final double[] blurred = blurWithDisk(detection[z], dr, 0.5 * p.pinholeUm);
               for (int i = 0; i < nr; i++) {
                  blurred[i] *= excitation[z][i];
               }
               psf[z] = blurred;
            });
            description = String.format("theoretical confocal PSF (NA %.3g, n %.4g,"
                  + " excitation %.0f nm, emission %.0f nm, pinhole %.3g um)", p.na,
                  p.immersionIndex, 1000.0 * p.excitationUm, 1000.0 * p.emissionUm,
                  p.pinholeUm);
            break;
         case LIGHT_SHEET:
            psf = detection;
            for (int z = 0; z < psf.length; z++) {
               final double distance = z * p.zStepUm / p.sheetFwhmUm;
               final double sheet = Math.exp(-4.0 * Math.log(2.0) * distance * distance);
               for (int i = 0; i < nr; i++) {
                  psf[z][i] *= sheet;
               }
            }
            description = String.format("theoretical light sheet PSF (NA %.3g, n %.4g,"
                  + " emission %.0f nm, sheet %.3g um)", p.na, p.immersionIndex,
                  1000.0 * p.emissionUm, p.sheetFwhmUm);
            break;
         default:
            psf = detection;
            description = String.format("theoretical widefield PSF (NA %.3g, n %.4g,"
                  + " emission %.0f nm)", p.na, p.immersionIndex, 1000.0 * p.emissionUm);
            break;
      }
      final float[][] profile = new float[psf.length][nr];
      final double peak = Math.max(psf[0][0], Double.MIN_NORMAL);
      for (int z = 0; z < psf.length; z++) {
         for (int i = 0; i < nr; i++) {
            profile[z][i] = (float) (psf[z][i] / peak);
         }
      }
      return new Radial(profile, description);
   }

   /**
    * Intensity of the focus of an ideal objective, see the description of the class.
    *
    * @param wavelengthUm   wavelength in vacuum
    * @param na             numerical aperture
    * @param immersionIndex refractive index of the immersion medium
    * @param dr             distance between the radii of the result, in microns
    * @param nr             number of radii, starting with 0
    * @param dz             distance between the planes of the result, in microns
    * @param halfPlanes     number of planes besides the plane of focus
    * @return intensity per plane (0 is in focus) and radius, not normalized
    */
   static double[][] idealIntensity(double wavelengthUm, double na, double immersionIndex,
                                    double dr, int nr, double dz, int halfPlanes) {
      final double k = 2.0 * Math.PI / wavelengthUm;
      final double n2 = immersionIndex * immersionIndex;
      // The integrand oscillates faster further from the axis and from focus: keep at
      // least 10 samples per oscillation.
      final double cycles = (k * dr * (nr - 1) * na
            + k * dz * halfPlanes * (immersionIndex - Math.sqrt(n2 - na * na)))
            / (2.0 * Math.PI);
      final int ns = Math.max(MIN_APERTURE_SAMPLES, (int) Math.ceil(10.0 * cycles) + 1);
      final double ds = na / (ns - 1);
      final double[] s = new double[ns];
      // phase delay of every wave per plane, times s and the weight of the sample
      // (trapezoidal rule)
      final double[][] delayRe = new double[halfPlanes + 1][ns];
      final double[][] delayIm = new double[halfPlanes + 1][ns];
      for (int j = 0; j < ns; j++) {
         s[j] = j * ds;
         final double weight = (j == 0 || j == ns - 1 ? 0.5 : 1.0) * ds * s[j];
         final double u = Math.sqrt(n2 - s[j] * s[j]);
         for (int z = 0; z <= halfPlanes; z++) {
            final double phase = k * z * dz * u;
            delayRe[z][j] = weight * Math.cos(phase);
            delayIm[z][j] = weight * Math.sin(phase);
         }
      }
      final double[][] result = new double[halfPlanes + 1][nr];
      IntStream.range(0, nr).parallel().forEach(i -> {
         final double kr = k * i * dr;
         final double[] bessel = new double[ns];
         for (int j = 0; j < ns; j++) {
            bessel[j] = besselJ0(kr * s[j]);
         }
         for (int z = 0; z <= halfPlanes; z++) {
            double re = 0.0;
            double im = 0.0;
            final double[] dre = delayRe[z];
            final double[] dim = delayIm[z];
            for (int j = 0; j < ns; j++) {
               re += bessel[j] * dre[j];
               im += bessel[j] * dim[j];
            }
            result[z][i] = re * re + im * im;
         }
      });
      return result;
   }

   /**
    * The Bessel function of the first kind of order 0.
    */
   static double besselJ0(double x) {
      return x == 0.0 ? 1.0 : BesselJ.value(0.0, Math.abs(x));
   }

   /**
    * Blurs a function of the radius with a disk: the result at radius r is the mean of the
    * function over a disk around a point at distance r from the axis.
    *
    * @param profile value at the radii 0, dr, 2 dr, ...; taken to be 0 further out
    * @param dr      distance between the radii
    * @param radius  radius of the disk; 0 for no blur
    */
   static double[] blurWithDisk(double[] profile, double dr, double radius) {
      final int nr = profile.length;
      if (!(radius > 0.0)) {
         return profile.clone();
      }
      // rings of equal width, each sampled at angles between 0 and pi (the other half of
      // the ring gives the same values)
      final int rings = Math.max(4, (int) Math.ceil(radius / dr));
      final int angles = 24;
      final double[] cos = new double[angles];
      for (int a = 0; a < angles; a++) {
         cos[a] = Math.cos(Math.PI * (a + 0.5) / angles);
      }
      final double[] result = new double[nr];
      double weightSum = 0.0;
      for (int ring = 0; ring < rings; ring++) {
         weightSum += (ring + 0.5) * angles;
      }
      for (int i = 0; i < nr; i++) {
         final double r = i * dr;
         double sum = 0.0;
         for (int ring = 0; ring < rings; ring++) {
            final double rho = (ring + 0.5) * radius / rings;
            double ringSum = 0.0;
            for (int a = 0; a < angles; a++) {
               final double d = Math.sqrt(Math.max(0.0,
                     r * r + rho * rho + 2.0 * r * rho * cos[a])) / dr;
               final int j = (int) d;
               if (j < nr - 1) {
                  ringSum += profile[j] + (d - j) * (profile[j + 1] - profile[j]);
               }
            }
            // the area of a ring is proportional to its radius
            sum += (ring + 0.5) * ringSum;
         }
         result[i] = sum / weightSum;
      }
      return result;
   }

   /**
    * Radius of the first dark ring of the Airy pattern in microns: 0.61 wavelength / NA.
    */
   static double airyRadiusUm(double wavelengthUm, double na) {
      return 0.61 * wavelengthUm / na;
   }

   /**
    * Distance from focus of the first minimum along the optical axis of a widefield PSF,
    * in microns: 2 n wavelength / NA^2.
    */
   static double axialExtentUm(double wavelengthUm, double na, double immersionIndex) {
      return 2.0 * immersionIndex * wavelengthUm / (na * na);
   }
}
