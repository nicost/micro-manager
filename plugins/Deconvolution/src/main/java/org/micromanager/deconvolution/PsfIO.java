package org.micromanager.deconvolution;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.process.FloatProcessor;
import java.io.File;
import java.io.IOException;

/**
 * Reads and writes point spread functions as TIFF stacks, by way of ImageJ.
 */
final class PsfIO {
   private PsfIO() {
   }

   /**
    * Reads a z-stack.  Of a file with several channels or time points, the first of each
    * is used.  Pixel size and z step are taken from the file; they are 0 when the file
    * does not give them in a unit of length.
    *
    * @throws IOException when the file can not be read as an image
    */
   static Psf read(File file) throws IOException {
      if (!file.isFile()) {
         throw new IOException("The PSF file " + file + " does not exist");
      }
      final ImagePlus imp = IJ.openImage(file.getAbsolutePath());
      if (imp == null) {
         throw new IOException("The PSF file " + file + " can not be read as an image");
      }
      try {
         final int nz = imp.getNSlices();
         final int ny = imp.getHeight();
         final int nx = imp.getWidth();
         final ImageStack stack = imp.getStack();
         final float[][] planes = new float[nz][];
         for (int z = 0; z < nz; z++) {
            final float[] pixels = (float[]) stack.getProcessor(imp.getStackIndex(1, z + 1, 1))
                  .convertToFloat().getPixels();
            planes[z] = pixels.clone();
         }
         final Calibration calibration = imp.getCalibration();
         final double toMicrons = micronsPerUnit(calibration.getUnit());
         return new Psf(nz, ny, nx, planes, toMicrons * calibration.pixelWidth,
               toMicrons * calibration.pixelDepth);
      } finally {
         imp.close();
      }
   }

   /**
    * Writes a stack as a 32-bit TIFF file that records pixel size and z step.
    */
   static void write(Psf psf, File file) throws IOException {
      final ImageStack stack = new ImageStack(psf.nx, psf.ny);
      for (int z = 0; z < psf.nz; z++) {
         stack.addSlice("", new FloatProcessor(psf.nx, psf.ny, psf.planes[z].clone()));
      }
      final ImagePlus imp = new ImagePlus(file.getName(), stack);
      if (psf.pixelSizeUm > 0.0 && psf.zStepUm > 0.0) {
         final Calibration calibration = imp.getCalibration();
         calibration.pixelWidth = psf.pixelSizeUm;
         calibration.pixelHeight = psf.pixelSizeUm;
         calibration.pixelDepth = psf.zStepUm;
         calibration.setUnit("micron");
      }
      final FileSaver saver = new FileSaver(imp);
      final boolean saved = psf.nz > 1 ? saver.saveAsTiffStack(file.getAbsolutePath())
            : saver.saveAsTiff(file.getAbsolutePath());
      if (!saved) {
         throw new IOException("The PSF could not be saved as " + file);
      }
   }

   /**
    * Length in microns of a unit as ImageJ names it; 0 when it is not a unit of length
    * that we know.
    */
   static double micronsPerUnit(String unit) {
      if (unit == null) {
         return 0.0;
      }
      final String u = unit.trim().toLowerCase();
      // "um" with the micro sign or the Greek letter mu
      final boolean microMeter = u.length() == 2 && u.charAt(1) == 'm'
            && (u.charAt(0) == 0xb5 || u.charAt(0) == 0x3bc);
      if (u.equals("micron") || u.equals("microns") || u.equals("um") || microMeter) {
         return 1.0;
      }
      if (u.equals("nm")) {
         return 0.001;
      }
      if (u.equals("mm")) {
         return 1000.0;
      }
      return 0.0;
   }
}
