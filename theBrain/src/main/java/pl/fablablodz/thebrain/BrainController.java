package pl.fablablodz.thebrain;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class BrainController {

    public record PlacementRequest(String color, Integer col, Integer row) {
    }

    public record ChangePositionRequest(Integer fromCol, Integer fromRow, Integer toCol, Integer toRow) {
    }

    /** color is optional: without it the remembered color of the disc is used. */
    public record ReturnToColorRequest(Integer col, Integer row, String color) {
    }

    public record DeclareRequest(String color) {
    }

    public record CellRequest(Integer col, Integer row) {
    }

    public record ColorRequest(String color) {
    }

    public record PickupView(String name, String color, double x, double y) {
    }

    public record StatusView(boolean connected, boolean needsAttention, int activeJobs) {
    }

    private final BrainProperties props;
    private final GridState grid;
    private final JobService service;

    public BrainController(BrainProperties props, GridState grid, JobService service) {
        this.props = props;
        this.grid = grid;
        this.service = service;
    }

    // ---- reading ----

    /** The board: size and every cell that is not empty. */
    @GetMapping("/grid")
    public GridState.GridView grid() {
        return grid.view();
    }

    /** The pickup locations and the color each one holds. */
    @GetMapping("/pickups")
    public List<PickupView> pickups() {
        return props.pickups().stream()
                .map(p -> new PickupView(p.name(), p.color(), p.x(), p.y()))
                .toList();
    }

    @GetMapping("/status")
    public StatusView status() {
        return new StatusView(service.isConnected(), grid.hasUnknown(), service.activeCount());
    }

    // ---- queueing work: 202 Accepted, the job runs in the background ----

    /** A disc of the given color from its pickup to a cell. */
    @PostMapping("/placements")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job.View place(@RequestBody PlacementRequest req) {
        if (req == null || req.color() == null || req.col() == null || req.row() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "color, col and row are required");
        }
        return service.submitPlace(req.color(), req.col(), req.row());
    }

    /** The disc on one cell to another cell. */
    @PostMapping("/scripts/change-position")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job.View changePosition(@RequestBody ChangePositionRequest req) {
        if (req == null || req.fromCol() == null || req.fromRow() == null
                || req.toCol() == null || req.toRow() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "fromCol, fromRow, toCol and toRow are required");
        }
        return service.submitChangePosition(req.fromCol(), req.fromRow(), req.toCol(), req.toRow());
    }

    /** The disc on a cell back to the pickup of a color. */
    @PostMapping("/scripts/return-to-color")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job.View returnToColor(@RequestBody ReturnToColorRequest req) {
        if (req == null || req.col() == null || req.row() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "col and row are required");
        }
        return service.submitReturnToColor(req.col(), req.row(), req.color());
    }

    // ---- the queue ----

    /** Queue and recent jobs, oldest first. */
    @GetMapping("/jobs")
    public List<Job.View> jobs() {
        return service.views();
    }

    @GetMapping("/jobs/{id}")
    public Job.View job(@PathVariable String id) {
        return service.view(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such job"));
    }

    /** Cancel a waiting or running job. */
    @DeleteMapping("/jobs/{id}")
    public ResponseEntity<Void> cancel(@PathVariable String id) {
        service.cancel(id);
        return ResponseEntity.noContent().build();
    }

    // ---- operator corrections (no motion) ----

    /** Declare what is really in a cell. Body {"color": "red"} or {"color": null} for empty. */
    @PutMapping("/grid/cells/{col}/{row}")
    public ResponseEntity<Void> declare(@PathVariable int col, @PathVariable int row,
                                        @RequestBody(required = false) DeclareRequest body) {
        service.declareCell(col, row, body == null ? null : body.color());
        return ResponseEntity.noContent().build();
    }

    /** Declare the whole board empty. */
    @DeleteMapping("/grid")
    public ResponseEntity<Void> clearGrid() {
        service.clearGrid();
        return ResponseEntity.noContent().build();
    }

    // ---- operator: single head actions (not tracked in the board memory) ----

    /** Head up and grip off. */
    @PostMapping("/head/release")
    public ResponseEntity<Void> releaseHead() {
        service.releaseHead();
        return ResponseEntity.noContent().build();
    }

    // ---- operator: single head actions (not tracked in the board memory) ----

    /** Move the head over the centre of a cell. The head is not raised or lowered. */
    @PostMapping("/head/move-to-cell")
    public ResponseEntity<Void> moveToCell(@RequestBody CellRequest req) {
        if (req == null || req.col() == null || req.row() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "col and row are required");
        }
        service.moveToCell(req.col(), req.row());
        return ResponseEntity.noContent().build();
    }

    /** Move the head over the pickup that holds this color. The head is not raised or lowered. */
    @PostMapping("/head/move-to-pickup")
    public ResponseEntity<Void> moveToPickup(@RequestBody ColorRequest req) {
        service.moveToPickup(req == null ? null : req.color());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/head/down")
    public ResponseEntity<Void> headDown() {
        service.headDown();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/head/up")
    public ResponseEntity<Void> headUp() {
        service.headUp();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/head/grip/on")
    public ResponseEntity<Void> gripOn() {
        service.gripOn();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/head/grip/off")
    public ResponseEntity<Void> gripOff() {
        service.gripOff();
        return ResponseEntity.noContent().build();
    }
}
