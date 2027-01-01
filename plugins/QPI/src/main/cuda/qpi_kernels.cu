// CUDA kernels for the Micro-Manager QPI plugin.
//
// These are loaded by org.micromanager.qpi.CudaPhase from the precompiled file
//    src/main/resources/org/micromanager/qpi/qpi_kernels.ptx
// After every change to this file, regenerate the PTX on a computer that has the NVIDIA
// CUDA toolkit installed (run from this directory) and commit it together with this file:
//
//    nvcc -ptx -O3 -arch=sm_50 qpi_kernels.cu -o ../resources/org/micromanager/qpi/qpi_kernels.ptx
//
// End users only need an NVIDIA driver, not the toolkit.  A PTX file needs a driver that is
// at least as new as the toolkit it was compiled with, so prefer an older toolkit, and/or
// an explicit low target (e.g. -arch=sm_52 with CUDA 11/12), to support older drivers/GPUs.
//
// All arrays are plain buffers of floats.  Complex arrays hold pairs (real, imaginary);
// their sizes and indices are given in complex elements.  Every kernel is launched on a
// one-dimensional grid with one thread per element, see CudaFft.launch() in the Cuda
// library of Micro-Manager, which also holds the Fourier transform (libraries/Cuda).
//
// The element-wise bodies below are plain C++, so that the arithmetic can be tested
// without a GPU: src/test/cuda/kernels_host_test.cpp compiles this file with
// QPI_HOST_TEST defined and runs the bodies in ordinary loops.

#include <cstddef>

#ifdef QPI_HOST_TEST
#include <cmath>
#define QPI_DEVICE static inline
#else
#define QPI_DEVICE __device__ __forceinline__
#endif

typedef long long qpi_int64;

// ----------------------------------------------------------------------------------------
// Phase reconstruction
// ----------------------------------------------------------------------------------------

// dst (complex) = src (real) * scale + offset
QPI_DEVICE void qpiLoad(size_t i, float* dst, const float* src, float scale, float offset) {
   dst[2 * i] = src[i] * scale + offset;
   dst[2 * i + 1] = 0.0f;
}

// dst (complex) = value
QPI_DEVICE void qpiFill(size_t i, float* dst, float value) {
   dst[2 * i] = value;
   dst[2 * i + 1] = 0.0f;
}

// data *= filter
QPI_DEVICE void qpiMultiply(size_t i, float* data, const float* filter) {
   const float dr = data[2 * i];
   const float di = data[2 * i + 1];
   const float fr = filter[2 * i];
   const float fi = filter[2 * i + 1];
   data[2 * i] = fr * dr - fi * di;
   data[2 * i + 1] = fr * di + fi * dr;
}

// sum += filter * data
QPI_DEVICE void qpiMultiplyAdd(size_t i, float* sum, const float* data,
                               const float* filter) {
   const float dr = data[2 * i];
   const float di = data[2 * i + 1];
   const float fr = filter[2 * i];
   const float fi = filter[2 * i + 1];
   sum[2 * i] += fr * dr - fi * di;
   sum[2 * i + 1] += fr * di + fi * dr;
}

// dst (real) = real part of src * scale
QPI_DEVICE void qpiReal(size_t i, float* dst, const float* src, float scale) {
   dst[i] = src[2 * i] * scale;
}

// ----------------------------------------------------------------------------------------
// Kernels.  "count" is the number of elements, which may be less than the number of threads.
// ----------------------------------------------------------------------------------------

#ifndef QPI_HOST_TEST

#define QPI_THREAD ((size_t) blockIdx.x * (size_t) blockDim.x + (size_t) threadIdx.x)

extern "C" {


__global__ void qpi_load(float* dst, const float* src, qpi_int64 count, float scale,
                         float offset) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiLoad(i, dst, src, scale, offset);
   }
}

__global__ void qpi_fill(float* dst, qpi_int64 count, float value) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiFill(i, dst, value);
   }
}

__global__ void qpi_multiply(float* data, const float* filter, qpi_int64 count) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiMultiply(i, data, filter);
   }
}

__global__ void qpi_multiply_add(float* sum, const float* data, const float* filter,
                                 qpi_int64 count) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiMultiplyAdd(i, sum, data, filter);
   }
}

__global__ void qpi_real(float* dst, const float* src, qpi_int64 count, float scale) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiReal(i, dst, src, scale);
   }
}

}  // extern "C"

#endif
