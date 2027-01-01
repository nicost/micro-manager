package org.micromanager.deconvolution;

import java.io.IOException;

/**
 * Richardson-Lucy deconvolution with gradient consensus, accelerated as described by
 * Biggs and Andrews.
 *
 * <p>Richardson-Lucy deconvolution improves a guess of the object step by step: the guess
 * is blurred with the point spread function (PSF), the recorded image is divided by the
 * result, and the guess is multiplied by that ratio, blurred with the mirrored PSF.  The
 * more steps, the sharper the result, but beyond some point the steps only sharpen noise.
 *
 * <p>Gradient consensus (Andrew York, James Manton) finds that point.  Every step, the
 * photons of the recorded image are divided at random over two halves, which are
 * independent measurements of the same object.  A voxel of the guess is changed only
 * where both halves agree on the direction of the change, judged from the neighborhood
 * that the voxel affects; and the iterations end when the blurred guess no longer gets
 * closer to the halves.  This needs the image in photons: see {@link Settings}.
 *
 * <p>The acceleration (Biggs and Andrews, Applied Optics 36, 1766, 1997) starts every
 * step from a point beyond the current guess, in the direction in which the guess was
 * moving, which saves about half of the steps or more.
 *
 * <p>This class holds the steps; the arithmetic on the images is done by a
 * {@link Backend}: {@link CpuRichardsonLucy} or {@link CudaRichardsonLucy}.  It is a port
 * of deconvolve_gradient_consensus.py of the UCSF-CALM image analysis workshop, which
 * derives from code by James Manton.
 */
final class RichardsonLucy {
   /** Bytes per voxel (padding included) that a backend needs for its images. */
   static final long BYTES_PER_VOXEL = 48;

   private RichardsonLucy() {
   }

   /**
    * How to deconvolve.
    */
   static final class Settings {
      /** Camera value without light, in camera counts. */
      final float offset;
      /** Photons (photo-electrons) per camera count. */
      final float photonsPerCount;
      /** False for a fixed number of plain accelerated Richardson-Lucy steps. */
      final boolean gradientConsensus;
      /** Number of steps at most; without gradient consensus, the number of steps. */
      final int maxIterations;
      /**
       * True to end when the blurred guess gets further from either half of the photons,
       * false to end only when it gets further from both.
       */
      final boolean stopWhenEither;
      /** Seed of the random division of photons; the same seed gives the same result. */
      final long seed;

      Settings(double offset, double photonsPerCount, boolean gradientConsensus,
               int maxIterations, boolean stopWhenEither, long seed) {
         if (!(photonsPerCount > 0.0)) {
            throw new IllegalArgumentException(
                  "The number of photons per camera count must be positive");
         }
         if (maxIterations < 1) {
            throw new IllegalArgumentException("The number of iterations must be at least 1");
         }
         this.offset = (float) offset;
         this.photonsPerCount = (float) photonsPerCount;
         this.gradientConsensus = gradientConsensus;
         this.maxIterations = maxIterations;
         this.stopWhenEither = stopWhenEither;
         this.seed = seed;
      }
   }

   /**
    * Sizes of a stack and of the padded stack that is deconvolved.  Fourier transforms
    * treat an image as if it repeats itself, so that without padding light from one side
    * of the image would end up at the opposite side.  The padding holds the mirror image
    * of the data next to it.
    */
   static final class Geometry {
      final int nz;
      final int ny;
      final int nx;
      /** Voxels added before the data along z, y and x; the rest is added after it. */
      final int padZ;
      final int padY;
      final int padX;
      final int paddedNz;
      final int paddedNy;
      final int paddedNx;

      /**
       * Pads by at least the given amounts at either side, and further up to sizes for
       * which Fourier transforms are fast.
       *
       * @param nz    number of planes of the stack
       * @param ny    number of rows
       * @param nx    number of columns
       * @param padZ  planes to add at either end
       * @param padXy pixels to add at all four sides
       */
      Geometry(int nz, int ny, int nx, int padZ, int padXy) {
         if (nz < 1 || ny < 1 || nx < 1 || padZ < 0 || padXy < 0) {
            throw new IllegalArgumentException("Invalid stack size");
         }
         this.nz = nz;
         this.ny = ny;
         this.nx = nx;
         this.padZ = padZ;
         this.padY = padXy;
         this.padX = padXy;
         paddedNz = fastSize(nz + 2 * padZ);
         paddedNy = fastSize(ny + 2 * padXy);
         paddedNx = fastSize(nx + 2 * padXy);
      }

      long paddedVoxels() {
         return (long) paddedNz * paddedNy * paddedNx;
      }

