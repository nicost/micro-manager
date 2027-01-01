// CUDA kernels for the Micro-Manager Deconvolution plugin.
//
// These are loaded by org.micromanager.deconvolution.CudaRichardsonLucy from the
// precompiled file
//    src/main/resources/org/micromanager/deconvolution/decon_kernels.ptx
// After every change to this file, regenerate the PTX on a computer that has the NVIDIA
// CUDA toolkit installed (run from this directory) and commit it together with this file:
//
//    nvcc -ptx -O3 -arch=sm_50 decon_kernels.cu -o ../resources/org/micromanager/deconvolution/decon_kernels.ptx
//
// End users only need an NVIDIA driver, not the toolkit.  A PTX file needs a driver that is
// at least as new as the toolkit it was compiled with, so prefer an older toolkit, and/or
// an explicit low target (e.g. -arch=sm_52 with CUDA 11/12), to support older drivers/GPUs.
//
// All arrays are plain buffers of floats.  Complex arrays hold pairs (real, imaginary);
// their sizes and indices are given in complex elements.  The element-wise kernels are
// launched on a one-dimensional grid with one thread per element, see CudaFft.launch() in
// the Cuda library of Micro-Manager, which also holds the Fourier transform
// (libraries/Cuda).  The kernels that add up are launched with blocks of DECON_SUM_THREADS
// threads, each block handling "perBlock" consecutive elements.
//
// The kernels carry out the steps of CpuRichardsonLucy.java, and decon_split is
// PhotonSplit.java: keep them in step.  The names of the images are those of
// CpuRichardsonLucy.
//
// The element-wise bodies below are plain C++, so that the arithmetic can be tested
// without a GPU: src/test/cuda/kernels_host_test.cpp compiles this file with
// DECON_HOST_TEST defined and runs the bodies in ordinary loops.

#include <cstddef>

#ifdef DECON_HOST_TEST
#include <cmath>
#define DECON_DEVICE static inline
#else
#define DECON_DEVICE __device__ __forceinline__
#endif

typedef long long decon_int64;

// Added to prediction and halves before taking logarithms, and to the prediction before
// dividing by it; DIVERGENCE_FLOOR and RATIO_FLOOR in RichardsonLucy.java.
#define DECON_DIVERGENCE_FLOOR 1e-4f
#define DECON_RATIO_FLOOR 1e-12f
// Counts up to this number are split photon by photon; EXACT_LIMIT in PhotonSplit.java.
#define DECON_EXACT_LIMIT 64
// Threads per block of the kernels that add up; SUM_THREADS in CudaRichardsonLucy.java.
#define DECON_SUM_THREADS 256

// Also turns "not a number" into 0.
DECON_DEVICE float deconPositive(float v) {
   return v > 0.0f ? v : 0.0f;
}

// ----------------------------------------------------------------------------------------
// Random division of photons over two halves
// ----------------------------------------------------------------------------------------

DECON_DEVICE unsigned int deconMix(unsigned int h) {
   h ^= h >> 16;
   h *= 0x85ebca6bu;
   h ^= h >> 13;
   h *= 0xc2b2ae35u;
   h ^= h >> 16;
   return h;
}

