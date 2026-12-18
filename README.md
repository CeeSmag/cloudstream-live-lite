# cloudstreamlit

Lightweight Android **Live TV** player for **Android Phones, Tablets, and Android TV**, built for minimal APK size (~7 MB), low RAM usage (~125 MB during HD playback), and fast hardware-accelerated HLS streaming.

## Features

- **Deep Obsidian Live TV Guide UI**
  - **Android TV & Tablets:** 3-column Live Guide (`GROUPS` · `CHANNELS` + inline search · `ChannelPanel` with `● LIVE` badge, details, **Watch**, and **Favourite**).
  - **Android Phones:** Portrait Live Guide with horizontal category chips, instant cross-group search, numbered channel rows, and **1-tap instant auto-play**.
- **Full Android TV Remote (D-Pad) Support**
  - Predictable `↑ ↓ ← →` navigation across **Nav Rail ↔ Groups ↔ Channels ↔ Watch / Favourite** and **Search**.
  - Opens directly focused on Channel `01`; press **OK / Enter** to start watching immediately.
- **Hardware Live Playback & In-Player Controls**
  - Auto-plays live streams immediately via hardware `MediaCodec` (AndroidX Media3 / ExoPlayer) with low-RAM live buffering.
  - `● LIVE` badge, `CH −` / `CH +` (`PageUp`/`PageDown`) channel zapping with HUD toast, source picker, aspect-ratio resize, and a slide-over **Channels** overlay (`Channels` button or `C` / `Menu`).
- **Pre-configured Repository & Built-In Updater**
  - English UI with only two tabs: **Home** and **Settings (Extensions)**.
  - Pre-configured for [Arabic Live TV](https://github.com/ashtar300/cloudstream-arabic-live).
  - Automatically checks GitHub Releases on app entry and includes a manual **Check for Update** option in **Settings**.

## Installation

1. Download the latest `cloudstreamlit-v*.apk` from [Releases](https://github.com/CeeSmag/cloudstream-live-lite/releases).
2. Install on Android 6.0+ (`arm64-v8a` / `armeabi-v7a`, Android Phone/Tablet or Android TV).
3. Open **Settings** → **Arabic Live TV** to install the Live TV extension.

## Building from Source

Requirements: **JDK 17** and **Android SDK** (`compileSdk 37`, `minSdk 23`).

```bash
./gradlew :app:assembleRelease --no-build-cache --no-configuration-cache
```

For production release signing, create a gitignored `keystore.properties` in the project root:

```properties
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

## License

Licensed under the [GNU General Public License v3.0](LICENSE). Based on the CloudStream Android project (GPL-3.0) with a Live TV Guide inspired by `cloudstream-rs`.
