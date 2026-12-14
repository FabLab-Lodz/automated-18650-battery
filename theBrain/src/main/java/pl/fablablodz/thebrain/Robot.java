package pl.fablablodz.thebrain;

import java.io.IOException;
import java.util.Locale;

/**
 * The robot's actions, one method each. Scripts are combinations of these calls.
 *
 * A Robot is created for one job (or one operator action, job == null) and used by the
 * worker thread only. While a job runs, the robot also keeps track of where the disc is
 * (job.holding / job.released) so TheBrain's board memory stays right whatever the script does.
 */
public class Robot {

    private final Machine machine;
    private final BrainProperties props;
    private final Job job;              // null for single operator actions
    private boolean carrying;           // grip on: moves use the gentler carry speed

    public Robot(Machine machine, BrainProperties props, Job job) {
        this.machine = machine;
        this.props = props;
        this.job = job;
    }

    // ---- the actions ----

    /** Home if needed, then head up and grip off: the known starting state of every job. */
    public void prepare() throws IOException {
        checkCancelled();
        phase("homing");
        machine.ensureHomed();
        phase("preparing");
        send("M5");
        send("M11");
    }

    /** Move the head over the centre of a cell. The head is not raised or lowered. */
    public void moveToCell(int col, int row) throws IOException {
        BrainProperties.Grid g = props.grid();
        phase("moving to cell (" + col + "," + row + ")");
        moveTo(g.cellX(col), g.cellY(row));
    }

    /** Move the head over the pickup that holds this color. The head is not raised or lowered. */
    public void moveToPickup(String color) throws IOException {
        BrainProperties.Pickup pickup = props.pickupForColor(color)
                .orElseThrow(() -> new IOException("There is no pickup for color " + color));
        phase("moving to pickup " + pickup.name() + " (" + pickup.color() + ")");
        moveTo(pickup.x(), pickup.y());
    }

    public void headDown() throws IOException {
        phase("head down");
        send("M10");
        send("M10");
    }

    /** Always allowed, even after a cancel: retracting the head is never harmful. */
    public void headUp() throws IOException {
        phase("head up");
        machine.send("M11");
    }

    public void gripOn() throws IOException {
        phase("grip on");
        checkCancelled();
        if (job != null) {
            job.setHolding(true);       // from the moment the valve opens a disc may hang on the head
        }
        carrying = true;
        machine.send("M3");
        machine.send("M3");
    }

    public void gripOff() throws IOException {
        phase("grip off");
        checkCancelled();
        machine.send("M5");
        carrying = false;
        if (job != null && job.isHolding()) {
            job.setHolding(false);
            job.setReleased(true);      // the disc has been let go
        }
    }

    // ---- combinations used by the scripts ----

    /** Move to a cell, head down, grip on, head up: the disc is now on the head. */
    public void pickUpFromCell(int col, int row) throws IOException {
        moveToCell(col, row);
        headDown();
        gripOn();
        headUp();
    }
    
    /** . */
    public void pushCell(int col, int row) throws IOException {
        moveToCell(col, row);
        gripOn();
        headDown();
        headUp();
    }

    public void pickUpFromPickup(String color) throws IOException {
        moveToPickup(color);
        headDown();
        gripOn();
        headUp();
    }

    /** Move to a cell, head down, grip off, head up: the disc stays on the cell. */
    public void putOnCell(int col, int row) throws IOException {
        moveToCell(col, row);
        headDown();
        gripOff();
        headUp();
    }

    public void putOnPickup(String color) throws IOException {
        moveToPickup(color);
        headDown();
        gripOff();
        headUp();
    }

    // ---- helpers ----

    private void moveTo(double x, double y) throws IOException {
        checkCancelled();
        machine.ensureHomed();
        if (carrying) {
            send(String.format(Locale.ROOT, "G1 X%.2f Y%.2f F%.0f", x, y, props.carryFeedMmMin()));
        } else {
            send(String.format(Locale.ROOT, "G0 X%.2f Y%.2f", x, y));
        }
    }

    /** Sends one line, unless the job was cancelled in the meantime. */
    private void send(String line) throws IOException {
        checkCancelled();
        machine.send(line);
    }

    private void checkCancelled() {
        if (job != null && job.isCancelRequested()) {
            throw new CancelledException();
        }
    }

    private void phase(String text) {
        if (job != null) {
            job.setPhase(text);
        }
    }
}
