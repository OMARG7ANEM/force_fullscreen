# FullStage — Android Tablet Fullscreen Landscape Manager

**FullStage** forces portrait-locked and letterboxed apps to run full-screen in landscape on Android 12L–16 tablets **without breaking layouts or cutting off buttons**.

## How It Works
- **Hybrid Engine (Shizuku + Standard Overlay Fallback):**
  - **With Shizuku (no root, uses Wireless Debugging):** Applies Android 14+ native per-app aspect ratio overrides (`fullscreen`), enables `force_resizable_activities`, and applies safe per-app **UI Scale (DPI)** so tall portrait screens fit cleanly in landscape without overlapping or clipped buttons.
  - **Without Shizuku (Standard Fallback):** Uses an invisible `0×0` `SYSTEM_ALERT_WINDOW` orientation overlay to force landscape per app.
- **Per-App Profiles:** Choose exactly which apps to force, their orientation, aspect ratio, and DPI scale (`65%–115%`).
- **Floating Quick-Toggle Pill:** Drag-and-drop mini pill inside forced apps to **Pause/Resume** or adjust **DPI (`A-` / `A+`)** live in 5% steps if any screen looks cramped.
- **Quick Settings Tile & Auto-Restore:** Instantly restores your tablet's normal DPI and orientation when you leave a forced app, lock the screen, or tap the Quick Settings tile.

---

## Build the APK on GitHub (No Local Android SDK Needed)

1. Initialize Git and push this folder to a new GitHub repository:
   ```powershell
   git init
   git add .
   git commit -m "Initial FullStage tablet app"
   git branch -M main
   git remote add origin https://github.com/<YOUR_USERNAME>/<YOUR_REPO>.git
   git push -u origin main
   ```
2. Open your repository on GitHub and go to the **Actions** tab.
3. Click the **Build FullStage Android APK** workflow run (it starts automatically on push, or click **Run workflow**).
4. Once it finishes (~2 minutes), download **FullStage-debug-apk** from the **Artifacts** section, unzip it, and install `app-debug.apk` on your tablet.

---

## First-Time Setup on Your Tablet

1. Open **FullStage** and tap:
   - **Grant Overlay Permission** → Allow *Display over other apps*
   - **Enable App Monitor** → Turn on *FullStage App Monitor* in Accessibility settings
2. *(Recommended for best results on Android 13–16)* **Set up Shizuku (no root):**
   - Install **Shizuku** from Google Play or GitHub.
   - Enable **Developer Options → Wireless Debugging** on your tablet.
   - Pair and start Shizuku, then return to FullStage and tap **Shizuku: Tap to Authorize**.
3. Pick any portrait-locked app in the list, toggle it ON (or tap it to set DPI to `85%–90%` and tap **Save & Test**).
4. *(Optional)* Pull down Quick Settings → Edit tiles → add the **FullStage** tile for 1-tap pause/resume anywhere.
