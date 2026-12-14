package pl.fablablodz.thebrain;

import java.io.IOException;

/**
 * The scripts TheBrain can run. Each one is just a combination of the robot's actions.
 *
 * To add a new script:
 *   1. write a method here that calls the robot's actions in the order you want,
 *   2. add a submitXxx method in JobService that declares which cells the script takes
 *      discs from / puts discs on (the claims) and passes this method as the script,
 *   3. add an endpoint in BrainController and a button on /scripts.
 */
public final class Scripts {

    private Scripts() {
    }

    /** Take a disc of this color from its pickup and put it on a cell. */
    public static void place(Robot robot, String color, int col, int row) throws IOException {
        robot.pickUpFromPickup(color);
        robot.putOnCell(col, row);
    }

    /** Move the disc on one cell to another cell. */
    public static void changePosition(Robot robot, int fromCol, int fromRow, int toCol, int toRow)
            throws IOException {
        robot.pickUpFromCell(fromCol, fromRow);
        robot.putOnCell(toCol, toRow);
        robot.pushCell(toCol, toRow);
    }

    /** Take the disc off a cell and put it back on the pickup of the given color. */
    public static void returnToColor(Robot robot, int col, int row, String color) throws IOException {
        robot.pickUpFromCell(col, row);
        robot.putOnPickup(color);
    }
    
    /** Take the disc off a cell and put it back on the pickup of the given color. */
    public static void colorToColor(Robot robot, String fromColor, String toColor) throws IOException {
        robot.pickUpFromPickup(fromColor);
        robot.putOnPickup(toColor);
    }
    
    
}