// Number of bits that are set.
DECON_DEVICE int deconBitCount(unsigned int v) {
   v = v - ((v >> 1) & 0x55555555u);
   v = (v & 0x33333333u) + ((v >> 2) & 0x33333333u);
   return (int) ((((v + (v >> 4)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24);
}

// The number of photons of voxel "index" that go to the first half.
DECON_DEVICE float deconSplit(float photons, unsigned int key, size_t index) {
   if (!(photons >= 1.0f)) {
      return 0.0f;
   }
   const unsigned int golden = 0x9e3779b9u;
   const unsigned long long wide = (unsigned long long) index;
   const unsigned int h = deconMix(deconMix(key ^ (unsigned int) wide)
                                   + golden * ((unsigned int) (wide >> 32) + 1u));
   const unsigned int r1 = deconMix(h + golden);
   const unsigned int r2 = deconMix(h + 2u * golden);
   if (photons <= (float) DECON_EXACT_LIMIT) {
      // one random bit per photon
      const int count = (int) photons;
      if (count <= 32) {
         return (float) deconBitCount(r1 >> (32 - count));
      }
      return (float) (deconBitCount(r1) + deconBitCount(r2 >> (64 - count)));
   }
   // normal approximation of the binomial distribution (Box-Muller)
   const float u1 = (float) ((r1 >> 8) + 1u) * (1.0f / 16777216.0f);
   const float u2 = (float) (r2 >> 8) * (1.0f / 16777216.0f);
   const float z = sqrtf(-2.0f * logf(u1)) * cosf(6.2831855f * u2);
   const float half = rintf(0.5f * photons + 0.5f * sqrtf(photons) * z);
   return half < 0.0f ? 0.0f : (half > photons ? photons : half);
}

// ----------------------------------------------------------------------------------------
// Element-wise steps
// ----------------------------------------------------------------------------------------

// start = guess + alpha * (guess - previous), not below 0
DECON_DEVICE void deconAccelerate(size_t i, float* start, const float* guess,
                                  const float* previous, float alpha) {
   start[i] = deconPositive(guess[i] + alpha * (guess[i] - previous[i]));
}

// dst (complex) = src (real)
DECON_DEVICE void deconLoad(size_t i, float* dst, const float* src) {
   dst[2 * i] = src[i];
   dst[2 * i + 1] = 0.0f;
}

// data (complex) *= scale
DECON_DEVICE void deconScale(size_t i, float* data, float scale) {
   data[2 * i] *= scale;
   data[2 * i + 1] *= scale;
}

// data *= scale * otf (mode 0), scale * conj(otf) (mode 1) or scale * |otf|^2 (mode 2)
DECON_DEVICE void deconMultiply(size_t i, float* data, const float* otf, int mode,
                                float scale) {
   const float re = data[2 * i];
   const float im = data[2 * i + 1];
   const float hr = otf[2 * i];
   const float hi = otf[2 * i + 1];
   if (mode == 0) {
      data[2 * i] = (re * hr - im * hi) * scale;
      data[2 * i + 1] = (re * hi + im * hr) * scale;
   } else if (mode == 1) {
      data[2 * i] = (re * hr + im * hi) * scale;
      data[2 * i + 1] = (im * hr - re * hi) * scale;
   } else {
      const float h2 = (hr * hr + hi * hi) * scale;
      data[2 * i] = re * h2;
      data[2 * i + 1] = im * h2;
   }
}

// b (complex) = first half of the photons of data
DECON_DEVICE void deconSplitInto(size_t i, float* b, const float* data, unsigned int key) {
   b[2 * i] = deconSplit(data[i], key, i);
   b[2 * i + 1] = 0.0f;
}

// a = data / prediction, with the prediction in the real part of a; with split, the two
// halves (the first in the real part of b) each divided by half the prediction, as real
// and imaginary part
DECON_DEVICE void deconRatios(size_t i, float* a, const float* b, const float* data,
                              int split) {
   const float p = deconPositive(a[2 * i]) + DECON_RATIO_FLOOR;
   if (split) {
      const float half1 = b[2 * i];
      a[2 * i] = half1 / (0.5f * p);
      a[2 * i + 1] = (data[i] - half1) / (0.5f * p);
   } else {
      a[2 * i] = data[i] / p;
      a[2 * i + 1] = 0.0f;
   }
}

// b = (first ratio - 1) * (second ratio - 1): positive where both halves want to change
// the guess in the same direction
DECON_DEVICE void deconConsensus(size_t i, float* b, const float* a) {
   b[2 * i] = (a[2 * i] - 1.0f) * (a[2 * i + 1] - 1.0f);
   b[2 * i + 1] = 0.0f;
}

// guess (which holds the starting point) *= ratio; with consensus the mean of the two
// ratios, and only where the real part of b is not negative.  change = the difference.
DECON_DEVICE void deconUpdate(size_t i, float* guess, float* change, const float* a,
                              const float* b, int consensus) {
   const float start = guess[i];
   float next;
   if (consensus) {
      next = start * (0.5f * (a[2 * i] + a[2 * i + 1]));
      if (b[2 * i] < 0.0f) {
         next = start;
      }
   } else {
      next = start * a[2 * i];
   }
   next = deconPositive(next);
   change[i] = next - start;
   guess[i] = next;
}

// Adds the terms of element i to the five sums for the Kullback-Leibler divergence, see
// RichardsonLucy.divergence(): prediction in the real part of a, first half in that of b.
DECON_DEVICE void deconDivergenceTerms(size_t i, const float* a, const float* b,
                                       const float* data, double* sums) {
   const double p = (double) deconPositive(a[2 * i]) + (double) DECON_DIVERGENCE_FLOOR;
   const float half1 = b[2 * i];
   const double q1 = (double) half1 + (double) DECON_DIVERGENCE_FLOOR;
   const double q2 = (double) (data[i] - half1) + (double) DECON_DIVERGENCE_FLOOR;
   const double logP = log(p);
   sums[0] += p;
   sums[1] += q1;
   sums[2] += q2;
   sums[3] += p * (logP - log(q1));
   sums[4] += p * (logP - log(q2));
}

// Adds the terms of element i to the two sums for the acceleration.
DECON_DEVICE void deconChangeTerms(size_t i, const float* change,
                                   const float* previousChange, double* sums) {
   const double c = (double) previousChange[i];
   sums[0] += (double) change[i] * c;
   sums[1] += c * c;
}

// A double as two floats that add up to it (nearly): results leave the GPU as floats.
DECON_DEVICE void deconStoreSum(float* out, double sum) {
   const float high = (float) sum;
   out[0] = high;
   out[1] = (float) (sum - (double) high);
}

// ----------------------------------------------------------------------------------------
// Kernels.  "count" is the number of elements, which may be less than the number of threads.
// ----------------------------------------------------------------------------------------

#ifndef DECON_HOST_TEST

#define DECON_THREAD ((size_t) blockIdx.x * (size_t) blockDim.x + (size_t) threadIdx.x)

// Adds up NSUMS sums over the elements of a block (TERMS adds the terms of element i to
// the array "sums"), and stores them as 2 * NSUMS floats per block in "out".
#define DECON_SUM_BLOCK(NSUMS, TERMS)                                                      \
   __shared__ double partial[NSUMS][DECON_SUM_THREADS];                                    \
   const size_t first = (size_t) blockIdx.x * (size_t) perBlock;                           \
   size_t end = first + (size_t) perBlock;                                                 \
   if (end > (size_t) count) {                                                             \
      end = (size_t) count;                                                                \
   }                                                                                       \
   double sums[NSUMS];                                                                     \
   for (int k = 0; k < NSUMS; k++) {                                                       \
      sums[k] = 0.0;                                                                       \
   }                                                                                       \
   for (size_t i = first + threadIdx.x; i < end; i += blockDim.x) {                        \
      TERMS;                                                                               \
   }                                                                                       \
   for (int k = 0; k < NSUMS; k++) {                                                       \
      partial[k][threadIdx.x] = sums[k];                                                   \
   }                                                                                       \
   __syncthreads();                                                                        \
   if (threadIdx.x == 0) {                                                                 \
      for (int k = 0; k < NSUMS; k++) {                                                    \
         double sum = 0.0;                                                                 \
         for (unsigned int t = 0; t < blockDim.x; t++) {                                   \
            sum += partial[k][t];                                                          \
         }                                                                                 \
         deconStoreSum(out + 2 * ((size_t) blockIdx.x * NSUMS + k), sum);                  \
      }                                                                                    \
   }

extern "C" {

__global__ void decon_fill(float* dst, decon_int64 count, float value) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      dst[i] = value;
   }
}

__global__ void decon_accelerate(float* start, const float* guess, const float* previous,
                                 decon_int64 count, float alpha) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconAccelerate(i, start, guess, previous, alpha);
   }
}

