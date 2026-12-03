# TapoATV — a light Android TV and Windows viewer for Tapo cameras

A small, fast app that shows TP-Link Tapo cameras on your home network, plays the recordings kept on a Tapo
**H500 HomeBase**, and controls pan/tilt. It was made because the official Tapo app is too heavy for cheap TV boxes.
There is an **Android TV** app and a **Windows** app; both share the same protocol code.
Everything is **local**: the apps talk straight to the cameras and the hub on your LAN, with no cloud calls.

> Not affiliated with, endorsed by or supported by TP-Link. "Tapo" is a TP-Link trademark, used here only to say what
> the app works with.

## Features (TV and Windows)
**Live view**
- **Grid of 4 cameras**, sorted by name, with short tags (C1, C2, …). More than 4 on the TV = **dashboards** (pages of 4).
- **Full screen in HD with camera sound**; arrow keys = **pan / tilt**.
- **Digital zoom** up to 4× on a big camera or a recording (the cameras have no zoom lens), and move around the zoomed
  picture. A screenshot taken while zoomed saves the zoomed part.
- Stays close to live: if Wi-Fi hiccups, the picture catches up by itself instead of falling further behind.
- **Battery / solar cameras** (C400–C660 family) sleep in the grid to save their battery and wake when opened or on
  their event. The tile explains it, but only while the app can actually reach the camera.
- Battery cameras show their **charge** next to their tag (e.g. "96%"; green with a bolt while charging, amber when low), also in full screen.

**Warnings on the tile**
- **Flashing yellow frame**: the picture froze or jerked (it reconnects by itself; repeated freezes = a hint to reboot).
- **Red frame + event card**: the HomeBase detected something (person, vehicle, pet, motion, line crossing, tampering).
  Events never take over the screen; you decide what to open.
- **Crossed-out camera**: "not found" (never reached) or "disconnected" (lost), with a retry going on.

**Recordings (H500 HomeBase)**
- Right-hand panel: pick a day, thumbnails, event icons, newest/oldest first, "Last watched" badge (forgotten after 10 min).
- Play / pause, ½× and ¼× slow motion, zoom. Double OK = the newest recording at once.
- TV: save a recording to the box as MP4.

**Dock** (hold OK / right-click on a big camera)
- Shows **your 4 favourite buttons + More**. More lists every button; hold OK (or right-click) on one to put it in the
  dock or take it out. Favourites are kept per device.
- Buttons: **Screenshot**, **Record** (to the box / PC), **Zoom**, **Quality**, camera **Mic** on/off, **Positions**
  (pan/tilt presets stored on the camera: go to, create, rename, re-aim, delete), **Saved** (your screenshots and videos:
  view, play, delete), **Reboot** the camera (asks first).
- **Quality** sets the camera's own HD resolution (e.g. 720p / 1080p / 1440p / 3K on a C530WS). This changes the camera
  itself, so the HomeBase records at that quality too. The C660 refuses this from outside the Tapo app.

**Between devices**
- The TV and the PC share some settings (sort order, last watched) and events over the home network, signed with your
  password hash. The hash itself never travels.

## TV remote keys
| Where | Key | Does |
|---|---|---|
| Grid | arrows / OK | choose / camera full screen (double OK = newest recording) |
| Full screen | arrows | pan / tilt (when zoomed: move the picture) |
| Full screen | OK / hold OK | recordings panel / dock |
| Zoomed | OK / BACK | zoom more (2×, 3×, 4×, off) / zoom off |
| Recording | OK / ◀ / ▶ / ▲ / ▼ | pause-play / slower / normal / recordings / zoom |
| Anywhere | BACK | one step back · MENU = password + rescan |

## Windows keys and mouse
Double-click a tile = full screen · Esc = back · F11 = full screen without a title bar · arrows = pan / tilt ·
Enter or click = recordings · hold Enter or right-click = dock · **mouse wheel = zoom at the pointer**, drag = move the
zoomed picture, + / − = zoom, Esc = zoom off.

## Requirements
- **TV**: an Android TV box on **Android 9+** (minSdk 28). Built and tested on an Amlogic box running Android 10.
- **Windows**: 64-bit Windows; FFmpeg is packed inside the app, nothing else to install.
- Tapo cameras on the same network. In the Tapo phone app: **Me → Tapo Lab → Third-Party Compatibility = ON**
  (newer firmware refuses local logins without it).
- Your **Tapo account (cloud) password**. The app asks once and stores only its MD5/SHA-256 hashes, never the password.
- Optional: a Tapo **H500 HomeBase** for recordings and events (the cameras need no SD card).
- Battery cameras: they must be on your Wi-Fi (Tapo app: Wi-Fi backup off) and awake enough to answer
  (C660: Working mode = High performance).

Tested with 2× C530WS (fw 1.4.1), a C660 and an H500 (fw 1.3.20). Other models may work; firmware that only offers the
newest login (TPAP, error −40211) is not supported yet.

## Build
JDK 17+ (built with 21):
```
./gradlew test assembleDebug                      # TV app
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew :desktop:run                            # Windows app, from source
./gradlew :desktop:createDistributable            # Windows app folder with TapoATV.exe
```
Modules: `core` (shared protocol code), `app` (Android TV), `desktop` (Windows, Compose Desktop + JavaCV/FFmpeg).
Gradle 8.10 · AGP 8.7 · Kotlin 2.0 · Media3 (ExoPlayer) 1.4 · Compose Desktop 1.7.

## How it works (short)
- **Video**: port 8800, digest login, AES-encrypted MPEG-TS parts (like go2rtc's `tapo://`). TV: ExoPlayer (Tapo H.264
  has no AUD units, so the TS extractor runs with `FLAG_DETECT_ACCESS_UNITS`). Windows: FFmpeg with a tiny probe.
  The G.711 A-law sound (stream type 0x90) has its own small reader on both.
- **Control**: port 443, the same secure-passthrough API pytapo uses (PTZ, presets, microphone, reboot, device info,
  video quality). Reading video quality works through `multipleRequest`; *setting* the resolution only worked as a
  direct `{"method":"set","video":{"main":{"resolution":…}}}` request (C530WS).
- **Recordings**: the H500 lists its cameras via `getGeneralDeviceList`, clips via `searchVideoWithUTC`, events via
  `searchDetectionList`, and streams a clip with `type=download` on 8800. The hub allows one media session at a time,
  and one login per device.

`tools/` holds the Python probe scripts used to work the protocol out (they ask for the password; nothing is stored).

## Thanks
Protocol knowledge from [pytapo](https://github.com/JurajNyiri/pytapo), [go2rtc](https://github.com/AlexxIT/go2rtc),
[tapo-h500-local-recordings](https://github.com/Sujeom/tapo-h500-local-recordings) and the
[tapo](https://github.com/mihai-dinculescu/tapo) Rust crate.

## Licence
[MIT](LICENSE)
