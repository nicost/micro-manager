package org.micromanager.deconvolution;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorFactory;

/**
 * Creates DeconvolutionProcessors.  Also holds what should outlive a single acquisition:
 * the point spread functions (which take time to compute or read, and stay the same as
 * long as the settings and the sampling of the data do) and the bookkeeping of output
 * windows.
 */
class DeconvolutionFactory implements ProcessorFactory {
   private static final int MAX_CACHED_PSFS = 8;
   /** Padding at the sides, in Airy disk radii; at least MIN_PAD_XY pixels. */
   private static final double PAD_AIRY_RADII = 6.0;
   private static final int MIN_PAD_XY = 8;
   private static final int MAX_PAD_XY = 64;
   /** Padding at the ends, in distances to the first axial minimum of the PSF. */
   private static final double PAD_AXIAL_EXTENTS = 2.0;
   private static final int MIN_PAD_Z = 2;
   /** The PSF is cut off this many Airy disk radii outside the cone of light. */
   private static final double PSF_MARGIN_AIRY_RADII = 10.0;

   private final PropertyMap settings_;
   private final Studio studio_;
   private final DeconvolutionOutputManager outputManager_;
   private final Map<String, PsfModel> psfs_ =
         new LinkedHashMap<String, PsfModel>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, PsfModel> eldest) {
               return size() > MAX_CACHED_PSFS;
            }
         };

   public DeconvolutionFactory(PropertyMap settings, Studio studio) {
      settings_ = settings;
      studio_ = studio;
      outputManager_ = new DeconvolutionOutputManager(studio);
   }

   @Override
   public Processor createProcessor() {
      return new DeconvolutionProcessor(settings_, studio_, this, outputManager_);
   }

   /**
    * The settings of a channel: those of the channel table, or for a channel that is not
    * in the table, the default wavelengths and a theoretical PSF.
    */
   static ChannelSettings channelSettings(PropertyMap settings, String channelName) {
      final ChannelSettings listed = ChannelSettings.find(ChannelSettings.parse(
            settings.getString(DeconvolutionPlugin.CHANNEL_TABLE, "")), channelName);
      if (listed != null) {
         return listed;
      }
      return new ChannelSettings(channelName,
            settings.getDouble(DeconvolutionPlugin.EXCITATION_NM,
                  DeconvolutionPlugin.DEFAULT_EXCITATION_NM),
            settings.getDouble(DeconvolutionPlugin.EMISSION_NM,
                  DeconvolutionPlugin.DEFAULT_EMISSION_NM), "");
   }

   /**
    * Decides how much to pad stacks of the given size.  The padding follows from the size
    * of the point spread function at the longest emission wavelength in the settings, so
    * that all channels of an acquisition are padded alike.
    */
   static RichardsonLucy.Geometry geometry(PropertyMap settings, int nz, int ny, int nx,
                                           double pixelSizeUm, double zStepUm) {
      double emissionNm = settings.getDouble(DeconvolutionPlugin.EMISSION_NM,
            DeconvolutionPlugin.DEFAULT_EMISSION_NM);
      final List<ChannelSettings> channels = ChannelSettings.parse(
            settings.getString(DeconvolutionPlugin.CHANNEL_TABLE, ""));
      for (ChannelSettings channel : channels) {
         emissionNm = Math.max(emissionNm, channel.emissionNm);
      }
      final double na = settings.getDouble(DeconvolutionPlugin.NA,
            DeconvolutionPlugin.DEFAULT_NA);
      final double index = settings.getDouble(DeconvolutionPlugin.IMMERSION_INDEX,
            DeconvolutionPlugin.DEFAULT_IMMERSION_INDEX);
      if (!(na > 0.0) || !(emissionNm > 0.0) || !(index > 0.0)) {
         throw new IllegalArgumentException(
               "Numerical aperture, refractive index and wavelength must be positive");
      }
      final double airyUm = TheoreticalPsf.airyRadiusUm(emissionNm / 1000.0, na);
      final double axialUm = TheoreticalPsf.axialExtentUm(emissionNm / 1000.0, na, index);
      final int padXy = (int) Math.min(MAX_PAD_XY,
            Math.max(MIN_PAD_XY, Math.ceil(PAD_AIRY_RADII * airyUm / pixelSizeUm)));
      final int padZ = (int) Math.min(Math.max(MIN_PAD_Z, nz / 2),
            Math.max(MIN_PAD_Z, Math.ceil(PAD_AXIAL_EXTENTS * axialUm / zStepUm)));
      return new RichardsonLucy.Geometry(nz, ny, nx, padZ, padXy);
   }

   /**
    * Returns the point spread function for a channel on the sampling grid of the data,
    * computing or reading it only when it was not asked for before.
    *
    * @param channelName name of the channel; may be empty
    * @param g           sizes of the stacks to deconvolve
    * @throws IOException              when the file of a measured PSF can not be read
    * @throws IllegalArgumentException when the settings make no sense
    */
   synchronized PsfModel getPsf(String channelName, RichardsonLucy.Geometry g,
                                double pixelSizeUm, double zStepUm) throws IOException {
      final ChannelSettings channel = channelSettings(settings_, channelName);
      final String key;
      final File file = channel.psfFile.isEmpty() ? null : new File(channel.psfFile);
      TheoreticalPsf.Parameters parameters = null;
      if (file != null) {
         key = "file " + file.getAbsolutePath() + " " + file.lastModified() + " "
               + pixelSizeUm + " " + zStepUm;
      } else {
         parameters = theoreticalParameters(settings_, channel, g, pixelSizeUm, zStepUm);
         key = parameters.key();
      }
      PsfModel psf = psfs_.get(key);
      if (psf == null) {
         final long start = System.currentTimeMillis();
         if (file != null) {
            final Psf measured = PsfIO.read(file);
            if (!(measured.pixelSizeUm > 0.0) || !(measured.zStepUm > 0.0)) {
               studio_.logs().logMessage("Deconvolution: the PSF file " + file
                     + " does not record its pixel size and z step; assuming those of"
                     + " the data.");
            }
            psf = MeasuredPsf.prepare(measured, pixelSizeUm, zStepUm, file.getName());
         } else {
            psf = TheoreticalPsf.compute(parameters);
         }
         studio_.logs().logMessage("Deconvolution: prepared " + psf.description()
               + " in " + (System.currentTimeMillis() - start) + " ms");
         psfs_.put(key, psf);
      }
      return psf;
   }

   /**
    * The parameters of the theoretical PSF of a channel, large enough for stacks of the
    * given sizes.
    */
   static TheoreticalPsf.Parameters theoreticalParameters(
         PropertyMap settings, ChannelSettings channel, RichardsonLucy.Geometry g,
         double pixelSizeUm, double zStepUm) {
      final double na = settings.getDouble(DeconvolutionPlugin.NA,
            DeconvolutionPlugin.DEFAULT_NA);
      final double index = settings.getDouble(DeconvolutionPlugin.IMMERSION_INDEX,
            DeconvolutionPlugin.DEFAULT_IMMERSION_INDEX);
      final double emissionUm = channel.emissionNm / 1000.0;
      final int halfPlanes = g.paddedNz / 2;
      // Out of focus, the light of a point spreads over a cone.  Further from the axis
      // than that cone (and the padded stack) reaches, there is nothing worth computing.
      int radiusPixels = Math.max(g.paddedNy, g.paddedNx) / 2;
      if (na > 0.0 && na < index && emissionUm > 0.0) {
         final double coneUm = halfPlanes * zStepUm * na / Math.sqrt(index * index - na * na)
               + PSF_MARGIN_AIRY_RADII * TheoreticalPsf.airyRadiusUm(emissionUm, na);
         radiusPixels = (int) Math.min(radiusPixels, Math.ceil(coneUm / pixelSizeUm));
      }
      return new TheoreticalPsf.Parameters(
            TheoreticalPsf.Modality.fromName(
                  settings.getString(DeconvolutionPlugin.MODALITY, "")),
            na, index, emissionUm, channel.excitationNm / 1000.0,
            settings.getDouble(DeconvolutionPlugin.PINHOLE_UM,
                  DeconvolutionPlugin.DEFAULT_PINHOLE_UM),
            settings.getDouble(DeconvolutionPlugin.SHEET_FWHM_UM,
                  DeconvolutionPlugin.DEFAULT_SHEET_FWHM_UM),
            pixelSizeUm, zStepUm, halfPlanes, Math.max(radiusPixels, 1));
   }
}
