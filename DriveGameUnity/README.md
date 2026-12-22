# INJECTOR PRO — DRIVE GAME (Unity)

Standalone Android 3D driving game prototype, kept separate from the existing Kotlin app.

## Target
- Unity 2022.3 LTS, Android, Built-in Render Pipeline (mobile-friendly baseline).
- Landscape gameplay; target 60 FPS on mid-range Android.
- Procedural prototype city/road/car so the project opens without paid assets.
- Independent Wi-Fi link to ESP32 at `http://192.168.4.1`.

## Open
1. Install Unity Hub and Unity **2022.3 LTS** with Android Build Support (SDK/NDK + OpenJDK).
2. Open this `DriveGameUnity` folder as a Unity project.
3. Wait for Unity to import the project, then use **INJECTOR PRO → Create Drive Game Scene** from the top menu.
4. Press Play. The generated scene creates a procedural 3D street, drivable car, camera and touch HUD at runtime.
5. For Android, set Player Settings → Active Input Handling to **Input Manager (Old)** or **Both**, orientation to **Landscape**. The scene-builder menu adds the scene to Build Settings automatically.

## Controls
- Right pedal: accelerator
- Left pedal: brake
- Clutch pedal: clutch (hold it while shifting)
- Left/right: steering
- Gear +/-: manual 1–5 and reverse
- Handbrake: rear-wheel handbrake

The current vehicle is a procedural placeholder model with WheelCollider physics. Replace its generated mesh with a licensed optimized car asset for production-quality visuals. The city is also procedural blockout geometry; this is the first playable 3D foundation, not a finished CarX Street-scale art package.

## ESP32 connection and 100 ms live update
1. On the device, enter phone mode (hold OK for 10 seconds).
2. In Android Wi-Fi settings, join `INJECTOR-PRO` using the password shown on the device.
3. Return to the game and tap **PAIR ESP32**. The client calls `POST /api/pair`, keeps the session token in memory, and sends heartbeat every 1 second.
4. The hardware-output switch is OFF by default. Keep it OFF for initial gameplay testing.
5. Only after the injector rig is secured, fluid-safe, correctly fused, and protected by a physical emergency stop, enable hardware output and tap **START DEVICE**.
6. While driving, the game schedules `POST /api/live` at a **100 ms target cadence (10 Hz)** with `rpm`, `pulse_us`, `pump_pwm`, and `mask`. Requests do not overlap; slow responses reduce the achieved rate rather than creating a request backlog. Heartbeat remains 1 second.
7. Tap **STOP DEVICE** before disconnecting or leaving the game.

## Safety and protocol notes
- The game does not bypass firmware interlocks. The ESP32 must pass its own resistance test and output checks.
- The ESP32 firmware's `/api/live` endpoint accepts updates only while a valid smart/manual injector stage is active and only for injectors in its resistance pass mask.
- The game starts a 900-second manual session when hardware output is explicitly enabled. The ESP32 heartbeat timeout remains the fallback if the phone disappears.
- Pump command defaults to 0%; do not use the game as a substitute for pump calibration or a physical emergency stop.
- Initial use should be performed with the 12 V power stage disconnected or with safe LED-only loads.
- Android cleartext HTTP access is enabled only so the game can communicate with the ESP32's local Wi-Fi API.

## Current milestone
M0: standalone Unity project scaffold, procedural low-poly city/car, mobile controls, basic vehicle dynamics, and authenticated ESP32 Wi-Fi client. No signed APK is included yet; Unity Android build requires a local Unity installation and Android modules.


## One-time cloud build requirement (Unity Personal license)
GitHub Actions cannot activate a Unity Editor without a Unity license file. The first cloud build stops before compilation if the repository secret is absent.

To enable APK builds:
1. On a supported Windows 10/11, macOS, or Linux computer, install Unity Hub and Unity Editor **2022.3.62f1** with Android Build Support.
2. Activate a free **Unity Personal** license in Unity Hub.
3. Create/export the Unity license file for CI following the GameCI activation guide: https://game.ci/docs/github/activation
4. In GitHub open **Settings → Secrets and variables → Actions → New repository secret**.
5. Set the secret name exactly to `UNITY_LICENSE` and paste the complete license-file contents as its value. Do not send the license file or its contents in chat.
6. Open **Actions → Drive Game Android APK → Run workflow** on branch `drive-game-unity`.
7. When the run succeeds, download the `INJECTOR-PRO-DRIVE-GAME-APK` artifact and install the APK on Android.

Unity 2022.3 does not support Windows 7. A Windows 7-only PC cannot activate/build this Unity project locally; use a supported computer for the one-time license activation or choose a different engine/toolchain.
