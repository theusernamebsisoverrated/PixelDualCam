# PixelDualCam

Concurrent dual-camera (front + rear Picture-in-Picture) Android camera app built for Google Pixel using Kotlin, Jetpack Compose, CameraX 1.6.2, and an OpenGL ES 3.0 SDF compositor.

## Key Capabilities
- **Concurrent Dual-Camera PiP (Photo & Video):** Simultaneous front and rear streaming blended in real time via OpenGL ES 3.0.
- **Independent Controls:** Adjust rear and selfie zoom independently, drag PiP placement live (even mid-recording), swap main/selfie roles, and resize dynamically.
- **Custom Selfie Shapes & Outlines:** Circle, Rounded Card, Vertical Pill, Square, and 50/50 Vertical Split with adjustable border thickness and 6 color presets.
- **Modern Camera Essentials:** Tap-to-focus, exposure bias slider (EV), Flash/Torch cycling, 3s/10s countdown timer, rule-of-thirds grid, and native single-lens high-resolution capture.
- **Zero-Config Google Photos Auto-Upload:** Commits all captures to `DCIM/Camera` via Android Scoped Storage `MediaStore`, triggering Google Pixel's native Google Photos Backup & Sync automatically without OAuth or API keys.

## Build & Install APK in 3 Minutes (No Android Studio Needed)
1. Create a new private repository on GitHub.
2. Unzip `PixelDualCam.zip` and upload all files (including `.github/workflows/build-apk.yml`) to the repository.
3. Open the **Actions** tab on GitHub and click **Build PixelDualCam APK** (runs automatically on push, or click **Run workflow**).
4. Once complete (~2 minutes), download the **PixelDualCam-APK** artifact on your Google Pixel, unzip it, and tap `PixelDualCam.apk` to install (allow "Install unknown apps" for your browser/Files app).

## Local Build (Optional)
Open the folder in Android Studio and click **Run** with your Pixel connected via USB debugging.
