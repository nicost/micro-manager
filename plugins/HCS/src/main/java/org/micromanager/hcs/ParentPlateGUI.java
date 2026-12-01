package org.micromanager.hcs;

import java.awt.geom.Point2D;
import org.micromanager.PositionList;

/**
 * Interface for the High Content screening GUI.
 */
public interface ParentPlateGUI {
   void updatePointerXYPosition(double x, double y, String wellLabel, String siteLabel);

   void updateStagePositions(double x, double y, double z, String wellLabel,
                                    String siteLabel);

   String getXYStageName();

   String getZStageName();

   boolean useThreePtAF();

   PositionList getThreePointList();

   Double getThreePointZPos(double x, double y);

   void displayError(String errTxt);

   void selectMoveTool();

   Point2D.Double getOffset();

   Point2D.Double applyOffset(Point2D.Double pt);

   /**
    * Converts plate coordinates to XY stage coordinates using the calibration.
    *
    * @param plate position in plate coordinates (not modified)
    * @return new point in stage coordinates
    */
   default Point2D.Double plateToStage(Point2D.Double plate) {
      Point2D.Double offset = getOffset();
      return new Point2D.Double(plate.x + offset.x, plate.y + offset.y);
   }

   /**
    * Converts XY stage coordinates to plate coordinates using the calibration.
    *
    * @param stage position in stage coordinates (not modified)
    * @return new point in plate coordinates
    */
   default Point2D.Double stageToPlate(Point2D.Double stage) {
      Point2D.Double offset = getOffset();
      return new Point2D.Double(stage.x - offset.x, stage.y - offset.y);
   }

   boolean isCalibratedXY();
}
