package pl.fablablodz.thebrain;

/** Thrown by the robot's actions when the running job was cancelled. */
public class CancelledException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CancelledException() {
        super("Cancelled");
    }
}
