package pl.fablablodz.thebrain;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import jakarta.annotation.PreDestroy;

/**
 * The queue. ONE worker thread owns the serial port and runs one job at a time; web requests
 * only add jobs, read status or ask for a cancel. A job claims its cells when it is accepted
 * (see GridState.claim), so two jobs can never fight over a cell.
 */
@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final int HISTORY = 50;

    /** Result of a raw G-code line. ok=false carries the firmware's error text. */
    public record GcodeResult(boolean ok, List<String> lines) {
    }

    private final BrainProperties props;
    private final Machine machine;
    private final GridState grid;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "brain-worker");
        t.setDaemon(true);
        return t;
    });

    /** Oldest first: waiting, running and recently finished jobs. */
    private final Deque<Job> jobs = new ConcurrentLinkedDeque<>();

    public JobService(BrainProperties props, Machine machine, GridState grid) {
        this.props = props;
        this.machine = machine;
        this.grid = grid;
    }

    // ==== the scripts that can be queued ====
    // Each one: validate, declare the claims, pass the script (see Scripts).

    /** A disc of this color from its pickup to a cell. */
    public synchronized Job.View submitPlace(String colorRaw, int col, int row) {
        String color = knownColor(colorRaw);
        checkCell(col, row);
        return enqueue("place", color + " -> (" + col + "," + row + ")",
                List.of(Claim.put(col, row, color)),
                robot -> Scripts.place(robot, color, col, row));
    }

    /** The disc on one cell to another cell. */
    public synchronized Job.View submitChangePosition(int fromCol, int fromRow, int toCol, int toRow) {
        checkCell(fromCol, fromRow);
        checkCell(toCol, toRow);
        if (fromCol == toCol && fromRow == toRow) {
            throw bad("The start and the end cell are the same");
        }
        return enqueue("change-position",
                "(" + fromCol + "," + fromRow + ") -> (" + toCol + "," + toRow + ")",
                List.of(Claim.take(fromCol, fromRow, null), Claim.put(toCol, toRow, null)),
                robot -> Scripts.changePosition(robot, fromCol, fromRow, toCol, toRow));
    }

    /**
     * The disc on a cell back to the pickup of a color. If a color is given it must be the
     * color of the disc on the cell (so a disc never lands on the wrong stack); without one,
     * the remembered color of the disc is used.
     */
    public synchronized Job.View submitReturnToColor(int col, int row, String colorRaw) {
        checkCell(col, row);
        final String color = (colorRaw == null || colorRaw.isBlank())
                ? rememberedColor(col, row)
                : knownColor(colorRaw);
        return enqueue("return-to-color", "(" + col + "," + row + ") -> " + color + " pickup",
                List.of(Claim.take(col, row, color)),
                robot -> Scripts.returnToColor(robot, col, row, color));
    }
    
    /**
     * Move the disc on from one color of pickup to other color.
     */
    public synchronized Job.View submitColorToColor(String fromColorRaw, String toColorRaw) {
        return enqueue("color-to-color", fromColorRaw + " -> " + toColorRaw,
                List.of(Claim.take(0, 0, fromColorRaw)),
                robot -> Scripts.colorToColor(robot, fromColorRaw, toColorRaw));
    }

    private Job.View enqueue(String type, String description, List<Claim> claims, Script script) {
        long waiting = jobs.stream().filter(j -> j.getState() == Job.State.QUEUED).count();
        if (waiting >= props.maxQueued()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "The queue is full, please try again later");
        }
        //Sgrid.claim(claims);                     // 400 out of range / 409 cell not usable

        Job job = new Job(type, description, claims, script);
        jobs.addLast(job);
        while (jobs.size() > HISTORY) {         // forget the oldest finished jobs
            Job oldest = jobs.peekFirst();
            if (oldest != null && oldest.isFinished()) {
                jobs.pollFirst();
            } else {
                break;
            }
        }
        worker.submit(() -> run(job));
        return viewOf(job);
    }

    // ==== queue ====

    public List<Job.View> views() {
        List<Job.View> out = new ArrayList<>();
        int active = 0;
        for (Job j : jobs) {
            boolean isActive = !j.isFinished();
            out.add(j.view(isActive ? active : 0));
            if (isActive) {
                active++;
            }
        }
        return out;
    }

    public Optional<Job.View> view(String id) {
        return views().stream().filter(v -> v.id().equals(id)).findFirst();
    }

    public int activeCount() {
        return (int) jobs.stream().filter(j -> !j.isFinished()).count();
    }

    public boolean isConnected() {
        return machine.isConnected();
    }

    public void cancel(String id) {
        Job job = jobs.stream().filter(j -> j.getId().equals(id)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such job"));
        boolean abort = false;
        synchronized (job) {
            switch (job.getState()) {
                case QUEUED -> {
                    grid.release(job.getClaims());
                    job.setPhase("cancelled");
                    job.setMessage("Cancelled before it started");
                    job.setState(Job.State.CANCELLED);
                }
                case RUNNING -> {
                    job.requestCancel();
                    abort = true;
                }
                default -> throw conflict("That job has already finished");
            }
        }
        if (abort) {
            machine.abort();        // stop the move in progress; the worker cleans up
        }
    }

    // ==== operator: board memory (no motion) ====

    /** Declare what is really in a cell. Empty color = empty. */
    public void declareCell(int col, int row, String color) {
        String known = (color == null || color.isBlank()) ? null : knownColor(color);
        grid.declare(col, row, known);
    }

    public void clearGrid() {
        grid.clearAll();
    }

    // ==== operator: single actions, one at a time with the jobs ====
    // They bypass the board memory: a disc picked up or dropped this way is not tracked.

    /** Head up and grip off, e.g. after an interrupted job. */
    public void releaseHead() {
        manual(robot -> {
            robot.headUp();
            robot.gripOff();
        });
    }

    public void headDown() {
        manual(Robot::headDown);
    }

    public void headUp() {
        manual(Robot::headUp);
    }

    public void gripOn() {
        manual(Robot::gripOn);
    }

    public void gripOff() {
        manual(Robot::gripOff);
    }

    public void moveToCell(int col, int row) {
        checkCell(col, row);
        manual(robot -> robot.moveToCell(col, row));
    }

    public void moveToPickup(String colorRaw) {
        String color = knownColor(colorRaw);
        manual(robot -> robot.moveToPickup(color));
    }

    /** Runs a script with no job: only while nothing is queued or running. */
    private void manual(Script action) {
        if (grid.hasPending()) {
            throw conflict("A job is queued or running; try again when TheBrain is idle");
        }
        Future<?> f = worker.submit(() -> {
            try {
                machine.connect();
                action.run(new Robot(machine, props, null));
                return null;
            } catch (IOException | RuntimeException e) {
                if (!firmwareRefused(e)) {
                    machine.close();                    // connection problem: reconnect next time
                } else if (String.valueOf(e.getMessage()).contains("not homed")) {
                    machine.markUnhomed();
                }
                throw e;
            }
        });
        await(f, "Head action");
    }

    /** Sends one raw line to the Mega, only while nothing is queued or running. */
    public GcodeResult sendRaw(String rawLine) {
        String line = rawLine == null ? "" : rawLine.trim();
        if (line.isEmpty()) {
            throw bad("line is required");
        }
        if (grid.hasPending()) {
            throw conflict("A job is queued or running; try again when TheBrain is idle");
        }
        Future<GcodeResult> f = worker.submit(() -> {
            try {
                machine.connect();
                return new GcodeResult(true, machine.send(line));
            } catch (SerialLink.PlotterException e) {
                if (!firmwareRefused(e)) {
                    machine.close();                    // no reply at all: do not trust the connection
                }
                return new GcodeResult(false, List.of(e.getMessage()));
            } catch (IOException | RuntimeException e) {
                machine.close();
                throw e;
            } finally {
                machine.markUnhomed();                  // we cannot know what the line did
            }
        });
        return await(f, "Raw line '" + line + "'");
    }

    /** Sends '!' right now (not queued), e.g. to stop a long move. */
    public void abortNow() {
        machine.abort();
    }

    // ==== runs on the worker thread only ====

    private void run(Job job) {
        synchronized (job) {
            if (job.getState() != Job.State.QUEUED) {
                return;                         // cancelled while waiting
            }
            job.setState(Job.State.RUNNING);
        }
        Robot robot = new Robot(machine, props, job);
        try {
            if (grid.hasUnknown()) {
                grid.release(job.getClaims());
                job.setPhase("cancelled");
                finish(job, Job.State.CANCELLED,
                        "Not started: an earlier job left the board in an unknown state (GET /api/grid)");
                return;
            }
            machine.connect();
            robot.prepare();
            job.getScript().run(robot);
            String note = settleBoard(job);
            job.setPhase("done");
            finish(job, Job.State.DONE, "Done" + note);
        } catch (CancelledException e) {
            interrupted(job, Job.State.CANCELLED, "Cancelled");
        } catch (IOException e) {
            if (job.isCancelRequested()) {                  // the firmware answered our '!'
                interrupted(job, Job.State.CANCELLED, "Cancelled");
            } else {
                log.warn("Job {} ({}) failed: {}", job.getId(), job.getType(), e.getMessage());
                interrupted(job, Job.State.FAILED, e.getMessage());
                machine.close();                            // reconnect and re-home next time
            }
        } catch (RuntimeException e) {
            log.error("Job {} ({}) crashed", job.getId(), job.getType(), e);
            interrupted(job, Job.State.FAILED, "Internal error: " + e);
            machine.close();
        }
    }

    /**
     * Decide where the disc is and update the board memory. The robot tracked it:
     * released = let go at its destination, holding = still on the head (or lost on the way).
     */
    private String settleBoard(Job job) {
        List<Claim> claims = job.getClaims();
        if (job.isReleased()) {
            grid.commit(claims);
            return "";
        }
        if (job.isHolding()) {
            grid.markUnknown(claims);
            return ". The disc may still be on the head or lying somewhere on the board. Check the board, "
                    + "POST /api/head/release, then declare the cells " + cells(claims)
                    + " with PUT /api/grid/cells/{col}/{row}";
        }
        grid.release(claims);               // no disc was picked up: nothing changed
        return "";
    }

    private void interrupted(Job job, Job.State state, String message) {
        String text = message;
        if (job.isReleased()) {
            text += " (the disc had already been placed)";
        }
        text += settleBoard(job);
        job.setPhase(state == Job.State.CANCELLED ? "cancelled" : "failed");
        finish(job, state, text);
    }

    private void finish(Job job, Job.State state, String message) {
        job.setMessage(message);
        job.setState(state);
    }

    // ==== helpers ====

    private Job.View viewOf(Job job) {
        return view(job.getId()).orElseGet(() -> job.view(0));
    }

    private <T> T await(Future<T> f, String what) {
        try {
            return f.get(props.serial().homeTimeoutSec() + props.serial().lineTimeoutSec() + 10L,
                    TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "The Mega did not answer in time");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String message = String.valueOf(cause.getMessage());
            log.warn("{} failed", what, cause);
            if (firmwareRefused(cause)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Interrupted");
        }
    }

    /** The firmware understood us but said "error: ...": the connection itself is fine. */
    private static boolean firmwareRefused(Throwable t) {
        return t instanceof SerialLink.PlotterException && String.valueOf(t.getMessage()).startsWith("error");
    }

    private String knownColor(String raw) {
        if (raw == null || raw.isBlank()) {
            throw bad("color is required");
        }
        String color = raw.trim().toLowerCase(Locale.ROOT);
        if (props.pickupForColor(color).isEmpty()) {
            throw bad("Unknown color '" + color + "'. Available: " + props.colors());
        }
        return color;
    }

    private String rememberedColor(int col, int row) {
        return grid.colorAt(col, row)
                .orElseThrow(() -> conflict("Cell (" + col + "," + row + ") has no disc"));
    }

    private void checkCell(int col, int row) {
        BrainProperties.Grid g = props.grid();
        if (col < 0 || col >= g.columns() || row < 0 || row >= g.rows()) {
            throw bad("Cell (" + col + "," + row + ") is outside the grid (col 0.." + (g.columns() - 1)
                    + ", row 0.." + (g.rows() - 1) + ")");
        }
    }

    private static String cells(List<Claim> claims) {
        List<String> names = new ArrayList<>();
        for (Claim c : claims) {
            names.add("(" + c.col() + "," + c.row() + ")");
        }
        return String.join(", ", names);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
        machine.abort();
    }
}
