/*
  @author: Maciej Zamecznik (maciej.zamecznik@fablablodz.pl)
   
  This program is free software; you can redistribute it and/or modify it under
  the terms of the GNU General Public License as published by he Free Software
  Foundation; either version 3 of the License, or (at your option) any later version.
  
  XY cartesian pick-and-place gantry, serial control (v4): Arduino Mega 2560 + RAMPS 1.4 + DRV8825
  No libraries needed. Serial: 115200 baud, one command per line ('\n').
  XY movement is done by stepper motors, pick-and-place arm is pneumatic controlled by hot-bed and extruder pins.
  Implements small subset of G-code. Is intended to be only operated by passing gcode commands with USB-serial interface

  Each motor drives its own axis (X motor -> X, Y motor -> Y).
  Minimum endstops at X and Y. The head (suction cup on a pneumatic cylinder)
  is driven by two valves on RAMPS MOSFET outputs: one moves the head down/up,
  one switches the suction on/off.
  Home = X0 Y0 = near the two endstops (see HOME_OFFSET_MM).
  Without homing, the position at power-up/reset is declared X0 Y0.

  Commands (a G-code subset):
    G28 [X] [Y]                  home both axes (or only the named ones), pen up
    G0  X<mm> Y<mm>              travel move at TRAVEL_FEED_MM_MIN
    G1  X<mm> Y<mm> F<mm/min>    drawing move; F sets the drawing speed
    X<mm> Y<mm>                  shorthand for G1
    G90 / G91                    absolute (default) / relative coordinates
    G92 X<mm> Y<mm>              declare the current position (no motion)
    G21                          millimetres (accepted, ignored)
    M3 / M5                      head down / head up (cylinder valve)
    M10 / M11                    suction on / suction off (vacuum valve)
    M17 / M18 (or M84)           enable / disable motors (M18 clears "homed")
    M114                         report position, e.g.  X:12.50 Y:3.00
    M115                         report firmware name
    M119                         report endstops, homed flags, head and suction
    !                            (single character, no newline) abort the
                                 move or homing in progress, head goes up
                                 (suction is left as it is)
  Comments after ';' or '(' are ignored.

  Replies:
    "ok"             after the line has been executed (wait for it before
                     sending the next line; G28 can take up to a minute)
    "error: ..."     line rejected, move aborted, endstop hit, homing failed
    "ready"          sent once after reset (the Mega resets whenever a
                     program opens the serial port)
*/
#include "src/hardware_config.h"

// ---- Mechanics (adjust to your hardware) ----
const float STEPS_PER_MM_X = (float)(STEPS_PER_REV_X * MICROSTEPS_X) / (BELT_PITCH_MM_X * PULLEY_TEETH_X);
const float STEPS_PER_MM_Y = (float)(STEPS_PER_REV_Y * MICROSTEPS_Y) / (BELT_PITCH_MM_Y * PULLEY_TEETH_Y);


// ---- State ----
long  posX = 0, posY = 0;                   // current position in steps
bool  absMode = true;
bool  homedX = false, homedY = false;
bool  headDown = false, suctionOn = false;
float feedMmMin = DEFAULT_FEED_MM_MIN;

const int STOP_NONE = 0, STOP_ABORT = 1, STOP_ENDSTOP = 2;
int stopReason = STOP_NONE;

const int HOME_OK = 0, HOME_FAIL = 1, HOME_ABORT = 2;

const int BUF_LEN = 96;
char lineBuf[BUF_LEN];
int  lineLen = 0;
bool lineOverflow = false;

bool once = true;

void setMotors(bool on) {
  digitalWrite(X_ENABLE_PIN, !on);   // RAMPS enable is active-low: LOW = enabled
  digitalWrite(Y_ENABLE_PIN, !on);
}

void headMove(bool down) {
  digitalWrite(HEAD_PIN, (down == HEAD_DOWN_ENERGIZED) ? HIGH : LOW);
  headDown = down;
  delay(down ? HEAD_DOWN_MS : HEAD_UP_MS);
}

void suctionSet(bool on) {
  digitalWrite(VACUUM_PIN, (on == SUCTION_ENERGIZED_IS_ON) ? HIGH : LOW);
  suctionOn = on;
  delay(on ? SUCTION_ON_MS : SUCTION_OFF_MS);
}

void setup() {
  Serial.begin(115200);

  pinMode(X_STEP_PIN, OUTPUT);  pinMode(X_DIR_PIN, OUTPUT);  pinMode(X_ENABLE_PIN, OUTPUT);
  pinMode(Y_STEP_PIN, OUTPUT);  pinMode(Y_DIR_PIN, OUTPUT);  pinMode(Y_ENABLE_PIN, OUTPUT);
  pinMode(X_MIN_PIN, INPUT_PULLUP);
  pinMode(Y_MIN_PIN, INPUT_PULLUP);
  pinMode(HEAD_PIN, OUTPUT);
  pinMode(VACUUM_PIN, OUTPUT);

  setMotors(true);
  headMove(false);                     // start with the head up
  suctionSet(false);                   // and the suction off

  Serial.println(F("ready"));
}

