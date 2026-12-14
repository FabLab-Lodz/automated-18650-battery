// hardware_config.h
#pragma once
#include <Arduino.h>

// ---- RAMPS 1.4 pins ----
#define X_STEP_PIN   54
#define X_DIR_PIN    55
#define X_ENABLE_PIN 38

#define Y_STEP_PIN   60
#define Y_DIR_PIN    61
#define Y_ENABLE_PIN 56

#define X_MIN_PIN     3    // X-min endstop header
#define Y_MIN_PIN    14    // Y-min endstop header

// Pneumatic valves on RAMPS MOSFET outputs:
//   8  = D8  heated bed (needs 12 V on the 11A power terminal)
//   10 = D10 hot-end    (powered from the 12V 5A terminal, the same as stepper motor drivers)
//   9  = D9  fan        (powered from the 12V 5A terminal)
#define HEAD_PIN      10    // valve of the cylinder that moves the head down/up
#define VACUUM_PIN   8    // valve that switches the suction on/off

// Timing (ms)


/* ---- Mechanics (adjust to your hardware) ----
static constexpr uint16_t   STEPS_PER_REV_X = 200;
static constexpr uint16_t   STEPS_PER_REV_Y = 200;
const int   MICROSTEPS_X    = 32;    // DRV8825: only MS3 jumper = 1/16
const int   MICROSTEPS_Y    = 32;    // DRV8825: only MS3 jumper = 1/16
const float BELT_PITCH_MM_X = 2.0;   // GT2
const float BELT_PITCH_MM_Y = 2.0;   // GT2
const int   PULLEY_TEETH_X  = 24;
const int   PULLEY_TEETH_Y  = 20; */

static constexpr uint16_t   STEPS_PER_REV_X = 200;
static constexpr uint16_t   STEPS_PER_REV_Y = 200;
const int   MICROSTEPS_Y    = 32;    // DRV8825: only MS3 jumper = 1/16
const int   MICROSTEPS_X    = 32;    // DRV8825: only MS3 jumper = 1/16
const float BELT_PITCH_MM_Y = 2.0;   // GT3
const float BELT_PITCH_MM_X = 3.0;   // GT2
const float   PULLEY_TEETH_X  = 7.6; // 18T to 64T gear ratio
const float   PULLEY_TEETH_Y  = 24;


// Flip these so that a NEGATIVE move goes toward the endstop
const bool INVERT_X = true;
const bool INVERT_Y = false;

// ---- Endstops ----
// Normally-open switch between signal and GND with pull-up: LOW when pressed.
// For a normally-closed switch (or a module that outputs HIGH when pressed) use HIGH.
const int   ENDSTOP_TRIGGERED = LOW;
const float HOMING_FEED_FAST  = 1200.0;   // mm/min, first approach
const float HOMING_FEED_SLOW  = 150.0;    // mm/min, precise second approach
const float HOME_BACKOFF_MM   = 3.0;      // back-off distance between approaches
const float HOME_OFFSET_MM    = 2.0;      // distance from switch trigger point to X0/Y0
const float HOME_EXTRA_MM     = 10.0;     // search distance beyond the work area
const bool  REQUIRE_HOMING    = true;     // true: refuse G0/G1 until both axes are homed

// ---- Head (pneumatic cylinder) and suction valves ----
const bool         HEAD_DOWN_ENERGIZED  = true;   // true: valve on = head down; false: valve on = head up
const bool         SUCTION_ENERGIZED_IS_ON = true; // true: valve on = suction on
const unsigned int HEAD_DOWN_MS    = 400;         // wait for the cylinder to extend
const unsigned int HEAD_UP_MS      = 400;         // wait for the cylinder to retract
const unsigned int SUCTION_ON_MS   = 400;         // wait for vacuum to build and grip the disc
const unsigned int SUCTION_OFF_MS  = 400;         // wait for the disc to let go

// ---- Work area: moves outside 0..MAX are rejected ----
// Must cover the whole grid AND the three pickup locations.
const bool  ENABLE_LIMITS = true;
const float MAX_X_MM = 600.0;
const float MAX_Y_MM = 1200.0;

// ---- Speed settings ----
const float DEFAULT_FEED_MM_MIN = 2500.0;   // drawing speed until an F word arrives
const float TRAVEL_FEED_MM_MIN  = 3000.0;   // G0 moves
const float MAX_FEED_MM_MIN     = 6000.0;
const unsigned long MIN_STEP_US   = 120;    // fastest allowed step interval
const unsigned long START_STEP_US = 1000;   // step interval at start/end of a move
const long          RAMP_STEPS    = 250;    // steps used to ramp up (speed up) and down (slow down)

// Arrays go in flash on AVR
// const char MSG_READY[] PROGMEM = "ready";

