# PixelDualCam

Concurrent dual-camera (front + rear Picture-in-Picture & Split-Screen) Android camera app built for Google Pixel using Kotlin, Jetpack Compose, CameraX 1.4.2, and an OpenGL ES 3.0 SDF compositor.

## Key Capabilities
- **Concurrent Dual-Camera PiP & Split-Screen (Photo & Video):** Simultaneous front and rear streaming blended in real time via OpenGL ES 3.0 with matrix-invariant orientation and mirroring sync across both lenses.
- **WYSIWYG Aspect Ratios & Exact Proportions:** Switch seamlessly between `3:4`, `9:16`, and `FULL` viewfinders with high-resolution offscreen FBO still capture and aspect-matched H.264 video recording. Every PiP shape (`Circle`, `Card 3:4`, `Pill`, `Square`, `Top/Bot Split`, `Side Split`) renders with true 1:1 native pixel proportions and subtle drop shadows.
- **Independent Controls & Flagship Gestures:** Adjust main and selfie zoom independently (including `0.5x` ultrawide when supported), pinch directly on the PiP to resize, drag PiP smoothly anywhere inside the frame (even mid-recording), double-tap to swap lenses, and tap either view for lens-aware autofocus & metering.
- **Modern Camera Essentials:** Physical orientation tracking for upright landscape/portrait captures, Selfie Mirror / True View toggle, Pause/Resume video recording, mid-recording still snapshot, Mic mute toggle, hardware Volume button shutter, exposure bias (EV), Flash/Torch cycling, 3s/10s countdown timer, rule-of-thirds grid, and live gallery thumbnail preview.
- **Zero-Config Google Photos Auto-Upload:** Commits all captures to `DCIM/Camera` via Android Scoped Storage `MediaStore`, triggering Google Pixel's native Google Photos Backup & Sync automatically without OAuth or API keys.

## Build & Install APK via GitHub Actions
1. Push your changes to the `main` or `master` branch on GitHub.
2. Open the **Actions** tab on GitHub and click **Build PixelDualCam APK** (runs automatically on push, or click **Run workflow**).
3. Download the **PixelDualCam-APK** artifact on your Google Pixel, unzip it, and tap `PixelDualCam.apk` to install.

## Local Build (Optional)
Open the folder in Android Studio and click **Run** with your Pixel connected via USB debugging.
