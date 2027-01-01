package org.micromanager.deconvolution;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.micromanager.cuda.CudaFftLibrary;

/**
 * Compares deconvolution on the GPU with deconvolution on the CPU.  The tests are skipped
 * on computers without an NVIDIA GPU, and when the precompiled kernels
 * (decon_kernels.ptx) are not part of the build.
 */
public class CudaRichardsonLucyTest {
   private static final int NZ = 24;
   private static final int NY = 64;
   private static final int NX = 64;

   @Before
   public void needsCuda() {
      Assume.assumeTrue("CUDA not available: " + CudaRichardsonLucy.unavailableReason(),
            CudaRichardsonLucy.isAvailable());
   }

   private static float[][] counts(PsfModel psf) {
      return HelperSynthetic.camera(HelperSynthetic.blur(
            HelperSynthetic.object(NZ, NY, NX, 90000.0f, 1), NY, NX, psf, 60.0f), 0.5f,
            100.0f, 2);
   }

   private static void compare(boolean allowCufft, RichardsonLucy.Geometry g)
         throws IOException {
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final float[][] counts = counts(psf);
      try (CpuRichardsonLucy cpu = new CpuRichardsonLucy(g);
            CudaRichardsonLucy cuda = new CudaRichardsonLucy(0, g, allowCufft)) {
         assertEquals(cuda.description(), allowCufft, cuda.fft().usesCufft());
         // Without gradient consensus nothing is random, and both must give the same
         // result but for rounding.
         final RichardsonLucy.Settings plain =
               new RichardsonLucy.Settings(100.0, 0.5, false, 20, true, 0);
         final RichardsonLucy.Result onCpu = RichardsonLucy.run(cpu, counts, psf, plain, null);
         final RichardsonLucy.Result onGpu = RichardsonLucy.run(cuda, counts, psf, plain, null);
         assertEquals(20, onGpu.iterations);
         double largest = 0.0;
         for (float[] plane : onCpu.slices) {
            for (float v : plane) {
               largest = Math.max(largest, v);
            }
         }
         final double difference = HelperSynthetic.rmsDifference(onCpu.slices, onGpu.slices);
         assertTrue(cuda.description() + ": difference " + difference + " of " + largest,
               difference < 1e-4 * largest);

         // With gradient consensus the two differ in the rounding of the random halves
         // of bright voxels, so that they may end an iteration or so apart.
         final RichardsonLucy.Settings consensus =
               new RichardsonLucy.Settings(100.0, 0.5, true, 500, true, 0);
         final RichardsonLucy.Result cpuConsensus =
               RichardsonLucy.run(cpu, counts, psf, consensus, null);
         final RichardsonLucy.Result gpuConsensus =
               RichardsonLucy.run(cuda, counts, psf, consensus, null);
         assertTrue(gpuConsensus.converged);
         assertTrue(cuda.description() + ": " + cpuConsensus.iterations + " and "
               + gpuConsensus.iterations + " iterations",
               Math.abs(cpuConsensus.iterations - gpuConsensus.iterations)
                     <= Math.max(3, cpuConsensus.iterations / 4));
         assertEquals(HelperSynthetic.sum(cpuConsensus.slices),
               HelperSynthetic.sum(gpuConsensus.slices),
               0.01 * HelperSynthetic.sum(cpuConsensus.slices));
      }
   }

   @Test
   public void matchesCpuWithBuiltInFft() throws IOException {
      compare(false, new RichardsonLucy.Geometry(NZ, NY, NX, 6, 12));
   }

   @Test
   public void matchesCpuWithCufft() throws IOException {
      Assume.assumeTrue("cuFFT not available: " + CudaFftLibrary.unavailableReason(),
            CudaFftLibrary.isAvailable());
      compare(true, new RichardsonLucy.Geometry(NZ, NY, NX, 6, 12));
   }

   @Test
   public void sumsOfBlocksAddUp() throws IOException {
      // more voxels than one block of the kernels that add up handles
      final RichardsonLucy.Geometry g = new RichardsonLucy.Geometry(NZ, NY, NX, 0, 0);
      final PsfModel psf = HelperSynthetic.psf(TheoreticalPsf.Modality.CONFOCAL);
      final float[][] counts = counts(psf);
      try (CpuRichardsonLucy cpu = new CpuRichardsonLucy(g);
            CudaRichardsonLucy cuda = new CudaRichardsonLucy(0, g, false)) {
         for (RichardsonLucy.Backend backend : new RichardsonLucy.Backend[] {cpu, cuda}) {
            backend.setPsf(psf);
            backend.start((float) backend.setData(counts, 100.0f, 0.5f));
            backend.accelerate(0.0f);
            backend.predict();
            backend.split(PhotonSplit.key(0, 0));
         }
         final double[] expected = cpu.divergenceSums();
         final double[] actual = cuda.divergenceSums();
         for (int k = 0; k < 5; k++) {
            assertEquals("sum " + k, expected[k], actual[k], 1e-4 * Math.abs(expected[k]));
         }
         assertEquals(RichardsonLucy.divergence(expected, 0),
               RichardsonLucy.divergence(actual, 0), 1e-3);
      }
   }
}
