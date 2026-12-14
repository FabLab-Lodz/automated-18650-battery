/*
 * TEC06 Capacity Forwarder
 * ------------------------
 * Reads the TEC-06 li-ion capacity tester's 15-byte binary frames on an ESP32
 * hardware UART (128000 baud, 8 data bits, even parity, 1 stop bit).
 *
 * It does NOT stream. It watches the tester's state byte and, the moment a
 * test finishes (state 3 = Finished), POSTs just two numbers:
 *
 *     {"mah_total": 1280, "ir_mohms": 40}
 *
 * to http://<DEVICE_IP>:<PORT>/capacity. The Java side invents the record id.
 *
 * The frame layout and decoding maths come from Russell Graves' tec06.c
 * (https://github.com/Syonyk/TEC06), reproduced below almost verbatim.
 *
 * Board: any ESP32 with a spare UART (ESP32, ESP32-S3, ESP32-C3 ...).
 * NOTE: an ESP8266 cannot do 8E1, and its baud generator cannot hit 128000.
 *
 * Wiring (3.3 V logic only, no RS-232 levels):
 *   TEC-06 TX  ->  ESP32 GPIO16 (UART1 RX)
 *   TEC-06 GND ->  ESP32 GND
 */

#include <WiFi.h>
#include <HTTPClient.h>

// ---------------------------------------------------------------------------
// Configuration
// ---------------------------------------------------------------------------
static const char *WIFI_SSID    = "YOUR_SSID";
static const char *WIFI_PASS    = "YOUR_PASSWORD";

static const char *ENDPOINT_URL = "http://<DEVICE_IP>:<PORT>/capacity";

static const int      PIN_RX    = 16;           // ESP32 RX  <- TEC-06 TX
static const int      PIN_TX    = 17;           // unused, kept off the TEC-06
static const uint32_t TEC06_BAUD = 128000;      // 80 MHz / 128000 = 625, exact

static const uint32_t WIFI_RETRY_MS  = 5000;
static const uint16_t HTTP_TIMEOUT_MS = 3000;
static const uint8_t  MAX_SEND_TRIES = 10;      // then give up on a result
static const uint32_t SEND_RETRY_MS   = 2000;   // gap between attempts

// If the board boots while the tester already shows "Finished", post the
// numbers once (you probably want them) - at the risk of doing it twice if you
// power-cycle the ESP32 after a test. Set to false to only report transitions.
static const bool POST_FINISHED_AT_BOOT = true;

// ---------------------------------------------------------------------------
// TEC06 protocol (from tec06.c)
// ---------------------------------------------------------------------------
#define MAGIC0          0xaa
#define MAGIC1          0x6a
#define MAGIC_TERM      0xac
#define EXPECTED_LENGTH 15

#define STATE_RUNNING   1
#define STATE_STOPPED   2
#define STATE_FINISHED  3

struct Tec06Frame {
    int32_t  current_ma;
    int32_t  battery_mv;
    int32_t  termination_mv;
    uint32_t mah_total;
    int32_t  ir_mohms;
    uint8_t  state_raw;      // 1 Running, 2 Stopped, 3 Finished, 0 Unknown
    bool     frame_is_valid;
};

static const char *stateName(uint8_t s) {
    switch (s) {
        case STATE_RUNNING:  return "Running";
        case STATE_STOPPED:  return "Stopped";
        case STATE_FINISHED: return "Finished";
        default:             return "Unknown";
    }
}

/*
 * Decode one complete 15-byte frame.
 * tec06.c uses uint32_t throughout; the offsets (current -17, voltage -0x200,
 * IR -20) can underflow on a cold/garbled frame, so signed intermediates are
 * used here and negative results are clamped to 0.
 */
