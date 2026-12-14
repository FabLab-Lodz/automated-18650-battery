package pl.fablablodz.thebrain;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * TheBrain's memory of the board: which cell holds which disc.
 * Saved to a text file after every change, so it survives restarts.
 *
 * Cell states:
 *   EMPTY     nothing there
 *   RESERVED  a queued or running job will put a disc there
 *   OCCUPIED  a disc of the given color is there
 *   LEAVING   a disc is there, but a queued or running job will take it away
 *   UNKNOWN   a job was interrupted while the disc was on the head; the operator
 *             must look and declare what is really there
 *
 * RESERVED and LEAVING are saved to the file as UNKNOWN: if the application stops while
 * a job is in progress, nobody knows where the disc ended up.
 */
@Component
public class GridState {

    public enum CellState { EMPTY, RESERVED, OCCUPIED, LEAVING, UNKNOWN }

    public record CellView(int col, int row, CellState state, String color) {
    }

    /** cells lists only the cells that are not empty. */
    public record GridView(int columns, int rows, double cellXSizeMm, double cellYSizeMm, boolean needsAttention,
                           List<CellView> cells) {
    }

    private static final Logger log = LoggerFactory.getLogger(GridState.class);

    private final int columns;
    private final int rows;
    private final double cellXSizeMm;
    private final double cellYSizeMm;
    private final CellState[][] state;      // [col][row]
    private final String[][] color;         // [col][row]
    private final Path file;

    public GridState(BrainProperties props) {
        BrainProperties.Grid g = props.grid();
        this.columns = g.columns();
        this.rows = g.rows();
        this.cellXSizeMm = g.cellXSizeMm();
        this.cellYSizeMm = g.cellYSizeMm();
        this.state = new CellState[columns][rows];
        this.color = new String[columns][rows];
        for (CellState[] column : state) {
            Arrays.fill(column, CellState.EMPTY);
        }
        this.file = Path.of(props.stateFile()).toAbsolutePath();
        load();
    }

    // ---- queries ----

    public synchronized GridView view() {
        List<CellView> cells = new ArrayList<>();
        for (int col = 0; col < columns; col++) {
            for (int row = 0; row < rows; row++) {
                if (state[col][row] != CellState.EMPTY) {
                    cells.add(new CellView(col, row, state[col][row], color[col][row]));
                }
            }
        }
        return new GridView(columns, rows, cellXSizeMm, cellYSizeMm, hasUnknown(), cells);
    }

    public synchronized boolean hasUnknown() {
        return any(CellState.UNKNOWN);
    }

    /** Is any job queued or running? (It has claimed cells.) */
    public synchronized boolean hasPending() {
        return any(CellState.RESERVED) || any(CellState.LEAVING);
    }

    /** The color of the disc on a cell, if the memory says there is one. */
    public synchronized Optional<String> colorAt(int col, int row) {
        if (!inRange(col, row) || state[col][row] != CellState.OCCUPIED) {
            return Optional.empty();
        }
        return Optional.of(color[col][row]);
    }

    // ---- changes made by jobs ----

    /**
     * Claims cells for a job, all or nothing. A TAKE needs a disc there (OCCUPIED, and of the
     * expected color if one is given), a PUT needs a free cell (EMPTY). So a cell is never
     * promised to two jobs, and a disc is never put on top of another one.
     */
    public synchronized void claim(List<Claim> claims) {
        Set<String> seen = new HashSet<>();
        for (Claim c : claims) {
            checkRange(c.col(), c.row());
            if (!seen.add(c.col() + "," + c.row())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Cell " + name(c) + " is used twice");
            }
        }
        if (hasUnknown()) {
            throw conflict("The board needs attention: an earlier job was interrupted. "
                    + "Check the board (GET /api/grid), then fix it with PUT /api/grid/cells/{col}/{row}");
        }

        // pass 1: the cells a disc is taken from
        String takenColor = null;
        for (Claim c : claims) {
            if (c.role() != Claim.Role.TAKE) {
                continue;
            }
            CellState s = state[c.col()][c.row()];
            if (s != CellState.OCCUPIED) {
                throw conflict("Cell " + name(c) + " has no disc to take: " + describe(s));
            }
            String actual = color[c.col()][c.row()];
            if (c.color() != null && !c.color().equals(actual)) {
                throw conflict("Cell " + name(c) + " holds a " + actual + " disc, not a " + c.color() + " one");
            }
            takenColor = actual;
        }
        // pass 2: the cells a disc is put on
        for (Claim c : claims) {
            if (c.role() != Claim.Role.PUT) {
                continue;
            }
            CellState s = state[c.col()][c.row()];
            if (s != CellState.EMPTY) {
                throw conflict("Cell " + name(c) + " is not free: " + describe(s));
            }
            if (c.color() == null && takenColor == null) {
                throw new IllegalArgumentException("A PUT claim needs a color");
            }
        }

        // apply, remembering the old values so a failed save can be undone
        int n = claims.size();
        CellState[] oldState = new CellState[n];
        String[] oldColor = new String[n];
        for (int i = 0; i < n; i++) {
            Claim c = claims.get(i);
            oldState[i] = state[c.col()][c.row()];
            oldColor[i] = color[c.col()][c.row()];
            if (c.role() == Claim.Role.TAKE) {
                state[c.col()][c.row()] = CellState.LEAVING;
            } else {
                state[c.col()][c.row()] = CellState.RESERVED;
                color[c.col()][c.row()] = (c.color() != null) ? c.color() : takenColor;
            }
        }
        try {
            save();
        } catch (RuntimeException e) {
            for (int i = 0; i < n; i++) {
                Claim c = claims.get(i);
                state[c.col()][c.row()] = oldState[i];
                color[c.col()][c.row()] = oldColor[i];
            }
            throw e;
        }
    }

