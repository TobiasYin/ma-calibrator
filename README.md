# MA Calibrator

> **English** | [简体中文](README.zh-CN.md)

[![Build & Test](https://github.com/TobiasYin/ma-calibrator/actions/workflows/ci.yml/badge.svg)](https://github.com/TobiasYin/ma-calibrator/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**An Android acoustic speaker delay calibrator for stock [Music Assistant](https://music-assistant.io/) (`2.11+`).**

If you synchronize multi-room audio across different speaker ecosystems — such as **AirPlay** (Apple TV, soundbars, HomePods), **Squeezelite** (Raspberry Pi / ESP / DIY smart speakers), and native **Sendspin** speakers — each device introduces its own DAC, wireless, or TV/AVR DSP latency. Aligning them by ear is tedious and imprecise.

**MA Calibrator** turns your Android phone into a sub-millisecond acoustic measurement probe: walk up to each speaker, let it capture 20 chirps, and write the calibrated delays straight back to your **unmodified Music Assistant server**.

---

## Key Highlights

- **Zero Server Modifications**: Talks exclusively to stock Music Assistant `2.11+` HTTP APIs (`/auth/login`, `sendspin/calibration/*`, and `config/players/*`). No Home Assistant dependency, no custom plugins, no companion PC script.
- **Immune to Network & Command Jitter**: Uses Music Assistant's single uninterrupted **1.000 s periodic 500–8000 Hz Hann-windowed log-sweep chirp** broadcast simultaneously over a hidden Sendspin virtual anchor. Switching speakers only toggles mute/volume — the audio clock never restarts.
- **Two Calibration Modes**:
  - **Full Group Mode**: Calibrates an entire set of speakers together from scratch.
  - **Follow Anchor Mode (Incremental)**: Already calibrated your group and just added a new speaker? Select only the **closest existing calibrated speaker** as `★ Anchor` (kept untouched) plus the new speaker(s). Only the new speaker(s) are updated to match the anchor's effective timing!
- **Automatic Cross-Protocol Write-Back**:
  - **Native Sendspin** speakers (`adjustable: true`): applies `sendspin_static_delay` (`0 .. 5000 ms`) via `sendspin/calibration/apply_measurements`.
  - **Bridged AirPlay & Squeezelite** speakers: Music Assistant's built-in calibration reports these as `manual` because their delay lives on the underlying protocol rather than the Sendspin bridge. MA Calibrator automatically discovers each speaker's exact `sync_adjust` key (`sync_adjust` or `<protocol_id>||protocol||sync_adjust`, `-500 .. +500 ms`), applies it after `stop_session`, and reads it back to verify!
- **Lab-Grade On-Device DSP**:
  - One continuous 48 kHz `AudioRecord` capture for the entire session, anchored to `CLOCK_MONOTONIC` via `AudioRecord.getTimestamp()` (survives buffer xruns).
  - 65,536-point Radix-2 FFT matched filter + **frequency-domain Hilbert envelope** (completely invariant to speaker polarity inversion).
  - 1-second overlapping window (`48000 + 2880` samples) so chirps straddling the 0 / 1000 ms boundary are never split.
  - Direct-path early-peak selection (avoids locking onto louder wall reflections in reverberant rooms) + parabolic subsample interpolation (`< 0.05 ms` synthetic accuracy).
  - Automatic outlier rejection (`> 12 ms` from circular median) + pooled linear regression compensating **phone-vs-server quartz crystal drift (ppm)** during multi-minute walks.
  - Largest-gap circular phase unwrapping across speakers (never folds across the 0 / 1000 ms wraparound).
- **Bilingual UI (English & 简体中文)**: Automatically matches your Android system language.
- **Tiny & Zero-Dependency**: Pure Android SDK Java (~66 KB APK), no Gradle or third-party dependencies, builds offline in ~2 seconds.

---

## How It Works

```text
┌───────────────────────────┐       1 Hz synced chirp stream (48 kHz PCM)
│  Music Assistant 2.11+    ├──────────┬──────────────────┬──────────────────┐
│  (Hidden Sendspin Anchor) │          ▼                  ▼                  ▼
└─────────────▲─────────────┘   [AirPlay Speaker]  [Squeezelite Speaker] [Sendspin Speaker]
              │                   (soloed 1 at a time via mute/volume)
   HTTP API:  │                                    │
   • solo     │                                    ▼  acoustic chirp (20x)
   • keepalive│                         ┌──────────────────────┐
   • apply    │                         │  Android Phone Mic   │
   • save     └─────────────────────────┤  48 kHz Continuous   │
     sync_adjust & static_delay         │  FFT Hilbert + Drift │
                                        └──────────────────────┘
```

### Supported Protocols & Sign Convention

Verified against Music Assistant `2.11.3`:

| Protocol | Calibration Path | Config Key Written | Range | Positive Value Effect |
| --- | --- | --- | --- | --- |
| **Native Sendspin** (`adjustable: true`) | Direct Sendspin | `sendspin_static_delay` | `0 .. 5000 ms` | Plays **earlier** (compensates slower hardware) |
| **AirPlay** (Apple TV, Soundbar, etc.) | Sendspin Bridge (`spb_*`) | `sync_adjust` | `-500 .. +500 ms` | Plays **earlier** |
| **Squeezelite** (Slimproto) | Sendspin Bridge (`spb_*`) | `sync_adjust` | `-500 .. +500 ms` | Plays **earlier** |
| **Fixed / Non-adjustable** | Direct Sendspin | Reported as manual | — | Used as reference anchor so writable speakers align to it |

---

## Requirements

- **Music Assistant Server `2.11.0+`** with the built-in **Sendspin** player provider enabled.
- **Android 8.0+ (API 26+)** phone with a working microphone, able to reach your Music Assistant URL (LAN HTTP or HTTPS reverse proxy).
- Speakers must be online, eligible for Sendspin calibration (`sendspin/calibration/eligible_players`), and **not muted / volume > 0**.

---

## Installation

### Option 1: Download Pre-built APK
Download the latest APK from [GitHub Releases](https://github.com/TobiasYin/ma-calibrator/releases) and install it on your Android phone.

### Option 2: Build from Source
Requires JDK 17+ (`javac`) and Android SDK command-line tools (`platforms/android-*` and `build-tools/*`).

```bash
git clone https://github.com/TobiasYin/ma-calibrator.git
cd ma-calibrator

# Run the 7 host-JVM DSP & delay-solver unit tests
./build.sh --test

# Compile and sign APK -> ./build/ma-calibrator-debug.apk
./build.sh

# Build and install directly to a connected Android device via ADB
./build.sh --install
```

*(If your ADB server runs on a custom port, set `ADB_PORT=5038 ./build.sh --install`.)*

---

## Step-by-Step Calibration Guide

1. **Sign In**:
   Enter your Music Assistant URL (e.g., `http://192.168.1.100:8095` or `https://music.example.com`) and sign in with an **administrator** account (required by Music Assistant's `config.players.write` scope), or paste a Long-Lived Access Token generated in Music Assistant **Settings → Profile**.
2. **Select Mode & Speakers**:
   - **Full Group**: Check all speakers that play together in a sync group in one run.
   - **Follow Anchor**: Adding a new speaker to an already calibrated group? Tap **Follow Anchor**, tap **Clear**, check just **1 nearby already-calibrated speaker** (mark it `★ Anchor`) + your **new speaker(s)**. The anchor's saved delay will NOT be modified!
   - Ensure every selected speaker is unmuted and at a comfortable listening volume.
   - Choose chirps per speaker (**20** recommended; takes ~23 seconds per speaker including the 3-second settling window).
   - Tap **Start Calibration Session**. All selected speakers are muted and locked onto the 1 Hz calibration stream.
3. **Walk & Measure**:
   - Walk up to each speaker and hold your phone **20–40 cm** in front of the driver (keeping a similar distance across speakers; 34 cm of air = 1 ms).
   - Tap **Measure**. Only that speaker plays the 1 Hz sweep.
   - Watch the live matched-filter oscilloscope lock on (`● LOCKED`, high SNR). When 20 valid chirps are collected, the phone vibrates.
   - Repeat for every speaker in the session. If someone coughs or a door slams, tap **Re-measure** on that speaker.
   - Need to stop early? Tap **Abort** at any time to immediately restore every speaker's original volume, mute state, power, and group membership.
4. **Review & Apply**:
   - Tap **Review & Apply Delays** to inspect the measured intrinsic delay spread, compensated crystal clock drift (`ppm`), per-speaker jitter (`±ms`), and `before → after` target values.
   - Tap **Apply to Music Assistant & Restore Speakers**. The app writes all Sendspin `static_delay` and AirPlay/Squeezelite `sync_adjust` values, stops the session cleanly, and verifies the saved config via read-back.

---

## Troubleshooting & FAQ

- **Adding a new speaker without re-calibrating the whole house:**
  Use **Follow Anchor** mode! Pick just 1 nearby speaker that is already calibrated as `★ Anchor` and your new speaker(s). The solver accounts for whether the anchor is Sendspin (zeroed during the session) or AirPlay/Squeezelite (active during the session), keeps the anchor's delay untouched, and writes only the new speaker(s) to match the anchor's effective arrival time. *(Note: if the new speaker is a native Sendspin speaker that is inherently faster than the existing group's baseline, Sendspin `static_delay` cannot go negative — the app will warn you and offer a 1-tap switch to Full Group calibration.)*
- **A speaker is greyed out as "Muted / Vol 0":**
  Music Assistant refuses to start a calibration session with a silent speaker because it cannot verify the speaker would be audible when soloed. Unmute it and raise its volume in Music Assistant, then tap **Refresh**.
- **Low SNR / "Searching" instead of "Locked":**
  Move the phone closer (20–30 cm) to the speaker, raise speaker volume slightly, or reduce background noise (fans, TV).
- **The app crashed or lost Wi-Fi mid-session and my speakers are muted:**
  Music Assistant automatically ends idle calibration sessions and restores all speakers after 180 seconds. You can also reopen MA Calibrator — it detects active sessions and shows a **Stop Session & Restore Speakers** button right on the home screen.
- **Why does the app store `sync_adjust` after stopping the session?**
  In Music Assistant, `sync_adjust` has `requires_reload=True`, so saving it while a calibration session is still running would interrupt the active stream. MA Calibrator applies native Sendspin `static_delay` first, cleanly closes the session, and then writes and verifies each AirPlay/Squeezelite `sync_adjust`.

---

## Project Structure

```text
ma-calibrator/
├── AndroidManifest.xml
├── build.sh                          Portable zero-Gradle build & test script
├── LICENSE                           Apache License 2.0
├── NOTICE                            Music Assistant attribution notice
├── .github/workflows/ci.yml          CI: JVM unit tests + APK build artifact
├── res/
│   ├── drawable/ic_launcher.xml      Adaptive vector launcher icon
│   ├── values/strings.xml            English UI strings (default)
│   └── values-zh/strings.xml         Simplified Chinese UI strings
├── src/io/github/tobiasyin/macalibrator/
│   ├── ChirpDetector.java            65536-pt FFT matched filter + Hilbert envelope + direct-path peak picker
│   ├── DelayMath.java                Circular stats, clock-drift regression, unwrapping & unified delay solver
│   ├── AudioCaptureEngine.java       Continuous 48 kHz AudioRecord + CLOCK_MONOTONIC timestamping
│   ├── MaApiClient.java              Music Assistant 2.11+ HTTP JSON-RPC client
│   ├── WaveformView.java             Real-time matched-filter envelope oscilloscope
│   └── MainActivity.java             4-step dark-mode calibration workflow UI
└── test/
    └── CalibrationSelfTest.java      7 host-JVM DSP & solver verification tests
```

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE) — matching the license of [Music Assistant](https://github.com/music-assistant/server). See [NOTICE](NOTICE) for details.
