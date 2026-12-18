# Drift

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Android 8.0+](https://img.shields.io/badge/android-8.0%2B-green.svg)](#build-from-source)

Drift is an ambient soundscape mixer for sleep and focus. Layer nature
recordings and deep-space textures, set each to taste, and let the sleep
timer fade things out. It keeps playing with the screen off, as a proper
background media app should.

Drift is a native Android app — Kotlin, Jetpack Compose, and Media3, plus its
own lightweight mixer for the built-in sounds. It was
rebuilt from an earlier Capacitor/WebView version specifically to fix
screen-off playback, which a WebView cannot do reliably.

## Design

The interface borrows from cockpit instrument panels: phosphor green on
near-black, a monospace face, segmented meters, and a status display for the
mix and the sleep timer. Built for the hours when most things have gone quiet.
State is never signalled by colour alone (border, text, and motion all carry
it) so the UI stays legible for colourblind users.

## Sounds

Recorded layers (shipping):

Rain, Brook, Fireplace, Wind, Thunder, Crickets, Thruster, Interstellar
Plasma (Voyager 1), Mars Wind (InSight lander), Space Whale, Life Support.

Forest, Warp, and Radio Chatter were synthesised layers in an earlier version
and are on hold until they either return as recordings or a synthesis engine
lands. Full attribution is in [CREDITS.md](CREDITS.md).

## Features

- Mix any number of recorded layers at independent volumes. Each sound
  remembers its last volume; dragging a volume meter switches a sound on.
- Import your own audio as extra layers (copied into the app, never uploaded),
  optionally auto-split into crossfading segments, with a per-sound loudness
  trim and random breaks. Found a great free recording? The in-app *Suggest*
  link opens a GitHub issue form for adding it to the built-in sounds.
- Each layer crossfades between segments so it never audibly loops.
- Random breaks: Thunder, Thruster, Space Whale and your imported sounds can
  play continuously or with randomised silent gaps between clips
  (BUSY / NORM / RARE).
- Mute the whole mix without tearing it down; Stop All clears it.
- Built-in presets plus save/recall/delete of your own mixes.
- Sleep timer (15 / 30 / 60 / 90 minutes) that fades out at zero and keeps
  counting with the screen off.
- Three-band tone control (bass / mid / treble) with vertical faders; phone
  speaker, external speakers and headphones each keep their own curve.
- Background playback with lock-screen and notification media controls.
- Live theme switching (Phosphor / Amber / Ice / Mono, plus the light
  Daylight theme), automatic light/dark switching (follow the system or a
  schedule), and per-effect motion toggles.
- Fully offline. No network access — the `INTERNET` permission is not declared.
- Open source under the MIT licence. Recordings are CC0 or public domain, full
  attribution in [CREDITS.md](CREDITS.md).

## Battery

Sounds are decoded once and kept as raw audio in the app's cache, then mixed
into a single audio stream on one thread, so nothing has to decode MP3 all
night. Long imported files that don't fit the cache are decoded in chunks as
they play, still on that one stream.

Trade-offs:

- The first time a sound plays after installing or updating Drift (or after
  Android clears the app's cache) it takes about a second to start, while it
  is decoded.
- The decoded audio takes up to about 70 MB of cache storage for the built-in
  sounds, plus up to 150 MB for imported ones, depending on which sounds you
  use. It shows under the app's cache in Android's storage
  settings and is safe to clear; it is rebuilt when needed.

## Screenshots

<p align="center">
  <img src="docs/screenshots/drift-main.png" alt="Active mix with true mute engaged" width="250"/>
  <img src="docs/screenshots/drift-layers.png" alt="Layer detail readout and output modes" width="250"/>
  <img src="docs/screenshots/drift-presets.png" alt="Presets and save-mix dialog" width="250"/>
</p>

## Install

Drift is published on [F-Droid](https://f-droid.org/packages/io.github.probably_oxy.drift/)
under the package `io.github.probably_oxy.drift`. You can also build from
source using the instructions below.

## Build from source

### Requirements

- Android Studio (Narwhal or newer) with the bundled JDK (21)
- Android SDK: `compileSdk 37`, `minSdk 26` (Android 8.0), `targetSdk 36`

No Node, npm, or Capacitor — this is a plain Gradle Android project.

### Build steps

```bash
git clone https://github.com/probably-oxy/drift-audio.git
cd drift-audio/app
./gradlew assembleDebug          # APK in app/build/outputs/apk/debug/
```

Or open the `app/` folder in Android Studio and run on a connected device or
emulator. Tested on a OnePlus CPH2653 running Android 16.

## Project structure

```
drift-audio/
├── app/                  The native Android project (Gradle root)
│   └── app/src/main/
│       ├── java/io/github/probably_oxy/drift/
│       │   ├── audio/    SoundSource, mixer engine, MediaSessionService
│       │   ├── data/     Catalogue, presets, settings
│       │   └── ui/       Compose screens, cockpit components, theme
│       ├── res/raw/      Bundled audio segments the app plays
│       └── assets/       Bundled font licences (OFL)
├── docs/                 Screenshots
├── tools/                Development tools (not shipped with the app)
├── fastlane/             F-Droid listing metadata
├── LICENSE
└── CREDITS.md            Audio and typeface attribution
```

All audio is bundled in `res/raw` — no CDN, no external dependencies at runtime.

## Development tools

The `tools/` directory holds the ffmpeg audio-processing pipeline
(`process_audio.sh`) that turns raw source recordings into the app's segments.
It does not ship with the app. See [tools/TOOLS_README.md](tools/TOOLS_README.md).

## Privacy

Drift does not collect, transmit, or store any personal data. It does not
connect to the network. There are no ads, no analytics, no crash reporting,
and no account system. The `INTERNET` permission is not declared in the
manifest; the only permissions are the standard media-app set
(`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`,
`POST_NOTIFICATIONS`, `WAKE_LOCK`).

## Licence

Source code is under the [MIT licence](LICENSE).

Audio recordings and the bundled typefaces are under their own licences:

- Recordings: CC0 and public-domain government works. Full attribution in
  [CREDITS.md](CREDITS.md).
- JetBrains Mono and Share Tech Mono: SIL Open Font License 1.1 (the full text
  ships in the app under `assets/`).

## Credits

See [CREDITS.md](CREDITS.md) for audio and typeface attribution. In-app credits
(generated from the live catalogue) are available from the menu.
