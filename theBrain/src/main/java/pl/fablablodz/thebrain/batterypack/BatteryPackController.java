package pl.fablablodz.thebrain.batterypack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import pl.fablablodz.thebrain.batterypack.BatteryPackService.Cell;
import pl.fablablodz.thebrain.batterypack.BatteryPackService.GridConfig;
import pl.fablablodz.thebrain.batterypack.BatteryPackService.PackResult;

@RestController
@RequestMapping("/api/v1/battery-pack")
@CrossOrigin(origins = "*") // Enable for local frontend testing
public class BatteryPackController {
	
    private static final MediaType HTML = new MediaType("text", "html", StandardCharsets.UTF_8);

    private final BatteryPackService packService;

    public BatteryPackController(BatteryPackService packService) {
        this.packService = packService;
    }

    @GetMapping("/pack")
    public ResponseEntity<Resource> packPage() {
        return ResponseEntity.ok().contentType(HTML).body(new ClassPathResource("webui/pack.html"));
    }
    
    public record CellInput(int id, int capacityMah, double internalResistanceMohm) {}

    public record PackRequest(
            int seriesCount,
            int parallelCount,
            Double gridPitchMm,
            Double maxAllowedIrMohm,
            List<CellInput> cells
    ) {}

    public record SeriesGroupSummary(
            int groupNumber,
            int totalCapacityMah,
            double equivalentResistanceMohm,
            List<Integer> cellIds
    ) {}

    public record PackResponse(
            String configuration,
            double widthMm,
            double lengthMm,
            int effectiveCapacityMah,
            int totalInputCells,
            int unusedHealthyCells,
            List<SeriesGroupSummary> groups,
            String layoutImageBase64
    ) {}

    @PostMapping(value = "/layout", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PackResponse> generateLayout(@RequestBody PackRequest req) throws IOException {
        GridConfig config = packService.resolveConfig(65.0, 18.0, req.maxAllowedIrMohm());

        List<Cell> cells = req.cells().stream()
                .map(c -> new Cell(c.id(), c.capacityMah(), c.internalResistanceMohm()))
                .toList();

        PackResult result = packService.generatePack(cells, req.seriesCount(), req.parallelCount(), config);

        List<SeriesGroupSummary> summaries = result.groups().stream()
                .map(g -> new SeriesGroupSummary(
                        g.getGroupIndex() + 1,
                        g.getTotalCapacityMah(),
                        Math.round(g.getEquivalentResistanceMohm() * 100.0) / 100.0,
                        g.getCells().stream().map(Cell::id).toList()
                ))
                .toList();

        return ResponseEntity.ok(new PackResponse(
                result.configuration(),
                result.widthMm(),
                result.lengthMm(),
                result.effectiveCapacityMah(),
                result.totalInputCells(),
                result.unusedHealthyCells(),
                summaries,
                Base64.getEncoder().encodeToString(result.pngBytes())
        ));
    }
}