      int paddedPlaneSize() {
         return paddedNy * paddedNx;
      }

      /**
       * The slice of the stack that a plane of the padded stack is a copy of.
       */
      int sourceSlice(int paddedPlane) {
         return reflect(paddedPlane - padZ, nz);
      }

      @Override
      public String toString() {
         return nz + " x " + ny + " x " + nx + " voxels (padded to " + paddedNz + " x "
               + paddedNy + " x " + paddedNx + ")";
      }
   }

   /**
    * The arithmetic of the deconvolution on images of one size.  The backend holds these
    * images: the recorded image in photons, the current and the previous guess, the
    * starting point of the step at hand, the last two changes of the guess, and two
    * images to work in.
    */
   interface Backend extends AutoCloseable {
      Geometry geometry();

      /**
       * Sets the point spread function.  Does nothing when it is the one that was set last.
       */
      void setPsf(PsfModel psf) throws IOException;

      /**
       * Sets the image to deconvolve: converts camera counts to photons and pads.
       *
       * @param slices the stack in camera counts, each slice row after row
       * @return the mean number of photons per voxel
       */
      double setData(float[][] slices, float offset, float photonsPerCount)
            throws IOException;

      /**
       * Sets the current and the previous guess to a constant, and the changes to 0.
       */
      void start(float value) throws IOException;

      /**
       * Computes the starting point of the next step: the guess plus alpha times its
       * difference with the previous guess (not below 0).
       */
      void accelerate(float alpha) throws IOException;

      /**
       * Blurs the starting point with the PSF: what the microscope would record of it.
       */
      void predict() throws IOException;

      /**
       * Divides the photons of the recorded image at random over two halves.
       *
       * @param key see {@link PhotonSplit#key}
       */
      void split(int key) throws IOException;

      /**
       * Sums for the Kullback-Leibler divergence of the prediction to the two halves, to
       * be called after {@link #predict} and {@link #split}.
       *
       * @return see {@link RichardsonLucy#divergence}
       */
      double[] divergenceSums() throws IOException;

      /**
       * Divides the recorded image (or with split, each of its halves) by the prediction,
       * and blurs the result with the mirrored PSF.
       */
      void ratios(boolean split) throws IOException;

      /**
       * Computes where the two halves agree on the direction in which to change the
       * guess, after {@link #ratios ratios(true)}.
       */
      void consensus() throws IOException;

      /**
       * Makes the step.  The guess becomes the previous guess, and the new guess is the
       * starting point times the ratio (with consensus: the mean of the two ratios, and
       * only where the halves agree).  Records the change from the starting point.
       */
      void update(boolean consensus) throws IOException;

      /**
       * For the acceleration.
       *
       * @return the sum over all voxels of the products of the last change and the change
       *         before it, and of the squares of the change before it
       */
      double[] changeProducts() throws IOException;

      /**
       * The guess, without the padding.
       *
       * @param previous true for the previous guess
       * @return the slices, in photons
       */
      float[][] result(boolean previous) throws IOException;

      /**
       * What carries out the computation, for the log.
       */
      String description();

      @Override
      void close();
   }

   /**
    * Is told about progress, and can end the deconvolution.
    */
   interface Progress {
      /**
       * Called before every iteration.
       *
       * @param iteration number of iterations that were completed
       * @return false to give up
       */
      boolean proceed(int iteration);
   }

   /**
    * The outcome of a deconvolution.
    */
   static final class Result {
      /** The deconvolved stack in photons. */
      final float[][] slices;
      /** Number of changes of the guess that made it into the result. */
      final int iterations;
      /** Whether the iterations ended because more of them would no longer improve. */
      final boolean converged;

      Result(float[][] slices, int iterations, boolean converged) {
         this.slices = slices;
         this.iterations = iterations;
         this.converged = converged;
      }
   }

