package pl.fablablodz.thebrain;

import java.util.List;
import java.util.UUID;

/** One queued piece of work: a script plus the cells it will take discs from or put discs on. */
public class Job {

    public enum State { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    /** What the REST API shows. ahead = queued/running jobs in front of this one. */
    public record View(String id, String type, String description, State state,
                       String phase, String message, int ahead) {
    }

    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private final String type;
    private final String description;
    private final List<Claim> claims;
    private final Script script;

    private volatile State state = State.QUEUED;
    private volatile String phase = "queued";
    private volatile String message = "";
    private volatile boolean cancelRequested;

    // Where is the disc? Maintained by the Robot (worker thread).
    private volatile boolean holding;      // grip was switched on: a disc may hang on the head
    private volatile boolean released;     // the disc was let go at its destination

    public Job(String type, String description, List<Claim> claims, Script script) {
        this.type = type;
        this.description = description;
        this.claims = List.copyOf(claims);
        this.script = script;
    }

    public String getId() { return id; }
    public String getType() { return type; }
    public String getDescription() { return description; }
    public List<Claim> getClaims() { return claims; }
    public Script getScript() { return script; }
    public State getState() { return state; }
    public void setState(State state) { this.state = state; }
    public String getPhase() { return phase; }
    public void setPhase(String phase) { this.phase = phase; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public boolean isCancelRequested() { return cancelRequested; }
    public void requestCancel() { this.cancelRequested = true; }
    public boolean isHolding() { return holding; }
    public void setHolding(boolean holding) { this.holding = holding; }
    public boolean isReleased() { return released; }
    public void setReleased(boolean released) { this.released = released; }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED || state == State.CANCELLED;
    }

    public View view(int ahead) {
        return new View(id, type, description, state, phase, message, ahead);
    }
}
