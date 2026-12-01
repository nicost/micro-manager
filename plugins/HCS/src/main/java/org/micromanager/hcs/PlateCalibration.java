///////////////////////////////////////////////////////////////////////////////
//FILE:           PlateCalibration.java
//PROJECT:        Micro-Manager
//SUBSYSTEM:      high content screening
//-----------------------------------------------------------------------------
//
//COPYRIGHT:      Regents of the University of California, 2026
//
//LICENSE:        This file is distributed under the BSD license.
//                License text is included with the source distribution.
//
//                This file is distributed in the hope that it will be useful,
//                but WITHOUT ANY WARRANTY; without even the implied warranty
//                of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
//                IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//                CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//                INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.hcs;

import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Point2D;
import java.util.Arrays;
import java.util.List;

/**
 * Immutable mapping from plate coordinates (microns, as defined by SBSPlate) to
 * XY stage coordinates (microns).  Either a pure translation (single-well calibration)
 * or a full affine transform (3-well calibration, corrects rotation, scale and shear).
 */
public final class PlateCalibration {
   // Minimum sine of the angle between the two vectors spanned by the 3 wells.
   private static final double MIN_SIN_ANGLE = 0.1;

   private final AffineTransform plateToStage_;
   private final AffineTransform stageToPlate_;

   private PlateCalibration(AffineTransform plateToStage) {
      plateToStage_ = new AffineTransform(plateToStage);
      AffineTransform inverse;
      try {
         inverse = plateToStage_.createInverse();
      } catch (NoninvertibleTransformException e) {
         throw new IllegalArgumentException("Plate calibration transform is not invertible");
      }
      stageToPlate_ = inverse;
   }

   /**
    * Creates a translation-only calibration: stage = plate + offset.
    *
    * @param offset Stage position of the plate origin
    * @return translation-only calibration
    */
   public static PlateCalibration fromOffset(Point2D.Double offset) {
      return new PlateCalibration(
            AffineTransform.getTranslateInstance(offset.getX(), offset.getY()));
   }

   /**
    * Calculates the affine transform that maps 3 plate positions exactly onto
    * the 3 corresponding stage positions.
    *
    * @param plate 3 well centers in plate coordinates
    * @param stage 3 measured stage positions of those well centers
    * @return Affine calibration
    * @throws HCSException when the plate positions are (nearly) on a single line
    */
   public static PlateCalibration fromThreePoints(Point2D.Double[] plate,
                                                  Point2D.Double[] stage)
         throws HCSException {
      if (plate.length != 3 || stage.length != 3) {
         throw new HCSException("Exactly 3 points are needed for calibration");
      }
      final double d1x = plate[1].x - plate[0].x;
      final double d1y = plate[1].y - plate[0].y;
      final double d2x = plate[2].x - plate[0].x;
      final double d2y = plate[2].y - plate[0].y;
      final double det = d1x * d2y - d2x * d1y;
      final double norm = Math.hypot(d1x, d1y) * Math.hypot(d2x, d2y);
      if (norm == 0.0 || Math.abs(det) / norm < MIN_SIN_ANGLE) {
         throw new HCSException("The 3 calibration wells must be different and must not lie "
               + "on (or close to) a single line.\nUse wells in 3 different corners "
               + "of the plate.");
      }
      final double e1x = stage[1].x - stage[0].x;
      final double e1y = stage[1].y - stage[0].y;
      final double e2x = stage[2].x - stage[0].x;
      final double e2y = stage[2].y - stage[0].y;
      // A = E * D^-1, with D = [d1 d2] and E = [e1 e2] as column vectors
      final double m00 = (e1x * d2y - e2x * d1y) / det;
      final double m01 = (e2x * d1x - e1x * d2x) / det;
      final double m10 = (e1y * d2y - e2y * d1y) / det;
      final double m11 = (e2y * d1x - e1y * d2x) / det;
      final double m02 = stage[0].x - (m00 * plate[0].x + m01 * plate[0].y);
      final double m12 = stage[0].y - (m10 * plate[0].x + m11 * plate[0].y);
      if (!(Math.abs(m00 * m11 - m01 * m10) > 1e-9)) {
         throw new HCSException("Stage positions do not define a valid calibration. "
               + "Were all 3 positions set at different locations?");
      }
      return new PlateCalibration(new AffineTransform(m00, m10, m01, m11, m02, m12));
   }

   /**
    * Restores a calibration from the list written by {@link #toList()}.
    *
    * @param values 6 matrix values
    * @return calibration, or null when the values are missing or not finite
    */
   public static PlateCalibration fromList(List<Double> values) {
      if (values == null || values.size() != 6) {
         return null;
      }
      double[] m = new double[6];
      for (int i = 0; i < 6; i++) {
         Double v = values.get(i);
         if (v == null || !Double.isFinite(v)) {
            return null;
         }
         m[i] = v;
      }
      try {
         return new PlateCalibration(new AffineTransform(m));
      } catch (IllegalArgumentException e) {
         return null;
      }
   }

   /**
    * Matrix values in the order used by {@link AffineTransform#getMatrix(double[])}.
    *
    * @return m00, m10, m01, m11, m02, m12
    */
   public List<Double> toList() {
      double[] m = new double[6];
      plateToStage_.getMatrix(m);
      return Arrays.asList(m[0], m[1], m[2], m[3], m[4], m[5]);
   }

   public Point2D.Double toStage(Point2D.Double plate) {
      Point2D.Double result = new Point2D.Double();
      plateToStage_.transform(plate, result);
      return result;
   }

   public Point2D.Double toPlate(Point2D.Double stage) {
      Point2D.Double result = new Point2D.Double();
      stageToPlate_.transform(stage, result);
      return result;
   }

   /**
    * Stage position of the plate origin.  Equals the old-style offset for
    * translation-only calibrations.
    *
    * @return Stage position of plate coordinate (0, 0)
    */
   public Point2D.Double getTranslation() {
      return new Point2D.Double(plateToStage_.getTranslateX(), plateToStage_.getTranslateY());
   }

   public boolean isTranslationOnly() {
      return plateToStage_.getType() == AffineTransform.TYPE_TRANSLATION
            || plateToStage_.isIdentity();
   }

   public double getRotationDeg() {
      return Math.toDegrees(Math.atan2(plateToStage_.getShearY(), plateToStage_.getScaleX()));
   }

   public double getScaleX() {
      return Math.hypot(plateToStage_.getScaleX(), plateToStage_.getShearY());
   }

   public double getScaleY() {
      return Math.hypot(plateToStage_.getShearX(), plateToStage_.getScaleY());
   }
}