// Wait for a number of microseconds (any length)
void waitUs(unsigned long us) {
  while (us > 16000UL) { delayMicroseconds(16000); us -= 16000UL; }
  delayMicroseconds((unsigned int)us);
}

void flushInput() {
  while (Serial.available()) Serial.read();
  lineLen = 0;
  lineOverflow = false;
}

bool abortRequested() {
  return Serial.available() && Serial.peek() == '!';
}

bool endstopHit(char axis) {
  return digitalRead(axis == 'X' ? X_MIN_PIN : Y_MIN_PIN) == ENDSTOP_TRIGGERED;
}

// ---- Single-axis stepping (used for homing) ----
void setDir(char axis, bool positive) {
  if (axis == 'X') digitalWrite(X_DIR_PIN, (positive ^ INVERT_X) ? HIGH : LOW);
  else             digitalWrite(Y_DIR_PIN, (positive ^ INVERT_Y) ? HIGH : LOW);
  delayMicroseconds(5);
}

void stepPulse(char axis, unsigned long intervalUs) {
  int pin = (axis == 'X') ? X_STEP_PIN : Y_STEP_PIN;
  digitalWrite(pin, HIGH);
  delayMicroseconds(5);
  digitalWrite(pin, LOW);
  waitUs(intervalUs);
}

unsigned long feedToIntervalUs(float feedMmMin, float stepsPerMm) {
  return (unsigned long)(60000000.0 / (feedMmMin * stepsPerMm));
}

// Home one axis toward its minimum endstop and set its position
int homeAxis(char axis) {
  float spm    = (axis == 'X') ? STEPS_PER_MM_X : STEPS_PER_MM_Y;
  float areaMM = (axis == 'X') ? MAX_X_MM : MAX_Y_MM;
  unsigned long fastUs = feedToIntervalUs(HOMING_FEED_FAST, spm);
  unsigned long slowUs = feedToIntervalUs(HOMING_FEED_SLOW, spm);
  long k;

  // 1) already on the switch: move away until it releases
  if (endstopHit(axis)) {
    setDir(axis, true);
    long releaseSteps = lround(HOME_BACKOFF_MM * 3.0 * spm);
    for (k = 0; k < releaseSteps && endstopHit(axis); k++) {
      if (((k & 31) == 0) && abortRequested()) return HOME_ABORT;
      stepPulse(axis, slowUs);
    }
    if (endstopHit(axis)) return HOME_FAIL;     // never released: check wiring/polarity
  }

  // 2) fast approach toward the switch
  setDir(axis, false);
  long searchSteps = lround((areaMM + HOME_EXTRA_MM) * spm);
  for (k = 0; k < searchSteps && !endstopHit(axis); k++) {
    if (((k & 31) == 0) && abortRequested()) return HOME_ABORT;
    stepPulse(axis, fastUs);
  }
  if (!endstopHit(axis)) return HOME_FAIL;      // switch never triggered

  // 3) back off
  setDir(axis, true);
  long backSteps = lround(HOME_BACKOFF_MM * spm);
  for (k = 0; k < backSteps; k++) stepPulse(axis, fastUs);

  // 4) slow, precise approach
  setDir(axis, false);
  long slowSteps = lround(HOME_BACKOFF_MM * 2.0 * spm);
  for (k = 0; k < slowSteps && !endstopHit(axis); k++) {
    if (((k & 31) == 0) && abortRequested()) return HOME_ABORT;
    stepPulse(axis, slowUs);
  }
  if (!endstopHit(axis)) return HOME_FAIL;

  // 5) the switch triggers at -HOME_OFFSET_MM
  long trig = -lround(HOME_OFFSET_MM * spm);
  if (axis == 'X') posX = trig; else posY = trig;
  return HOME_OK;
}

