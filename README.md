# IronFocus Apex v3.0 (Hardened On-Device ML Habit Blocker)

## What Was Fixed & Hardened in v3.0
1. **Multi-Window / Split-Screen & Pop-Up Bypass Closed:** Scans ALL visible `TYPE_APPLICATION` windows (`AccessibilityService.getWindows()`), not just `rootInActiveWindow`, blocking both split-screen distracting apps and split-screen Settings tampering.
2. **System Clock / Date-Change Bypass Closed:** Cooldowns and Nuclear Sprints run on monotonic `SystemClock.elapsedRealtime()` + boot counter. Manual clock jumps (>3m drift) trigger a 30-minute strict penalty lockout.
3. **Browser Loophole Closed:** Reads only the URL bar across Chrome, Brave, Edge, Firefox, Opera, Samsung Internet, DuckDuckGo, Kiwi, and Vivaldi to block `instagram.com`, `youtube.com/shorts`, `x.com`, `reddit.com`, `tiktok.com`, etc.
4. **Device Admin + Optional ADB Device Owner (DPC):** Standard Device Admin greys out Uninstall; optional one-time ADB elevation unlocks OS-kernel `DISALLOW_SAFE_BOOT`, `DISALLOW_CONFIG_DATE_TIME`, `DISALLOW_ADD_USER`, and `setPackagesSuspended`.
5. **Discounted Non-Stationary LinUCB + Counter-Habituation + Craving Cascade Detector:** Forgetting factor (`gamma = 0.97`) + consecutive-failure penalties adapt automatically if your brain habituates to a cognitive intervention.
6. **Nuclear Deep-Focus Sprint (Allowlist Mode) + Productive Replacement Auto-Launch:** Locks every non-essential app on the phone for 30/60/90m, and auto-launches your chosen constructive app when you quit a distraction.
7. **Zero Internet Permission:** `INTERNET` is omitted from `AndroidManifest.xml`, so Android's kernel sandbox blocks all network sockets.

## Build via GitHub Actions
1. Unzip `IronFocus-Apex-v3.0.zip`.
2. Create a private GitHub repository and upload the contents *inside* `IronFocus-Apex-v3/` directly to the repo root (confirm `.github/workflows/build-apk.yml` is uploaded).
3. Open **Actions** -> download `IronFocus-Apex-v3.0-debug-apk` -> unzip -> install `app-debug.apk`.
