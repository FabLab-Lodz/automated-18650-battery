package pl.fablablodz.thebrain;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Test pages (/gcode, /action, /scripts) and the raw G-code endpoints they use.
 * Everything here answers 404 unless thebrain.test-ui=true.
 */
@RestController
public class WebUiController {

    private static final MediaType HTML = new MediaType("text", "html", StandardCharsets.UTF_8);
    private static final Logger log = LoggerFactory.getLogger(GridState.class);

    public record GcodeRequest(String line) {
    }

    private final BrainProperties props;
    private final JobService service;

    public WebUiController(BrainProperties props, JobService service) {
        this.props = props;
        this.service = service;
    }

    @GetMapping("/gcode")
    public ResponseEntity<Resource> gcodePage() {
        return page("webui/gcode.html");
    }

    @GetMapping("/action")
    public ResponseEntity<Resource> actionPage() {
        return page("webui/action.html");
    }

    @GetMapping("/scripts")
    public ResponseEntity<Resource> scriptsPage() {
        return page("webui/scripts.html");
    }

    @GetMapping("/pack")
    public ResponseEntity<Resource> packPage() {
    	return page("webui/pack.html");
    }

    /** Send one raw G-code line to the Mega and wait for its reply. */
    @PostMapping("/api/gcode")
    public JobService.GcodeResult gcode(@RequestBody GcodeRequest request) {
        requireEnabled();
        return service.sendRaw(request == null ? null : request.line());
    }

    /** Send the '!' abort character immediately. */
    @PostMapping("/api/gcode/abort")
    public ResponseEntity<Void> abort() {
        requireEnabled();
        service.abortNow();
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<Resource> page(String path) {
        requireEnabled();
        return ResponseEntity.ok().contentType(HTML).body(new ClassPathResource(path));
    }

    @GetMapping("/api/qrcode")
    //@ResponseBody
    public String qrcode(@RequestParam(name = "qr") String cellID) {
        log.info("Read cell ID: " + cellID);
        return "cellID: " + cellID;
    }
    
    @GetMapping("/api/qrcode/status")
    //@ResponseBody
    public void qrStatus() {
        log.info("QR code reader is running");
        return;
    }
    
    @GetMapping("/api/capacity")
    //@ResponseBody
    public void capacity(@RequestParam String mah, @RequestParam String irohm) {
        log.info("Battery's params are: capacity = " + mah + "; Rint = " + irohm);
        return;
    }
    
    @GetMapping("/api/capacity/status")
    //@ResponseBody
    public void capacityStatus() {
        log.info("Capacity tester is running");
        return;
    }
    
    @GetMapping("/api/charger/status")
    //@ResponseBody
    public void chargerStatus() {
        log.info("Capacity tester is running");
        return;
    }
    
    private void requireEnabled() {
        if (!props.webUi()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