static Tec06Frame decodeBuffer(const uint8_t *buf, size_t n) {
    Tec06Frame f;
    memset(&f, 0, sizeof(f));

    if (n != EXPECTED_LENGTH) return f;
    if (buf[0] != MAGIC0 || buf[1] != MAGIC1 || buf[14] != MAGIC_TERM) return f;

    // 2-3: current set, mA = 10 * (value - 17)
    int32_t temp = ((int32_t)buf[2] << 8) | buf[3];
    temp = (temp - 17) * 10;
    f.current_ma = temp > 0 ? temp : 0;

    // 4-5: battery voltage, mV, offset by 0x200
    temp = ((int32_t)buf[4] << 8) | buf[5];
    temp -= 0x200;
    f.battery_mv = temp > 0 ? temp : 0;

    // 6-7: termination voltage, mV, direct
    f.termination_mv = ((int32_t)buf[6] << 8) | buf[7];

    // 8-10: mAh through the device, big endian, 3 bytes
    f.mah_total = ((uint32_t)buf[8] << 16) | ((uint32_t)buf[9] << 8) | buf[10];

    // 11-12: internal resistance, mOhm, offset by 20
    temp = ((int32_t)buf[11] << 8) | buf[12];
    temp -= 20;
    f.ir_mohms = temp > 0 ? temp : 0;

    // 13: state
    f.state_raw = buf[13];
    if (f.state_raw == 0 || f.state_raw > 3) f.state_raw = 0;

    f.frame_is_valid = true;
    return f;
}

// ---------------------------------------------------------------------------
// Byte-level framing / resync
// ---------------------------------------------------------------------------
static uint8_t frameBuf[EXPECTED_LENGTH];
static size_t  frameLen = 0;

static uint8_t  g_last_state   = 0;      // last state we looked at
static bool     g_have_state   = false;
static bool     g_reported     = false;  // this test's result is already sent
static uint32_t g_frames_ok    = 0;
static uint32_t g_frames_bad   = 0;
static uint32_t g_results_sent = 0;
static uint32_t g_results_failed = 0;
static uint32_t g_last_try_ms  = 0;
static uint8_t  g_tries        = 0;     // attempts for the current test

/* Throw away everything before the next 0xAA 0x6A inside the partial buffer. */
static void resyncPartial() {
    size_t i = 1;
    for (; i + 1 < frameLen; i++) {
        if (frameBuf[i] == MAGIC0 && frameBuf[i + 1] == MAGIC1) break;
    }

    if (i + 1 >= frameLen) {
        // No new magic pair: keep a trailing 0xAA as possible frame start.
        if (frameLen > 0 && frameBuf[frameLen - 1] == MAGIC0) {
            frameBuf[0] = MAGIC0;
            frameLen = 1;
        } else {
            frameLen = 0;
        }
    } else {
        memmove(frameBuf, frameBuf + i, frameLen - i);
        frameLen -= i;
    }
}

// ---------------------------------------------------------------------------
// WiFi + HTTP
// ---------------------------------------------------------------------------
static bool wifiEnsure();

/* POST the two numbers. Returns true when the server answered 2xx. */
static bool sendResult(const Tec06Frame &f) {
    if (!wifiEnsure()) {
        Serial.println("[http] WiFi down, will retry");
        return false;
    }

    char payload[96];
    snprintf(payload, sizeof(payload),
             "{\"mah_total\":%lu,\"ir_mohms\":%ld}",
             (unsigned long)f.mah_total, (long)f.ir_mohms);

    WiFiClient client;
    HTTPClient http;
    http.setConnectTimeout(HTTP_TIMEOUT_MS);
    http.setTimeout(HTTP_TIMEOUT_MS);
    http.setReuse(false);

    if (!http.begin(client, ENDPOINT_URL)) {
        Serial.println("[http] begin() failed");
        return false;
    }
    http.addHeader("Content-Type", "application/json");

    int code = http.POST((uint8_t *)payload, strlen(payload));
    Serial.printf("[http] %d  %s  %lu mAh  %ld mOhm\n",
                  code, payload,
                  (unsigned long)f.mah_total, (long)f.ir_mohms);
    if (code <= 0) Serial.printf("[http] error: %s\n", http.errorToString(code).c_str());

    http.end();
    return code >= 200 && code < 300;
}

