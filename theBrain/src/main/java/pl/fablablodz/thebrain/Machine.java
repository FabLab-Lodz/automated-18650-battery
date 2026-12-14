package pl.fablablodz.thebrain;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The Mega as TheBrain sees it: the serial link plus "has this connection been homed".
 * connect(), send() and ensureHomed() are for the worker thread only;
 * abort(), isConnected() and markUnhomed() are safe from any thread.
 */
@Component
public class Machine {

    private static final Logger log = LoggerFactory.getLogger(Machine.class);

    private final SerialLink link;
    private final BrainProperties props;
    private volatile boolean homed;

    public Machine(SerialLink link, BrainProperties props) {
        this.link = link;
        this.props = props;
    }

    public boolean isConnected() {
        return link.isOpen();
    }

    public void connect() throws IOException {
        link.connect();
    }

    /** Sends one line and waits for "ok" (G28 gets the long homing timeout). */
    public List<String> send(String line) throws IOException {
        boolean homing = line.toUpperCase(Locale.ROOT).startsWith("G28");
        Duration timeout = Duration.ofSeconds(
                homing ? props.serial().homeTimeoutSec() : props.serial().lineTimeoutSec());
        return link.send(line, timeout);
    }

    /** Homes, and selects absolute coordinates, if this connection has not been homed yet. */
    public void ensureHomed() throws IOException {
        if (!homed) {
            List<String> reply = send("G28");
            if (!reply.isEmpty()) {
                log.info("Homing: {}", reply);          // e.g. the drift found at the endstops
            }
            send("G90");
            homed = true;
        }
    }

    /** Something may have moved or reset the Mega: home again before the next move. */
    public void markUnhomed() {
        homed = false;
    }

    /** Sends the abort character right now. */
    public void abort() {
        link.abort();
    }

    /** Closes the connection; the next job reconnects (the Mega resets) and homes again. */
    public void close() {
        homed = false;
        link.close();
    }
}
