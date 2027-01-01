// Tests the arithmetic of ../../main/cuda/qpi_kernels.cu without a GPU: the element-wise
// bodies of the kernels are compiled for the host and run in ordinary loops.
//
// Build and run (any C++11 compiler), from this directory:
//    g++ -O2 -o kernels_host_test kernels_host_test.cpp && ./kernels_host_test
//    cl /O2 /EHsc kernels_host_test.cpp && kernels_host_test.exe
//
// This does not test the launching of kernels, nor the Java code: for those, run the
// JUnit test CudaPhaseTest on a computer with an NVIDIA GPU.  The Fourier transform has
// its own test in libraries/Cuda/src/test/cuda.

#define QPI_HOST_TEST
#include "../../main/cuda/qpi_kernels.cu"

#include <cstdio>

int main() {
   float image[3] = {2.0f, 4.0f, 6.0f};
   float a[6];
   float sum[6];
   float filter[6] = {1.0f, 2.0f, 0.0f, 1.0f, -1.0f, 0.5f};
   float out[3];
   for (size_t i = 0; i < 3; i++) {
      qpiLoad(i, a, image, 0.25f, -1.0f);      // -0.5, 0, 0.5
      qpiFill(i, sum, 1.0f);
   }
   for (size_t i = 0; i < 3; i++) {
      qpiMultiplyAdd(i, sum, a, filter);       // 1 + filter * a
   }
   for (size_t i = 0; i < 3; i++) {
      qpiMultiply(i, a, filter);
      qpiReal(i, out, sum, 2.0f);
   }
   const float expectedA[6] = {-0.5f, -1.0f, 0.0f, 0.0f, -0.5f, 0.25f};
   const float expectedSum[6] = {0.5f, -1.0f, 1.0f, 0.0f, 0.5f, 0.25f};
   const float expectedOut[3] = {1.0f, 2.0f, 1.0f};
   bool ok = true;
   for (int i = 0; i < 6; i++) {
      ok = ok && a[i] == expectedA[i] && sum[i] == expectedSum[i];
   }
   for (int i = 0; i < 3; i++) {
      ok = ok && out[i] == expectedOut[i];
   }
   printf("element-wise kernels  %s\n", ok ? "ok" : "FAILED");
   printf(ok ? "ALL OK\n" : "FAILURES\n");
   return ok ? 0 : 1;
}