// ---------------------------------------------------------------------------
// Finish detection
// ---------------------------------------------------------------------------
static void handleFrame(const uint8_t *buf) {
    Tec06Frame f = decodeBuffer(buf, EXPECTED_LENGTH);
    if (!f.frame_is_valid) { g_frames_bad++; return; }

    g_frames_ok++;

    bool first = !g_have_state;
    bool finished = (f.state_raw == STATE_FINISHED);
    bool justFinished = finished && (!g_have_state || g_last_state != STATE_FINISHED);

    g_last_state = f.state_raw;
    g_have_state = true;

    // A new test starts when the tester goes back to Running/Stopped.
    if (f.state_raw == STATE_RUNNING || f.state_raw == STATE_STOPPED) {
        g_reported = false;
        g_tries    = 0;
    }

    bool bootCase = first && finished && POST_FINISHED_AT_BOOT;

    if (finished && !g_reported && g_tries < MAX_SEND_TRIES) {
        uint32_t now = millis();
        bool due = justFinished || bootCase || g_tries == 0
                   || (now - g_last_try_ms) >= SEND_RETRY_MS;
        if (due) {
            g_last_try_ms = now;
            g_tries++;
            if (sendResult(f)) {
                g_reported = true;
                g_results_sent++;
            } else {
                // Leave g_reported false so a later frame retries.
                g_results_failed++;
                Serial.printf("[http] attempt %u/%u failed, retrying\n",
                              g_tries, MAX_SEND_TRIES);
            }
        }
    }
}

static void feedByte(uint8_t b) {
    if (frameLen == 0) {
        if (b == MAGIC0) frameBuf[frameLen++] = b;
        return;
    }
    if (frameLen == 1) {
        if (b == MAGIC1) frameBuf[frameLen++] = b;
        else if (b != MAGIC0) frameLen = 0;   // stay latched on a repeated 0xAA
        return;
    }

    frameBuf[frameLen++] = b;

    if (frameLen == EXPECTED_LENGTH) {
        if (frameBuf[EXPECTED_LENGTH - 1] == MAGIC_TERM) {
            handleFrame(frameBuf);
            frameLen = 0;
        } else {
            g_frames_bad++;
            resyncPartial();
        }
    }
}

static bool wifiEnsure() {
    if (WiFi.status() == WL_CONNECTED) return true;

    static uint32_t lastTry = 0;
    uint32_t now = millis();
    if (lastTry != 0 && (now - lastTry) < WIFI_RETRY_MS) return false;
    lastTry = now ? now : 1;

    Serial.printf("[wifi] connecting to %s ...\n", WIFI_SSID);
    WiFi.mode(WIFI_STA);
    WiFi.setAutoReconnect(true);
    WiFi.begin(WIFI_SSID, WIFI_PASS);
    return false;
}

// ---------------------------------------------------------------------------
// Setup / loop
// ---------------------------------------------------------------------------
void setup() {
    Serial.begin(115200);
    delay(200);
    Serial.println();
    Serial.println("TEC06 Capacity Forwarder - reports once per finished test");

    Serial1.setRxBufferSize(4096);           // survive the blocking HTTP POST
    Serial1.begin(TEC06_BAUD, SERIAL_8E1, PIN_RX, PIN_TX);
    Serial.printf("[uart] UART1 @ %lu 8E1 on RX=%d\n",
                  (unsigned long)TEC06_BAUD, PIN_RX);

    wifiEnsure();
}

void loop() {
    // Drain the UART completely, then let the (blocking) POST happen.
    while (Serial1.available() > 0) {
        feedByte((uint8_t)Serial1.read());
    }

    if (WiFi.status() != WL_CONNECTED) {
        wifiEnsure();
    }

    // Heartbeat: shows the live state so you can watch progress in the monitor.
    static uint32_t lastBeat = 0;
    uint32_t now = millis();
    if (now - lastBeat >= 10000) {
        lastBeat = now;
        Serial.printf("[stat] state=%s reported=%d sent=%lu failed=%lu ok=%lu bad=%lu wifi=%d\n",
                      stateName(g_last_state), (int)g_reported,
                      (unsigned long)g_results_sent, (unsigned long)g_results_failed,
                      (unsigned long)g_frames_ok, (unsigned long)g_frames_bad,
                      (int)WiFi.status());
    }

    delay(2);
}