    /** The disc was let go: taken cells become empty, put cells become occupied. */
    public synchronized void commit(List<Claim> claims) {
        for (Claim c : claims) {
            if (c.role() == Claim.Role.TAKE && state[c.col()][c.row()] == CellState.LEAVING) {
                state[c.col()][c.row()] = CellState.EMPTY;
                color[c.col()][c.row()] = null;
            } else if (c.role() == Claim.Role.PUT && state[c.col()][c.row()] == CellState.RESERVED) {
                state[c.col()][c.row()] = CellState.OCCUPIED;
            }
        }
        save();
    }

    /** The job never picked up a disc: everything is as it was before the claim. */
    public synchronized void release(List<Claim> claims) {
        for (Claim c : claims) {
            if (c.role() == Claim.Role.TAKE && state[c.col()][c.row()] == CellState.LEAVING) {
                state[c.col()][c.row()] = CellState.OCCUPIED;
            } else if (c.role() == Claim.Role.PUT && state[c.col()][c.row()] == CellState.RESERVED) {
                state[c.col()][c.row()] = CellState.EMPTY;
                color[c.col()][c.row()] = null;
            }
        }
        save();
    }

    /** The job was interrupted while the disc was on the head: nobody knows what is where. */
    public synchronized void markUnknown(List<Claim> claims) {
        for (Claim c : claims) {
            CellState s = state[c.col()][c.row()];
            if (s == CellState.LEAVING || s == CellState.RESERVED) {
                state[c.col()][c.row()] = CellState.UNKNOWN;
            }
        }
        save();
    }

    // ---- changes made by the operator (no motion) ----

    /** Declares what is really in a cell. A null or blank color means empty. */
    public synchronized void declare(int col, int row, String discColor) {
        checkRange(col, row);
        refuseWhileBusy();
        if (discColor == null || discColor.isBlank()) {
            state[col][row] = CellState.EMPTY;
            color[col][row] = null;
        } else {
            state[col][row] = CellState.OCCUPIED;
            color[col][row] = discColor.trim().toLowerCase(Locale.ROOT);
        }
        save();
    }

    /** Declares the whole board empty. */
    public synchronized void clearAll() {
        refuseWhileBusy();
        for (int col = 0; col < columns; col++) {
            for (int row = 0; row < rows; row++) {
                state[col][row] = CellState.EMPTY;
                color[col][row] = null;
            }
        }
        save();
    }

    // ---- helpers ----

    private boolean any(CellState wanted) {
        for (CellState[] column : state) {
            for (CellState s : column) {
                if (s == wanted) {
                    return true;
                }
            }
        }
        return false;
    }

    private void refuseWhileBusy() {
        if (hasPending()) {
            throw conflict("A job is queued or running; try again when TheBrain is idle");
        }
    }

    private boolean inRange(int col, int row) {
        return col >= 0 && col < columns && row >= 0 && row < rows;
    }

    private void checkRange(int col, int row) {
        if (!inRange(col, row)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cell (" + col + "," + row
                    + ") is outside the grid (col 0.." + (columns - 1) + ", row 0.." + (rows - 1) + ")");
        }
    }

    private static String name(Claim c) {
        return "(" + c.col() + "," + c.row() + ")";
    }

    private static String describe(CellState s) {
        return switch (s) {
            case EMPTY -> "it is empty";
            case RESERVED -> "another job is about to put a disc there";
            case OCCUPIED -> "it already holds a disc";
            case LEAVING -> "another job is about to take its disc";
            case UNKNOWN -> "its content is unknown";
        };
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    // ---- persistence: one line per non-empty cell: col,row,STATE,color ----

    private void save() {
        List<String> out = new ArrayList<>();
        out.add("# col,row,state,color   (RESERVED and LEAVING are saved as UNKNOWN)");
        for (int col = 0; col < columns; col++) {
            for (int row = 0; row < rows; row++) {
                CellState s = state[col][row];
                if (s != CellState.EMPTY) {
                    CellState saved = (s == CellState.RESERVED || s == CellState.LEAVING) ? CellState.UNKNOWN : s;
                    out.add(col + "," + row + "," + saved + "," + color[col][row]);
                }
            }
        }
        try {
            Path dir = file.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, out);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot save the grid state to " + file, e);
        }
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            log.info("No saved grid state at {}: starting with an empty board", file);
            return;
        }
        try {
            int lineNo = 0;
            for (String raw : Files.readAllLines(file)) {
                lineNo++;
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                try {
                    String[] t = line.split(",");
                    if (t.length != 4) {
                        throw new IllegalArgumentException("expected col,row,state,color");
                    }
                    int col = Integer.parseInt(t[0].trim());
                    int row = Integer.parseInt(t[1].trim());
                    CellState s = CellState.valueOf(t[2].trim().toUpperCase(Locale.ROOT));
                    if (!inRange(col, row)) {
                        throw new IllegalArgumentException("cell is outside the configured grid");
                    }
                    if (s == CellState.EMPTY) {
                        continue;
                    }
                    boolean inProgress = (s == CellState.RESERVED || s == CellState.LEAVING);
                    state[col][row] = inProgress ? CellState.UNKNOWN : s;
                    color[col][row] = t[3].trim().toLowerCase(Locale.ROOT);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException(file + ", line " + lineNo + ": " + e.getMessage(), e);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the grid state from " + file, e);
        }
        log.info("Loaded the grid state from {}", file);
        if (hasUnknown()) {
            log.warn("Some cells are UNKNOWN: new jobs are refused until you declare them "
                    + "(PUT /api/grid/cells/{col}/{row})");
        }
    }
}