   /**
    * Deconvolves a stack.
    *
    * @param backend  prepared for stacks of this size
    * @param slices   the stack in camera counts, each slice row after row
    * @param psf      point spread function on the sampling grid of the stack
    * @param progress can be null
    * @return the result, or null when progress gave up
    */
   static Result run(Backend backend, float[][] slices, PsfModel psf, Settings settings,
                     Progress progress) throws IOException {
      backend.setPsf(psf);
      final double mean = backend.setData(slices, settings.offset, settings.photonsPerCount);
      backend.start((float) mean);
      double previous1 = Double.POSITIVE_INFINITY;
      double previous2 = Double.POSITIVE_INFINITY;
      double alpha = 0.0;
      int iterations = 0;
      boolean converged = false;
      while (iterations < settings.maxIterations) {
         if (progress != null && !progress.proceed(iterations)) {
            return null;
         }
         backend.accelerate((float) alpha);
         backend.predict();
         if (settings.gradientConsensus) {
            backend.split(PhotonSplit.key(settings.seed, iterations));
            final double[] sums = backend.divergenceSums();
            final double divergence1 = divergence(sums, 0);
            final double divergence2 = divergence(sums, 1);
            // written such that "not a number" counts as worse
            final boolean worse1 = !(divergence1 <= previous1);
            final boolean worse2 = !(divergence2 <= previous2);
            if (settings.stopWhenEither ? worse1 || worse2 : worse1 && worse2) {
               // Going on from the current guess makes things worse: return the guess
               // before it, as the code this derives from does.
               converged = true;
               break;
            }
            previous1 = divergence1;
            previous2 = divergence2;
         }
         backend.ratios(settings.gradientConsensus);
         if (settings.gradientConsensus) {
            backend.consensus();
         }
         backend.update(settings.gradientConsensus);
         final double[] products = backend.changeProducts();
         alpha = products[1] > 0.0 ? products[0] / products[1] : 0.0;
         alpha = alpha > 0.0 ? Math.min(alpha, 1.0) : 0.0;
         iterations++;
      }
      if (converged && iterations > 0) {
         iterations--;
      }
      return new Result(backend.result(converged), iterations, converged);
   }

   /**
    * The Kullback-Leibler divergence of the prediction p to one half q of the photons,
    * both first scaled to a sum of 1: the sum of p (log p - log q).  It is smaller the
    * more alike p and q are.
    *
    * @param sums the sums over all voxels of p, q1, q2, p (log p - log q1) and
    *             p (log p - log q2), before scaling
    * @param half 0 or 1
    */
   static double divergence(double[] sums, int half) {
      return sums[3 + half] / sums[0] - Math.log(sums[0]) + Math.log(sums[1 + half]);
   }

   /** Added to prediction and halves before taking logarithms, in photons. */
   static final float DIVERGENCE_FLOOR = 1e-4f;
   /** Added to the prediction before dividing by it, in photons. */
   static final float RATIO_FLOOR = 1e-12f;

   /**
    * The smallest size of at least n that has no other prime factors than 2, 3, 5 and 7,
    * for which Fourier transforms are fast.
    */
   static int fastSize(int n) {
      for (int size = Math.max(n, 1); ; size++) {
         int rest = size;
         for (int p : new int[] {2, 3, 5, 7}) {
            while (rest % p == 0) {
               rest /= p;
            }
         }
         if (rest == 1) {
            return size;
         }
      }
   }

   /**
    * Index into an array of length n for a position i outside it, as if the array is
    * continued by its mirror images: -1 gives 0, -2 gives 1, n gives n - 1, and so on.
    */
   static int reflect(int i, int n) {
      final int m = Math.floorMod(i, 2 * n);
      return m < n ? m : 2 * n - 1 - m;
   }

   /**
    * One plane of the padded stack in photons.
    *
    * @param slice  the slice of the stack that the plane is a copy of, in camera counts
    * @param result receives the padded plane
    * @return the sum of the plane
    */
   static double paddedPlane(float[] slice, Geometry g, float offset, float photonsPerCount,
                             float[] result) {
      final int[] sourceX = new int[g.paddedNx];
      for (int x = 0; x < g.paddedNx; x++) {
         sourceX[x] = reflect(x - g.padX, g.nx);
      }
      double sum = 0.0;
      for (int y = 0; y < g.paddedNy; y++) {
         final int row = reflect(y - g.padY, g.ny) * g.nx;
         final int out = y * g.paddedNx;
         for (int x = 0; x < g.paddedNx; x++) {
            final float photons = toPhotons(slice[row + sourceX[x]], offset, photonsPerCount);
            result[out + x] = photons;
            sum += photons;
         }
      }
      return sum;
   }

   /**
    * Camera counts to a whole number of photons, at least 0.
    */
   static float toPhotons(float counts, float offset, float photonsPerCount) {
      final float photons = (float) Math.rint((counts - offset) * photonsPerCount);
      return photons > 0.0f ? photons : 0.0f;
   }

   /**
    * Removes the padding from a plane of the padded stack.
    */
   static float[] cropPlane(float[] padded, Geometry g) {
      final float[] result = new float[g.ny * g.nx];
      for (int y = 0; y < g.ny; y++) {
         System.arraycopy(padded, (y + g.padY) * g.paddedNx + g.padX, result, y * g.nx, g.nx);
      }
      return result;
   }
}