__global__ void decon_load(float* dst, const float* src, decon_int64 count) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconLoad(i, dst, src);
   }
}

__global__ void decon_scale(float* data, decon_int64 count, float scale) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconScale(i, data, scale);
   }
}

__global__ void decon_multiply(float* data, const float* otf, decon_int64 count, int mode,
                               float scale) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconMultiply(i, data, otf, mode, scale);
   }
}

__global__ void decon_split(float* b, const float* data, decon_int64 count, int key) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconSplitInto(i, b, data, (unsigned int) key);
   }
}

__global__ void decon_ratios(float* a, const float* b, const float* data,
                             decon_int64 count, int split) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconRatios(i, a, b, data, split);
   }
}

__global__ void decon_consensus(float* b, const float* a, decon_int64 count) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconConsensus(i, b, a);
   }
}

__global__ void decon_update(float* guess, float* change, const float* a, const float* b,
                             decon_int64 count, int consensus) {
   const size_t i = DECON_THREAD;
   if (i < (size_t) count) {
      deconUpdate(i, guess, change, a, b, consensus);
   }
}

// out receives 10 floats per block: the five sums of deconDivergenceTerms.
__global__ void decon_divergence_sums(const float* a, const float* b, const float* data,
                                      float* out, decon_int64 count, decon_int64 perBlock) {
   DECON_SUM_BLOCK(5, deconDivergenceTerms(i, a, b, data, sums))
}

// out receives 4 floats per block: the two sums of deconChangeTerms.
__global__ void decon_change_sums(const float* change, const float* previousChange,
                                  float* out, decon_int64 count, decon_int64 perBlock) {
   DECON_SUM_BLOCK(2, deconChangeTerms(i, change, previousChange, sums))
}

}  // extern "C"

#endif