// Straight line to target (mm). Returns false if stopped early (see stopReason).
bool moveTo(float xmm, float ymm, float feed) {
  stopReason = STOP_NONE;
  long tx = lround(xmm * STEPS_PER_MM_X);
  long ty = lround(ymm * STEPS_PER_MM_Y);
  long sx = tx - posX;
  long sy = ty - posY;
  if (sx == 0 && sy == 0) return true;

  float dxMM = sx / STEPS_PER_MM_X;
  float dyMM = sy / STEPS_PER_MM_Y;
  float dist = sqrt(dxMM * dxMM + dyMM * dyMM);

  long a = labs(sx), b = labs(sy);
  long n = max(a, b);
  bool negX = (sx < 0), negY = (sy < 0);

  // time for the whole move, then step interval on the dominant axis
  float totalUs = dist / (feed / 60.0) * 1000000.0;
  unsigned long target = (unsigned long)(totalUs / n);
  if (target < MIN_STEP_US) target = MIN_STEP_US;

  digitalWrite(X_DIR_PIN, ((sx >= 0) ^ INVERT_X) ? HIGH : LOW);
  digitalWrite(Y_DIR_PIN, ((sy >= 0) ^ INVERT_Y) ? HIGH : LOW);
  delayMicroseconds(5);

  long ramp = min(n / 2, RAMP_STEPS);
  long errX = 0, errY = 0;
  long doneX = 0, doneY = 0;
  bool completed = true;
  // DEBUG print total steps
  Serial.print(F("total steps to go: n=")); Serial.println(n);
  for (long i = 0; i < n; i++) {
    // every 32 steps: has the PC sent '!' to abort?
    if (((i & 31) == 0) && abortRequested()) {
      stopReason = STOP_ABORT;
      completed = false;
      break;
    }

    errX += a; errY += b;
    bool stepX = false, stepY = false;
    if (errX >= n) { errX -= n; stepX = true; }
    if (errY >= n) { errY -= n; stepY = true; }

    // crash guard: moving toward a triggered endstop
    if (stepX && negX && endstopHit('X')) { stopReason = STOP_ENDSTOP; homedX = false; completed = false; break; }
    if (stepY && negY && endstopHit('Y')) { stopReason = STOP_ENDSTOP; homedY = false; completed = false; break; }

    if (stepX) { digitalWrite(X_STEP_PIN, HIGH); doneX++; }
    if (stepY) { digitalWrite(Y_STEP_PIN, HIGH); doneY++; }
    delayMicroseconds(5);
    digitalWrite(X_STEP_PIN, LOW);
    digitalWrite(Y_STEP_PIN, LOW);

    // slow start, slow end
    unsigned long interval = target;
    if (ramp > 0 && target < START_STEP_US) {
      long k = min(i, n - 1 - i);
      if (k < ramp) {
        interval = target + ((START_STEP_US - target) * (unsigned long)(ramp - k)) / (unsigned long)ramp;
      }
    }
    waitUs(interval);
  }

  // track the real position, also after a stop
  posX += (sx >= 0) ? doneX : -doneX;
  posY += (sy >= 0) ? doneY : -doneY;
  return completed;
}

// Report a move that stopped early: lift the head (suction stays as it is),
// drop pending input, send error
void reportStop() {
  headMove(false);
  flushInput();
  Serial.println(stopReason == STOP_ENDSTOP ? F("error: endstop hit") : F("error: aborted"));
}

void homeCommand(bool doX, bool doY) {
  headMove(false);
  for (int a = 0; a < 2; a++) {
    if ((a == 0 && !doX) || (a == 1 && !doY)) continue;
    char axis = (a == 0) ? 'X' : 'Y';

    int r = homeAxis(axis);
    if (r == HOME_ABORT) { stopReason = STOP_ABORT; reportStop(); return; }
    if (r == HOME_FAIL) {
      if (axis == 'X') homedX = false; else homedY = false;
      flushInput();
      Serial.print(F("error: homing failed "));
      Serial.println(axis);
      return;
    }
    if (axis == 'X') homedX = true; else homedY = true;

    // move this axis to coordinate 0 (HOME_OFFSET_MM away from the switch)
    bool ok = (axis == 'X')
      ? moveTo(0, posY / STEPS_PER_MM_Y, TRAVEL_FEED_MM_MIN)
      : moveTo(posX / STEPS_PER_MM_X, 0, TRAVEL_FEED_MM_MIN);
    if (!ok) { reportStop(); return; }
  }
  Serial.println(F("ok"));
}

// Find a letter in the line and read the number after it
bool findParam(const char *s, char key, float &val) {
  for (; *s; s++) {
    if (*s == key) { val = atof(s + 1); return true; }
  }
  return false;
}

bool isBlank(const char *s) {
  for (; *s; s++) if (*s != ' ' && *s != '\t') return false;
  return true;
}

void reportPosition() {
  Serial.print(F("X:")); Serial.print(posX / STEPS_PER_MM_X, 2);
  Serial.print(F(" Y:")); Serial.println(posY / STEPS_PER_MM_Y, 2);
}

