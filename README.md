# Hearth

An Android app for a personal AI assistant that runs on **your own server**. One conversation that never ends, with memory, skills, automations and a hands-free voice mode. Kotlin, Jetpack Compose, Material 3. OLED black by default, one accent colour, light theme optional.

Hearth is only the client. The assistant itself is a `pi-host` daemon (the durable engine of pi-gui) that you run at home. The app talks to it over one WebSocket (`/ws`) with a bearer token. The protocol is in [`docs/backend/PROTOCOL.md`](docs/backend/PROTOCOL.md); the design is in [`docs/design/DESIGN.md`](docs/design/DESIGN.md).

| Chat | Brain | Settings |
|---|---|---|
| ![Chat](docs/screenshots/1.3/chat-dark.png) | ![Brain](docs/screenshots/1.3/brain-dark.png) | ![Settings](docs/screenshots/1.3/settings-dark.png) |
| ![Chat, light](docs/screenshots/1.3/chat-light.png) | ![Brain, light](docs/screenshots/1.3/brain-light.png) | ![Settings, light](docs/screenshots/1.3/settings-light.png) |

All screenshots use invented data and an example server name.

What is being worked on and what comes next: [Roadmap](ROADMAP.md).

## What it does

- **One conversation.** `/new` starts fresh, `/compact` shortens it. Photos can be attached.
- **Brain.** Memory, skills, automations and knowledge notes, stored on your server and editable in the app. The "Recent changes" list can undo a change.
- **Access.** Switches for what the agent may use (web, shell, Home Assistant). Risky commands ask you first, in the chat.
- **Live chat.** Hands-free: speak, it answers aloud. Speech to text comes from Hearth or any provider you added; text to speech from your own server (any OpenAI-style `/v1/audio` endpoint).
- **Updates.** The bottom of Settings checks the latest GitHub release when it opens, offers the update in place, checks the sha256, and hands the APK to Android's installer.

## Point it at your own server

1. Run a `pi-host` daemon you can reach from the phone (same network, VPN, or behind HTTPS).
2. Make a bearer token on that server.
3. Open Hearth. On first run it asks for the server address and the token. Use **Connect** to test before saving. The address is not compiled in and the token is stored encrypted with the Android Keystore.
4. Optional: Settings, Brain, Speech to text / Text to speech, for live chat.

The Brain screens and the Access page use the `/api/brain` endpoints of the same server. If your server does not offer them, chat still works.

Plain `http://` is allowed so that a home server on your LAN works. Prefer HTTPS when the token crosses anything you do not control.

## Build

You need JDK 17 and the Android SDK (platform 37.1, build-tools 37.0.0).

```sh
./gradlew testDebugUnitTest        # unit tests, no server needed (a fake pi-host is used)
./gradlew assembleDebug            # debug APK: app/build/outputs/apk/debug/
./gradlew assembleRelease          # minified, unsigned unless you give it a keystore
```

To sign a release build yourself, set these environment variables and run `assembleRelease`:

```sh
ANDROID_KEYSTORE_FILE=/path/to/your.jks
ANDROID_KEYSTORE_PASSWORD=...
ANDROID_KEY_ALIAS=...
ANDROID_KEY_PASSWORD=...
```

Never commit a keystore. `.gitignore` already blocks `*.jks`, `*.keystore` and `keystore.properties`.

Tests never touch a real server or model.

## Releases and the in-app updater

Pushing a tag such as `v1.3.0` runs `.github/workflows/release.yml`: it checks that the tag matches `versionName` in `app/build.gradle.kts`, runs the unit tests, builds and signs the APK, and publishes a GitHub release with three files:

- `hearth-<version>.apk`
- `hearth-<version>.apk.sha256`
- `latest.json` (`versionName` and `versionCode`)

Set these repository secrets first (names only, never put values in git): `HEARTH_KEYSTORE_B64` (the keystore, base64), `HEARTH_STORE_PASS`, `HEARTH_KEY_ALIAS`, `HEARTH_KEY_PASS`.

The app reads `releases/latest` of the repository named in `UpdateConfig.REPO` ([`app/src/main/java/dev/dickey/hearth/update/UpdateConfig.kt`](app/src/main/java/dev/dickey/hearth/update/UpdateConfig.kt)). If you fork Hearth, change that one constant to `your-name/your-repo`. A release signed with a different key cannot update an install made with another key; Android refuses it.

If you use GrapheneOS and the check says it cannot reach GitHub, give Hearth the **Network** permission (Settings, Apps, Hearth, Permissions).

## Safety notes

- No server address, token, or key is in this repository. `docs/backend/BRAIN-API.md` is git-ignored on purpose.
- Backups and device transfer are turned off for the app.

## Licence

MIT. See [LICENSE](LICENSE).
