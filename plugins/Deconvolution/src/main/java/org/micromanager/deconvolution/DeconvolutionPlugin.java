package org.micromanager.deconvolution;

import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.ProcessorConfigurator;
import org.micromanager.data.ProcessorFactory;
import org.micromanager.data.ProcessorPlugin;
import org.scijava.plugin.Plugin;
import org.scijava.plugin.SciJavaPlugin;

/**
 * On-the-fly processor that deconvolves fluorescence z-stacks.  The raw images pass
 * through unchanged; for each z-stack a deconvolved stack is written to a separate
 * datastore.
 *
 * <p>The method is Richardson-Lucy deconvolution with gradient consensus, accelerated as
 * described by Biggs and Andrews, see {@link RichardsonLucy}.  The point spread function
 * is computed from the properties of the microscope, or measured.</p>
 */
@Plugin(type = ProcessorPlugin.class)
public class DeconvolutionPlugin implements ProcessorPlugin, SciJavaPlugin {
   static final String NAME = "Deconvolution";
   static final String HELP_TEXT =
         "Deconvolves fluorescence z-stacks (Richardson-Lucy with gradient consensus)";
   static final String VERSION = "0.1";
   static final String COPYRIGHT = "Regents of the University of California, 2027";

   // Settings keys.
   /** Kind of microscope: the name of a {@link TheoreticalPsf.Modality}. */
   static final String MODALITY = "modality";
   static final String NA = "numericalAperture";
   static final String IMMERSION_INDEX = "immersionIndex";
   /** Wavelengths for channels that are not in the channel table. */
   static final String EXCITATION_NM = "excitationNm";
   static final String EMISSION_NM = "emissionNm";
   /** Confocal: diameter of the pinhole divided by the magnification, in microns. */
   static final String PINHOLE_UM = "pinholeUm";
   /** Light sheet: thickness (full width at half maximum) of the sheet in microns. */
   static final String SHEET_FWHM_UM = "sheetFwhmUm";
   /** Wavelengths and measured PSF per channel, see {@link ChannelSettings}. */
   static final String CHANNEL_TABLE = "channelTable";
   /** Camera value without light, in camera counts. */
   static final String CAMERA_OFFSET = "cameraOffset";
   static final String PHOTONS_PER_COUNT = "photonsPerCount";
   static final String GRADIENT_CONSENSUS = "gradientConsensus";
   static final String MAX_ITERATIONS = "maxIterations";
   static final String STOP_WHEN_EITHER = "stopWhenEither";
   static final String SEED = "seed";
   /** Name of the channel to process; empty means all channels. */
   static final String CHANNEL = "channel";
   static final String OUTPUT_OPTION = "outputOption";
   static final String OUTPUT_PATH = "outputPath";
   static final String SHOW = "show";
   /** Whether to deconvolve on an NVIDIA GPU, when there is one. */
   static final String USE_CUDA = "useCuda";
   /** Name of the GPU to use, as listed by CudaRichardsonLucy.deviceNames(). */
   static final String CUDA_DEVICE = "cudaDevice";
   static final String CUFFT_HINT_SHOWN = "cufftHintShown";
   /** Size of the PSF to extract from beads, in microns. */
   static final String BEAD_SIZE_XY_UM = "beadSizeXyUm";
   static final String BEAD_SIZE_Z_UM = "beadSizeZUm";

   static final String OPTION_RAM = "In RAM";
   static final String OPTION_MULTI_TIFF = "Image Stack File";

   // Defaults: a 1.4 NA oil objective and a green fluorophore.
   static final double DEFAULT_NA = 1.4;
   static final double DEFAULT_IMMERSION_INDEX = 1.515;
   static final double DEFAULT_EXCITATION_NM = 488.0;
   static final double DEFAULT_EMISSION_NM = 520.0;
   static final double DEFAULT_PINHOLE_UM = 0.5;
   static final double DEFAULT_SHEET_FWHM_UM = 2.0;
   static final double DEFAULT_CAMERA_OFFSET = 0.0;
   static final double DEFAULT_PHOTONS_PER_COUNT = 1.0;
   static final double DEFAULT_MAX_ITERATIONS = 100.0;
   static final double DEFAULT_BEAD_SIZE_XY_UM = 4.0;
   static final double DEFAULT_BEAD_SIZE_Z_UM = 8.0;

   private Studio studio_;

   @Override
   public void setContext(Studio studio) {
      studio_ = studio;
   }

   @Override
   public ProcessorConfigurator createConfigurator(PropertyMap settings) {
      return DeconvolutionConfigurator.shared(settings, studio_);
   }

   @Override
   public ProcessorFactory createFactory(PropertyMap settings) {
      return new DeconvolutionFactory(settings, studio_);
   }

   @Override
   public String getName() {
      return NAME;
   }

   @Override
   public String getHelpText() {
      return HELP_TEXT;
   }

   @Override
   public String getVersion() {
      return VERSION;
   }

   @Override
   public String getCopyright() {
      return COPYRIGHT;
   }
}