void reportEndstops() {
  Serial.print(F("x_min: ")); Serial.println(endstopHit('X') ? F("TRIGGERED") : F("open"));
  Serial.print(F("y_min: ")); Serial.println(endstopHit('Y') ? F("TRIGGERED") : F("open"));
  Serial.print(F("homed: X=")); Serial.print(homedX ? 1 : 0);
  Serial.print(F(" Y="));       Serial.println(homedY ? 1 : 0);
  Serial.print(F("head: "));    Serial.println(headDown ? F("down") : F("up"));
  Serial.print(F("suction: ")); Serial.println(suctionOn ? F("on") : F("off"));
}

void processLine(char *line) {
  // strip comments and make upper case
  for (char *p = line; *p; p++) {
    if (*p == ';' || *p == '(') { *p = 0; break; }
    *p = toupper(*p);
  }
  if (isBlank(line)) { Serial.println(F("ok")); return; }

  float v, x = 0, y = 0, f = 0;
  bool hasX = findParam(line, 'X', x);
  bool hasY = findParam(line, 'Y', y);
  bool hasF = findParam(line, 'F', f);

  char type = 0;
  int code = 0;
  if (findParam(line, 'G', v))      { type = 'G'; code = (int)v; }
  else if (findParam(line, 'M', v)) { type = 'M'; code = (int)v; }
  else if (hasX || hasY)            { type = 'G'; code = 1; }   // bare "X10 Y5"
  else { Serial.println(F("error: unknown command")); return; }

  if (type == 'G' && (code == 0 || code == 1)) {
    if (REQUIRE_HOMING && !(homedX && homedY)) {
      Serial.println(F("error: not homed, send G28"));
      return;
    }
    float curX = posX / STEPS_PER_MM_X;
    float curY = posY / STEPS_PER_MM_Y;
    float tx = curX, ty = curY;
    if (hasX) tx = absMode ? x : curX + x;
    if (hasY) ty = absMode ? y : curY + y;

    if (ENABLE_LIMITS && (tx < 0 || tx > MAX_X_MM || ty < 0 || ty > MAX_Y_MM)) {
      Serial.println(F("error: out of range"));
      return;
    }
    if (hasF) {
      if (f < 1) f = 1;
      if (f > MAX_FEED_MM_MIN) f = MAX_FEED_MM_MIN;
      feedMmMin = f;
    }
    float feed = (code == 0) ? TRAVEL_FEED_MM_MIN : feedMmMin;

    if (moveTo(tx, ty, feed)) { Serial.println(F("ok"));Serial.println(tx); }
    else reportStop();
  }
  else if (type == 'G' && code == 28) {
    // no axis named = both axes
    homeCommand(hasX || !hasY, hasY || !hasX);
  }
  else if (type == 'G' && code == 90) { absMode = true;  Serial.println(F("ok")); }
  else if (type == 'G' && code == 91) { absMode = false; Serial.println(F("ok")); }
  else if (type == 'G' && code == 21) { Serial.println(F("ok")); }
  else if (type == 'G' && code == 92) {
    if (hasX) { posX = lround(x * STEPS_PER_MM_X); homedX = true; }
    if (hasY) { posY = lround(y * STEPS_PER_MM_Y); homedY = true; }
    Serial.println(F("ok"));
  }
  else if (type == 'M' && code == 3)  { headMove(true);    Serial.println(F("ok")); }
  else if (type == 'M' && code == 5)  { headMove(false);   Serial.println(F("ok")); }
  else if (type == 'M' && code == 10) { suctionSet(true);  Serial.println(F("ok")); }
  else if (type == 'M' && code == 11) { suctionSet(false); Serial.println(F("ok")); }
  else if (type == 'M' && code == 17) { setMotors(true);  Serial.println(F("ok")); }
  else if (type == 'M' && (code == 18 || code == 84)) {
    setMotors(false);
    homedX = false; homedY = false;      // position is lost when motors are released
    Serial.println(F("ok"));
  }
  else if (type == 'M' && code == 114) { reportPosition(); Serial.println(F("ok")); }
  else if (type == 'M' && code == 115) { Serial.println(F("XY-PLOTTER fw 4")); Serial.println(F("ok")); }
  else if (type == 'M' && code == 119) { reportEndstops(); Serial.println(F("ok")); }
  else {
    Serial.println(F("error: unsupported command"));
  }
}

void loop() {
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '!') continue;                       // stray abort when idle: nothing to abort
    if (c == '\n' || c == '\r') {
      if (lineOverflow) {
        Serial.println(F("error: line too long"));
        lineOverflow = false;
        lineLen = 0;
      } else if (lineLen > 0) {
        lineBuf[lineLen] = 0;
        processLine(lineBuf);
        lineLen = 0;
      }
    } else if (lineLen < BUF_LEN - 1) {
      lineBuf[lineLen++] = c;
    } else {
      lineOverflow = true;
    }
  }
}