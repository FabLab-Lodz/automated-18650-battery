package pl.fablablodz.thebrain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fazecast.jSerialComm.SerialPort;

import jakarta.annotation.PreDestroy;

/**
 * The USB serial connection to the Mega.
 *
 * connect() and send() must only be called from ONE thread (the worker).
 * abort() may be called from any thread.
 */
@Component
public class SerialLink {

    /** The firmware answered "error: ..." or did not answer in time. */
    public static class PlotterException extends IOException {
        public PlotterException(String message) {
            super(message);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(SerialLink.class);

    private final BrainProperties.Serial cfg;
    private volatile SerialPort port;
    private final StringBuilder rx = new StringBuilder();

    public SerialLink(BrainProperties props) {
        this.cfg = props.serial();
    }

    public boolean isOpen() {
        if (cfg.simulate()) {
            return true;
        }
        SerialPort p = port;
        return p != null && p.isOpen();
    }

    /** Opens the port (if needed) and checks that our firmware answers. */
    public void connect() throws IOException {
        if (isOpen()) {
            return;
        }
        SerialPort p = SerialPort.getCommPort(cfg.port());
        p.setComPortParameters(cfg.baud(), 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
        p.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 200, 0);
        if (!p.openPort()) {
            throw new IOException("Cannot open serial port " + cfg.port()
            		+ " (native error " + p.getLastErrorCode() + ")");
        }
        port = p;
        rx.setLength(0);
        try {
            // The Mega resets when the port is opened: wait for its "ready" line.
            long deadline = System.nanoTime() + Duration.ofSeconds(cfg.readyTimeoutSec()).toNanos();
            String line;
            while ((line = readLine(deadline)) != null) {
                if (line.equals("ready")) {
                    break;
                }
            }
            // Whether or not "ready" arrived, check that the right firmware answers.
            List<String> id = send("M115", Duration.ofSeconds(3));
            if (id.stream().noneMatch(s -> s.startsWith("XY-PLOTTER"))) {
                throw new IOException("Unexpected device on " + cfg.port() + ": " + id);
            }
            log.info("Mega connected on {} ({})", cfg.port(), id);
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    /**
     * Sends one line and waits for "ok". Returns any other lines the firmware
     * printed before "ok". Throws PlotterException on "error: ..." or timeout.
     */
    public List<String> send(String line, Duration timeout) throws IOException {
        if (cfg.simulate()) {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted");
            }
            return List.of();
        }
        SerialPort p = port;
        if (p == null || !p.isOpen()) {
            throw new IOException("Serial port is not open");
        }

        // throw away anything left over from earlier
        rx.setLength(0);
        int stale = p.bytesAvailable();
        if (stale > 0) {
            p.readBytes(new byte[stale], stale);
        }

        byte[] data = (line + "\n").getBytes(StandardCharsets.US_ASCII);
        log.debug(">> {}", line);
        if (p.writeBytes(data, data.length) < 0) {
            throw new IOException("Serial write failed (device unplugged?)");
        }

        long deadline = System.nanoTime() + timeout.toNanos();
        List<String> reply = new ArrayList<>();
        while (true) {
            String r = readLine(deadline);
            if (r == null) {
                throw new PlotterException("No reply from the Mega to: " + line);
            }
            if (r.isEmpty()) {
                continue;
            }
            if (r.startsWith("ok")) {
                return reply;
            }
            if (r.startsWith("error")) {
                throw new PlotterException(r);
            }
            reply.add(r);
            log.debug("<< {}", r);
        }
    }

    /** Asks the firmware to stop the move in progress (single '!' character). */
    public void abort() {
        if (cfg.simulate()) {
            return;
        }
        SerialPort p = port;
        if (p != null && p.isOpen()) {
            p.writeBytes(new byte[] { '!' }, 1);
        }
    }

    @PreDestroy
    public void close() {
        SerialPort p = port;
        port = null;
        if (p != null) {
            p.closePort();
        }
    }

    /** Next complete line, or null when the deadline passes. */
    private String readLine(long deadline) throws IOException {
        SerialPort p = port;
        if (p == null) {
            throw new IOException("Serial port is not open");
        }
        byte[] buf = new byte[256];
        while (true) {
            int nl = rx.indexOf("\n");
            if (nl >= 0) {
                String line = rx.substring(0, nl).trim();
                rx.delete(0, nl + 1);
                return line;
            }
            if (System.nanoTime() - deadline >= 0) {
                return null;
            }
            int n = p.readBytes(buf, buf.length);
            if (n < 0) {
                throw new IOException("Serial read failed (device unplugged?)");
            }
            if (n > 0) {
                rx.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
            }
        }
    }
}
