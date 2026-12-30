# GMaps Nav HUD — Android Companion Bridge

Companion Android app for **GMaps Nav HUD** on **RayNeo iO / AR Glasses** (available on RayNeo Park).

It reads active **Google Maps** and **Android Auto** turn-by-turn navigation notifications locally on your phone and streams them over `127.0.0.1` loopback to the RayNeo glasses app.

## Features
- **Works with Phone & Android Auto:** Captures live turn maneuvers, distance to turn, street names, lane guidance, remaining time/distance, and ETA.
- **Automatic Travel Mode Detection:** Detects Driving, Cycling, and Walking routes automatically.
- **Live GPS Speedometer:** Supports automatic US (`mph`) vs. international (`km/h`) unit detection, or manual override.
- **Optional Speed Limits (Beta):** Off by default; optionally queries OpenStreetMap Overpass for posted `maxspeed` tags with a configurable over-limit alert margin (`+0` to `+10`).
- **4-Step Setup Wizard:** Guides you through Notification Access, Location, Unrestricted Battery, and Google Maps notification checks.
- **Privacy-First & Zero-Config:** Runs locally on `127.0.0.1:18765` with no accounts, no cloud servers, and no tracking. Optional auth token and TLS (`wss://`) are available under `☰ → Advanced Connection`.

## Installation
1. Download the latest `GMapsNavBridge-*-release.apk` from the **Releases** page and install it on your Android phone (Android 11 / API 30+).
2. Open **GMaps Nav HUD** on your phone and complete the 4-step **Setup Wizard**.
3. Install **GMaps Nav HUD** on your RayNeo glasses from **RayNeo Park** and launch it.
4. Start a route in Google Maps (on phone or Android Auto) — directions appear automatically on your glasses.

## Building from Source
Requirements: Android Studio / JDK 17, Android SDK 35.

```bash
# Run unit tests & build debug APK
./gradlew test assembleDebug

# Build signed release APK (Windows PowerShell)
./build-release-apk.ps1
```

## Privacy
- Navigation notifications and GPS speed are processed locally on your device and sent only to your RayNeo glasses over `127.0.0.1`.
- If you explicitly enable **Show Speed Limits (Beta)**, anonymized GPS coordinates are periodically sent to `overpass-api.de` solely to look up posted road speed limits.
- No personal data, accounts, analytics, or location history are collected or stored.

## License
MIT © 2026 Peter Chen — see [LICENSE](LICENSE).
