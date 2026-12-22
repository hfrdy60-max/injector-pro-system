# INJECTOR PRO — DRIVE GAME (Unity)

Standalone Android 3D driving game prototype, kept separate from the existing Kotlin app.

## Target
- Unity 2022.3 LTS, Android, Built-in Render Pipeline (mobile-friendly baseline).
- Portrait-independent landscape gameplay; target 60 FPS on mid-range Android.
- Procedural prototype city/road/car so the project opens without paid assets.
- Independent Wi-Fi link to ESP32 at `http://192.168.4.1`.

## Open
1. Install Unity Hub and Unity **2022.3 LTS** with Android Build Support (SDK/NDK + OpenJDK).
2. Open this `DriveGameUnity` folder as a Unity project.
3. Create an empty scene named `DriveGame` (or use any empty scene).
4. Add an empty GameObject named `DriveGameBootstrap` and attach `Assets/Scripts/DriveGameBootstrap.cs`.
5. Press Play. The bootstrap creates a procedural 3D street, a drivable car, camera and touch HUD at runtime.
6. For Android, set Player Settings → Active Input Handling to **Input Manager (Old)** or **Both**, orientation to **Landscape**.

## Controls
- Right pedal: accelerator
- Left pedal: brake
- Clutch pedal: clutch
- Left/right: steering
- Gear +/-: manual 1–5 and reverse
- Handbrake: rear-wheel handbrake

The current vehicle is a procedural placeholder model with WheelCollider physics. Replace its generated mesh with a licensed optimized car asset for production-quality visuals. The city is also procedural blockout geometry; it is a playable foundation, not a finished CarX Street-scale art package.

## ESP32 connection and 100 ms live update
1. Connect the phone's Wi-Fi to the ESP32 AP `INJECTOR-PRO`.
2. In game, open the device panel and enter the ESP32 AP password shown on the device.
3. Tap **Pair**. The client calls `POST /api/pair`, stores the session token in memory, and sends heartbeat every 1 second.
4. The hardware-output switch is OFF by default. Keep it OFF for initial gameplay testing.
5. Only after the injector rig is secured, fluid-safe, correctly fused, and protected by a physical emergency stop, enable hardware output and tap **Start device**.
6. While driving, the game sends `POST /api/live` at **100 ms (10 Hz)** with `rpm`, `pulse_us`, `pump_pwm`, and `mask`. Requests are sequential (no overlapping HTTP calls). Heartbeat remains 1 second; it is intentionally separate from the 10 Hz control stream.
7. Stop the device before disconnecting or leaving the game.

## Safety and protocol notes
- The game does not bypass firmware interlocks. The ESP32 must pass its own resistance test and output checks.
- The ESP32 firmware's `/api/live` endpoint accepts updates only while a valid smart/manual injector stage is active and only for injectors in its resistance pass mask.
- The game starts a 900-second manual session when hardware output is explicitly enabled. Stop is sent on disconnect/application pause.
- Pump command defaults to 0%; do not use the game as a substitute for the device's pump calibration or emergency stop.
- Initial use should be performed with the 12 V power stage disconnected or with safe LED-only loads.

## Current milestone
M0: standalone Unity project scaffold, procedural low-poly city/car, mobile controls, basic vehicle dynamics, and authenticated ESP32 Wi-Fi client. No signed APK is included yet; Unity Android build requires a local Unity installation and Android modules.
