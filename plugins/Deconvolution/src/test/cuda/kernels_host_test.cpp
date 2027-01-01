// Tests the arithmetic of ../../main/cuda/decon_kernels.cu without a GPU: the element-wise
// bodies of the kernels are compiled for the host and run in ordinary loops.
//
// Build and run (any C++11 compiler), from this directory:
//    g++ -O2 -o kernels_host_test kernels_host_test.cpp && ./kernels_host_test
//    cl /O2 /EHsc kernels_host_test.cpp && kernels_host_test.exe
//
// This does not test the launching of kernels, nor the Java code: for those, run the
// JUnit test CudaRichardsonLucyTest on a computer with an NVIDIA GPU.

#define DECON_HOST_TEST
#include "../../main/cuda/decon_kernels.cu"

#include <cstdio>

static bool ok = true;

static void check(const char* what, bool pass) {
   printf("%-45s %s\n", what, pass ? "ok" : "FAILED");
   ok = ok && pass;
}

static bool close(double a, double b, double tolerance) {
   return fabs(a - b) <= tolerance;
}

int main() {
   // The photon split, against values of PhotonSplit.java for key(5, 2): photons 1, 7,
   // 32, 33 and 64, each for the voxels 0, 1, 12345 and 2^32 + 7.
   const unsigned int key = (unsigned int) -629729967;
   const float photons[5] = {1.0f, 7.0f, 32.0f, 33.0f, 64.0f};
   const unsigned long long voxels[4] = {0ull, 1ull, 12345ull, (1ull << 32) + 7ull};
   const float expected[20] = {0, 0, 0, 0, 3, 1, 3, 4, 19, 14, 15, 21, 20, 15, 16, 22, 34,
                               27, 29, 36};
   bool split = true;
   for (int p = 0; p < 5; p++) {
      for (int v = 0; v < 4; v++) {
         split = split
               && deconSplit(photons[p], key, (size_t) voxels[v]) == expected[4 * p + v];
      }
   }
   // (on a 32-bit host the last voxel can not be expressed)
   check("split of up to 64 photons as in Java", sizeof(size_t) < 8 || split);
   check("nothing to split", deconSplit(0.0f, key, 0) == 0.0f
         && deconSplit(-2.0f, key, 0) == 0.0f && deconSplit(nanf(""), key, 0) == 0.0f);
   // larger numbers: mean and variance of the binomial distribution
   for (float n = 65.0f; n < 100000.0f; n *= 7.0f) {
      const int samples = 200000;
      double sum = 0.0;
      double squares = 0.0;
      bool whole = true;
      for (int i = 0; i < samples; i++) {
         const float half = deconSplit(n, key, (size_t) i);
         whole = whole && half >= 0.0f && half <= n && half == rintf(half);
         sum += half;
         squares += (double) half * half;
      }
      const double mean = sum / samples;
      const double variance = squares / samples - mean * mean;
      check("split of many photons", whole
            && close(mean, n / 2.0, 5.0 * sqrt(n / 4.0 / samples))
            && close(variance, n / 4.0, 0.02 * n / 4.0));
   }

   // acceleration
   float guess[3] = {4.0f, 1.0f, 2.0f};
   float previous[3] = {3.0f, 3.0f, 2.0f};
   float start[3];
   for (size_t i = 0; i < 3; i++) {
      deconAccelerate(i, start, guess, previous, 0.5f);
   }
   check("accelerate", start[0] == 4.5f && start[1] == 0.0f && start[2] == 2.0f);

   // complex arithmetic
   float a[6];
   for (size_t i = 0; i < 3; i++) {
      deconLoad(i, a, start);
   }
   check("load", a[0] == 4.5f && a[1] == 0.0f && a[4] == 2.0f && a[5] == 0.0f);
   float data[4] = {1.0f, 2.0f, 3.0f, -4.0f};
   const float otf[4] = {0.5f, 1.0f, 2.0f, 0.0f};
   deconMultiply(0, data, otf, 0, 2.0f);   // (1 + 2i)(0.5 + i) * 2 = -3 + 4i
   deconMultiply(1, data, otf, 0, 2.0f);   // (3 - 4i) * 2 * 2 = 12 - 16i
   check("multiply", data[0] == -3.0f && data[1] == 4.0f && data[2] == 12.0f
         && data[3] == -16.0f);
   float conj[2] = {1.0f, 2.0f};
   deconMultiply(0, conj, otf, 1, 2.0f);   // (1 + 2i)(0.5 - i) * 2 = 5 + 0i
   check("multiply by conjugate", conj[0] == 5.0f && conj[1] == 0.0f);
   float squared[2] = {1.0f, 2.0f};
   deconMultiply(0, squared, otf, 2, 2.0f);   // (1 + 2i) * 1.25 * 2
   check("multiply by squared magnitude", squared[0] == 2.5f && squared[1] == 5.0f);
   deconScale(0, squared, 2.0f);
   check("scale", squared[0] == 5.0f && squared[1] == 10.0f);

   // ratios: prediction 4 and -1 (counts as 0), recorded 6 and 0, first halves 2 and 0
   float ratio[4] = {4.0f, 9.0f, -1.0f, 9.0f};
   const float halves[4] = {2.0f, 0.0f, 0.0f, 0.0f};
   const float recorded[2] = {6.0f, 0.0f};
   deconRatios(0, ratio, halves, recorded, 1);
   deconRatios(1, ratio, halves, recorded, 1);
   check("ratios of the two halves", close(ratio[0], 1.0, 1e-6) && close(ratio[1], 2.0, 1e-6)
         && ratio[2] == 0.0f && ratio[3] == 0.0f);
   float plain[2] = {4.0f, 9.0f};
   deconRatios(0, plain, halves, recorded, 0);
   check("ratio", close(plain[0], 1.5, 1e-6) && plain[1] == 0.0f);

   // consensus and update
   float ratios[6] = {1.5f, 2.0f, 0.5f, 2.0f, 0.5f, 0.25f};
   float consensus[6];
   for (size_t i = 0; i < 3; i++) {
      deconConsensus(i, consensus, ratios);
   }
   check("consensus", consensus[0] == 0.5f && consensus[2] == -0.5f && consensus[4] == 0.375f
         && consensus[1] == 0.0f);
   float image[3] = {2.0f, 2.0f, 2.0f};
   float change[3];
   for (size_t i = 0; i < 3; i++) {
      deconUpdate(i, image, change, ratios, consensus, 1);
   }
   check("update where the halves agree", image[0] == 3.5f && image[1] == 2.0f
         && image[2] == 0.75f && change[0] == 1.5f && change[1] == 0.0f
         && change[2] == -1.25f);
   float image2[2] = {2.0f, 2.0f};
   const float negative[4] = {1.5f, 0.0f, -0.5f, 0.0f};
   deconUpdate(0, image2, change, negative, consensus, 0);
   deconUpdate(1, image2, change, negative, consensus, 0);
   check("update", image2[0] == 3.0f && image2[1] == 0.0f && change[1] == -2.0f);

   // sums
   const float prediction[4] = {4.0f, 0.0f, 2.0f, 0.0f};
   const float firstHalf[4] = {1.0f, 0.0f, 2.0f, 0.0f};
   const float both[2] = {3.0f, 2.0f};
   double sums[5] = {0.0, 0.0, 0.0, 0.0, 0.0};
   deconDivergenceTerms(0, prediction, firstHalf, both, sums);
   deconDivergenceTerms(1, prediction, firstHalf, both, sums);
   const double e = 1e-4;
   check("divergence sums", close(sums[0], 6.0 + 2 * e, 1e-6)
         && close(sums[1], 3.0 + 2 * e, 1e-6) && close(sums[2], 2.0 + 2 * e, 1e-6)
         && close(sums[3], (4.0 + e) * log((4.0 + e) / (1.0 + e)), 1e-5)
         && close(sums[4], (4.0 + e) * log((4.0 + e) / (2.0 + e))
                           + (2.0 + e) * log((2.0 + e) / e), 1e-4));
   double products[2] = {0.0, 0.0};
   const float change1[2] = {1.0f, -2.0f};
   const float change2[2] = {3.0f, 0.5f};
   deconChangeTerms(0, change1, change2, products);
   deconChangeTerms(1, change1, change2, products);
   check("change sums", products[0] == 2.0 && products[1] == 9.25);
   float stored[2];
   deconStoreSum(stored, 123456789.123);
   check("sum as two floats",
         close((double) stored[0] + (double) stored[1], 123456789.123, 1e-4));

   printf(ok ? "ALL OK\n" : "FAILURES\n");
   return ok ? 0 : 1;
}
