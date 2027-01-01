package org.micromanager.deconvolution;

/**
 * A point spread function on the sampling grid of the data: the image of a point source,
 * as a function of the distance to that source in voxels.
 *
 * <p>Implementations must be safe for use by several threads at the same time.
 */
interface PsfModel {
   /**
    * Writes one plane of the point spread function, laid out as Fourier transforms want
    * it: the center of the function is at element (0, 0), and negative offsets wrap around
    * to the far end of the plane.  Element (y, x) holds the value at the offsets
    * {@link #signedOffset signedOffset(y, ny)} and signedOffset(x, nx).  The values need
    * not add up to 1.
    *
    * @param planeOffset distance of the plane to the plane of best focus, in planes
    * @param ny          number of rows of the plane
    * @param nx          number of columns of the plane
    * @param plane       receives the ny * nx values, row after row
    */
   void fillPlane(int planeOffset, int ny, int nx, float[] plane);

   /**
    * A short text for the log that tells what kind of point spread function this is.
    */
   String description();

   /**
    * The offset that index i stands for in an array of length n in which negative offsets
    * wrap around: 0, 1, 2, ... for the first half and ..., -2, -1 for the second half.
    */
   static int signedOffset(int i, int n) {
      return i < (n + 1) / 2 ? i : i - n;
   }
}
