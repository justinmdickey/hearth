# AGENTS.md: Hearth (Android app)

Read this first. It is the operating manual for working on the app. User-facing overview: [README.md](README.md). Wire protocol: [docs/backend/PROTOCOL.md](docs/backend/PROTOCOL.md). Design spec: [docs/design/DESIGN.md](docs/design/DESIGN.md).

## 1. What this is

Hearth is a native Android client (Kotlin, Jetpack Compose, Material 3) for a personal AI assistant that runs on the owner's own server. Package `dev.dickey.hearth`, minSdk 31, targetSdk 37, compileSdk 37.1, JDK 17. OLED-black dark theme by default, one accent colour (Gold), light theme optional.

**This repo is PUBLIC** (GitHub `justinmdickey/hearth`, MIT). Read section 8 before every commit.

### How app and server fit together

The server is a separate **private** repo, `hearth-server` (GitHub `justinmdickey/hearth-server`, a fork of pi-gui; the daemon is called `pi-host`). It should be checked out beside this one as `../hearth-server`. It has its own `AGENTS.md`. Features usually need changes in both repos; ship the server first (the app must tolerate an older server).

- Transport: one WebSocket `/ws` (sessions, streaming, approvals) plus REST under `/api/*`. Both use the same `Authorization: Bearer <client token>`. The token is entered by the user on first run and stored encrypted with the Android Keystore (`data/SecretBox.kt`). Server address is never compiled in.
- **Profiles** (Personal, Homelab, Work, custom): each has its own instructions, brain, workspace, model, thinking level, permissions and engine.
- **What you approve is what runs** (`feature/chat/ApprovalText.kt`): an approval is drawn as the exact text (monospace, line breaks kept, hidden and direction-changing characters written out by `ApprovalText.visible`). Allow works at once however long the text is; where a box, a row or a notification shows only part of it, it says how much more there is ("12 more lines"), and nothing has to be scrolled first. Allow is never offered for text the server marked `truncated` (or that an older server may have cut at 2,000 characters). The notification offers Allow only for a whole shell command with nothing hidden in it and only on an unlocked phone; otherwise Open and Deny. Deny always works. Any new place that draws or answers an approval follows the same rules. A link out of an artifact page needs a real tap (`LinkGate`), one question per tap, and the question shows the real site and the whole address (`LinkAsk`).
- **Connectors** (behind `features.connectors`; PROTOCOL.md "Connectors"): `data/ConnectorsStore.kt`, `feature/profiles/ConnectorLogic.kt` and `ConnectorScreens.kt`, reached from a profile's Claude page and from the model sheet of a Claude chat. An approval with `connector` says so in the app's own words, so a connector's tool called `bash` never looks like the shell; Allow and Always allow on the card act only when it has been still for 400 ms (`feature/inbox/Taps.kt`, the Inbox's guard); it gets no Allow in a notification. Sign-in links open only through `ConnectorLogic.signInUrl`. Smart home, web and shell are "Tools" in Controls.
- **Active profile = account** (1.14): `AppContainer.switchProfile` scopes the chat list, Brain, Files and approvals (`?profile=<id>` / `profile=<id>` via the `profile` supplier on `ChatsApi`, `BrainApi`, `LibraryApi`), the library disk cache, recent models and last-open chat. New chats go into the active profile; a notification or widget tap for another profile switches first (`openAcrossProfiles`). Devices and Home Assistant stay global. Each profile has a default accent (`ProfileAccents`).
- **Inbox** (behind `features.inbox`; PROTOCOL.md "Inbox"): one list per profile of the chats that need the person (`data/InboxRepository.kt`, `feature/inbox/`). Rules that hold everywhere in it: an approval row shows the exact text and offers Allow only when the app has all of it (six lines are drawn, then "N more lines"), Allow does nothing once its text is scrolled out of view altogether, a swipe never answers an approval, nothing of another profile is shown, counted or kept (another profile is a dot), rows do not move under a finger (`RowKeeper`), and a tap only acts on what had been still under the finger for 400 ms before it went down, whatever moved it (`TapGuard`). A chat with a message this phone could not send has its own "Not sent" row, counted only here. Without the feature the app shows and asks nothing of it.
- **Home layout** (behind `features.layout`; PROTOCOL.md "Home layout"): `data/LayoutRepository.kt` reads, keeps and takes back the layout; `feature/home/LayoutLogic.kt` is the only reader of the document (what it does not know it leaves out, never throws); `feature/home/HomeViews.kt` draws it in the empty new chat; `feature/shell/Drawer.kt` takes the arrangement of the menu (`MenuLayout`). Without the feature the app is as before and asks nothing. Settings, Inbox, New chat, Controls and approvals can never be hidden by a layout. Everything tappable on Home goes through `HomeTouch`; a card has nothing to tap (`LocalStill`), so a new node with a tap must respect it.
- **Live cards** (behind `features.widgets`; PROTOCOL.md "Live cards"): `feature/live/LiveLogic.kt` has the words, the age and the list, `data/LivesRepository.kt` the calls (look, refresh, switch, delete), `feature/live/LiveViews.kt` the line and the settings page; on the desktop `linux/core/src/live.rs` and `linux/app/src/ui/live.rs`. None of them knows where a card is shown. Both apps are tested against `docs/fixtures/live-widgets.json`. New values never count as a change of Home (`HomeTouch`, Undo, theme).
- **Cards on a project's page** (behind `features.projectCards`; PROTOCOL.md "Cards on a project's page"): `data/PagesRepository.kt` and, on the desktop, `linux/app/src/ui/project_cards.rs` read, follow and take back a page; it is never Home's layout. Both draw with Home's own card (`HearthCard`; `Pieces` in `linux/app/src/ui/home.rs`): change it there, for both places. Both apps are tested against `docs/fixtures/project-pages.json`.
- **Live cards in a chat** (behind `features.chatCards`; PROTOCOL.md "Live cards in a chat"): `data/ChatCardsRepository.kt` and `feature/live/ChatCardsLogic.kt`, on the desktop `linux/core/src/chat_cards.rs` and `linux/app/src/ui/chat_cards.rs`. Nothing on the page may move when values come: a card stands in held room (`Held` in both apps), and only `CardSpaces.give` or `ChatPane::swap_in` make it higher. Both apps are tested against `docs/fixtures/chat-cards.json`.
- **Questions** (behind `features.questions`; PROTOCOL.md "Questions"): `data/QuestionsRepository.kt` is the one place that reads and answers them, for the chat card (`feature/chat/QuestionViews.kt`), the Inbox row and the notification (`notify/QuestionWatcher.kt`, `QuestionReceiver.kt`). Exactly one answer: always send `QuestionsRepository.requestId`, never a fresh id. Settled anywhere means gone everywhere, the notification too. A swipe never settles one.
- **Reply from a notification** (behind `features.chatMessages`; PROTOCOL.md "Messages over REST"): `notify/ReplyReceiver.kt` and `data/ReplySender.kt`. A kept message marked `rest` only ever goes over REST under its own id; never send one over the WebSocket. An approval's notification never gets a reply.
- **Files on a message and Share to Hearth** (behind `features.attachments`; PROTOCOL.md "Files on a message"): `data/Uploads.kt`, `feature/chat/FileViews.kt` (the + menu), `feature/share/Share.kt`. A file travels as an `ImageData` with `file` set along the same paths as a picture (box, kept sends, transcript): never read `base64` of one. A share only fills the message box; it never sends, and `ShareLogic.mayRead` keeps other apps from pointing Hearth at its own files.
- **Engines** per profile: the durable **Hearth** engine (pi-durable, the default) or **Claude Code** (server runs `claude` in a sandbox). The app mostly sees the same wire either way; `GET /api/profiles/engines` says which are available.
- **Lists say where they stand** (1.37.2): `feature/shell/ListNow` is Loading, Ready or Failed; "No …" is only written when Ready, Failed always has "Try again" (`AppContainer.retryLists`). A search answers null when the server could not be asked.
- **Chats** (1.13): separate named chats with a drawer, search, pinning, unread. A chat id equals the `sessionId` used by `sessions.attach` and `get_entries`. The REST list is `GET /api/chats`; `chats.changed` is the one WebSocket push for list updates. Contract: `hearth-113-contract.md` in the owner's separate `assistant-design` repo (backend/); it is in neither repo, so the executable form is the server's `server/test/hearth113.test.ts` and `server/src/durable/hearth-chats*.ts`.
- **Brain**: per-profile memory, skills, automations, knowledge notes, edited through `/api/brain/*`. An automation posts into its own chat (`kind:"auto"`).
- **Sandbox**: on the server, each profile's shell, file tools and Claude Code run inside a per-profile bubblewrap sandbox (`hearth-agent-exec`). The app only sees the effect (an engine can report "unavailable"). Details are in the server repo.
- Voice: the app talks to user-configured OpenAI-style speech-to-text and text-to-speech endpoints, plus the server's live STT WebSocket `/api/voice/stt` and its providers' models (`/api/voice/transcriptions`). A recording stays on disk (`Recordings`) until its text has come. A saved key goes only to the address it was saved with.

## 2. Repo map

```
app/build.gradle.kts            single module :app; version, signing hook, deps, test options
app/proguard-rules.pro          R8 keep rules (every block exists because a minified build broke)
gradle/libs.versions.toml       version catalog (AGP 9.5, Kotlin 2.4, Compose BOM). Do not bump casually
scripts/gradle.sh               the way to run Gradle on shared machines (Docker, flock, memory cap)
scripts/check-release-dex.sh    CI guard: R8 kept classes that are created by name
scripts/fake-host/server.js     tiny fake pi-host (fake data only) for emulator checks: node scripts/fake-host/server.js [port]
.github/workflows/ci.yml        PR + main: unit tests, minified release build, dex check
.github/workflows/release.yml   tag v*: tests unless ci.yml passed for that commit, signed APK, GitHub release
docs/backend/PROTOCOL.md        wire protocol (Hearth additions at the bottom). docs/backend/BRAIN-API.md is git-ignored on purpose
docs/design/DESIGN.md           design spec, tokens, screens; docs/design/mockups/ are HTML mockups
docs/fixtures/                  captured-shape JSON fixtures; app/src/test/resources/fixtures/ for tests
docs/screenshots/<version>/     Roborazzi output, committed per release (README links 1.3/ images)
```

Source under `app/src/main/java/dev/dickey/hearth/`:

| Package | What lives there |
|---|---|
| `App.kt`, `AppContainer.kt`, `MainActivity.kt` | Manual DI (an `AppContainer`, no Hilt). One root background + `safeDrawing` padding |
| `net/` | `PiHostClient` (WebSocket + reconnect, `Backoff`), REST clients `ChatsApi`, `ProfilesApi`, `BrainApi`, `LibraryApi`, `FilesApi`, `DevicesApi`, `ConnectionTest`, `ServerUrl` |
| `model/` | `@Serializable` DTOs (`Dtos.kt`, `Profiles.kt`, `Brain.kt`, `Library.kt`). **Keep DTOs in this package**: R8 serializer keep rules are scoped to it |
| `data/` | Repositories and stores: `ChatIndex`, `ProfilesRepository`, `SessionsRepository`, `BrainRepository`, `SettingsStore` (DataStore), `SecretBox` (Keystore AES-GCM), `TranscriptCache` |
| `feature/chat/` | The core: `ChatController` (state machine over the WebSocket), `ChatLogic`/`Transcript` (pure logic), `ChatScreen`, reply blocks (`RichBlocks`, `Blocks18`, `UiView`, `UiGuard` for the server-sent `ui` layout block), slash commands, `VoiceMode` `Speed` (tokens per second, live and per turn; the desktop's is `linux/core/src/speed.rs`, both held to `docs/fixtures/speed.json`) |
| `feature/shell/` | Drawer, chat header, Controls pages |
| `feature/profiles/` | `ProfileSwitcher`, `ModelPicker`, profile screens |
| `feature/brain/`, `library/`, `settings/`, `server/` | Brain screens and schedules; Files/Artifacts; Settings (the app update is its last section, `UpdateSection.kt`; Data has Deleted chats, `DeletedChats.kt`), endpoint config, Home Assistant; first-run server screen |
| `reply/` | Rendering of reply blocks: Mermaid (WebView; assets in `app/src/main/assets/mermaid`), TeX, highlight, calc, speech |
| `notify/` | `RunService`/`RunWatcher` (foreground run), `Notifier`, `ApprovalReceiver`, `ListenService`, `LiveService` |
| `voice/`, `widget/`, `update/` | Live STT + audio; Glance home-screen widgets; in-app updater (`UpdateConfig.REPO` names the repo it polls) |
| `ui/theme/`, `ui/components/` | Design tokens (`Theme.kt`, `Type.kt`, `Motion.kt`), shared components (`SettingsKit`, `TabBar`, `Icons`). What cannot be got back is asked for first: `Asks` holds every question, `AskStep` draws it, `AskSheet` (`feature/shell`) shows it on its own; a button that asks ends in "…". What can be put back gets Undo and no question |

Tests: `app/src/test/java/dev/dickey/hearth/` mirrors the packages. `FakePiHost.kt` (an in-process fake server over MockWebServer), `FakeBrain.kt`, `FakeLibrary.kt`, `Eventually.kt` are the shared helpers. `Release*Test.kt` and `screens/*Test.kt` are per-version feature tests; `RepoHygieneTest.kt` guards secrets, backup flags and workflow pinning.

## 3. Build, test, run

Prerequisites: JDK 17, Android SDK (platform 37.1, build-tools 37.0.0). Plain `./gradlew` works anywhere that has those. **On the shared dev machines use `scripts/gradle.sh`**: it runs Gradle in a Docker image (`android-ci`, which has the SDK) under `flock`, so only one build runs at a time.

```sh
scripts/gradle.sh testDebugUnitTest            # unit + Robolectric tests (no server, no emulator)
scripts/gradle.sh assembleDebug                # app/build/outputs/apk/debug/  (applicationId dev.dickey.hearth.debug)
scripts/gradle.sh assembleRelease              # minified (R8), signed only if a signing dir exists
scripts/gradle.sh testDebugUnitTest --tests '*Release113ScreensTest'   # one class while iterating
```

Rules that have bitten before:

- **Run unit tests and `assembleRelease` as SEPARATE invocations.** Together they have OOM-killed the Gradle daemon. Never combine them in one command.
- `scripts/gradle.sh` reads `HEARTH_GRADLE_MEM` (default 8g). **On shared machines keep it at `HEARTH_GRADLE_MEM=4g`**; the script already passes `--max-workers=4` and `-Xmx3g`. Example: `HEARTH_GRADLE_MEM=4g scripts/gradle.sh testDebugUnitTest`.
- Other knobs: `HEARTH_BUILD_LOCK` (lock file), `HEARTH_SIGN_DIR` (signing dir, default `~/.config/hearth-release`, must hold `hearth-release.jks` and `signing.env`; never inside the repo), `HEARTH_JAVA_HOME` (e.g. `/home/builder/jdk17`), `CI_IMAGE`, `VOLUME`.
- **Run the tests on JDK 17 before a release** (`HEARTH_JAVA_HOME=/home/builder/jdk17 scripts/gradle.sh testDebugUnitTest`; the path is the one inside the CI image). JDK 21 hides Java 21-only calls.
- Gradle daemon is off and Kotlin compiles in-process by design (`gradle.properties`); do not turn them on.
- Maven Central is reached through Google's read-only mirror first (see `settings.gradle.kts`) because Central rate-limited the shared IP. Keep that.
- A plain `./gradlew` outside Docker is fine on a normal workstation, e.g. `./gradlew testDebugUnitTest`.

**Robolectric and screenshots.** Compose screens are tested with Robolectric (`createComposeRule`, `@GraphicsMode(NATIVE)`, `@Config(sdk=[34], qualifiers="w360dp-h800dp-xxhdpi")`) and Roborazzi (`captureRoboImage`). The screenshot tests write PNGs relative to the module dir, e.g. `../docs/screenshots/1.13.1/<name>-dark.png`, so images land in `docs/screenshots/<version>/`. Roborazzi's record switch is `-Proborazzi.test.record=true` (not verified here whether a plain run already writes files; if images do not appear, add that flag). Use a new folder per version and **only invented data** in screenshots. Add a new test file per feature rather than appending to a shared one.

**Emulators and phones.** Prefer Robolectric. Use an emulator only when something truly cannot be seen without one (keyboard and insets, touch, Doze, R8 crashes, services). Always memory-capped, **never alongside a Gradle build**, and only one Android build or emulator at a time on a shared machine (parallel ones have hung the dev box twice). Point the app at the fake server on the host: `node scripts/fake-host/server.js 18787`, app server address `http://10.0.2.2:18787`, any token. Android 17 needs `ACCESS_LOCAL_NETWORK` granted for that. Debug and release builds install side by side (`.debug` suffix) but different signing keys cannot overwrite each other: uninstall first.

**Building without a big machine.** Gradle needs several GB of RAM; don't build on a small VM or sandbox. Push your work to a branch named `agent/<topic>` and let GitHub Actions build it: `git push -u origin agent/<topic>`, then `gh run watch $(gh run list -b agent/<topic> -L1 --json databaseId -q '.[0].databaseId') --exit-status`. On failure read `gh run view --log-failed`. The run uploads the artifacts `review` (screenshots from `docs/screenshots/`) and `review-apk` (the unsigned release APK): `gh run download <id> -n review -D <dir>`, then look at the PNGs. Re-run without a push: `gh workflow run ci.yml --ref agent/<topic>`. Merging to main and tagging stay with the owner.

**CI** (`ci.yml`, every PR and push to main): two jobs side by side: `testDebugUnitTest` in three JVMs (`HEARTH_TEST_FORKS`), and `assembleRelease` (unsigned, minified) with `scripts/check-release-dex.sh` for `MainActivity`, `UpdateInstallReceiver`, `ListenService`, `ApprovalReceiver`. Actions are pinned to commit SHAs (a hygiene test enforces it); keep it that way.

Server not needed for tests. Live checks against a real server happen only in throwaway chats whose title starts with `e2e-`, deleted afterwards (the server hides `e2e-` chats from lists). Never put a real server address or token anywhere in the repo.

## 4. Conventions

- **Logic out of composables.** Anything with branches goes in a pure `*Logic.kt`/controller with a JVM test; composables draw. Effect and `remember` keys must be value-equal; `AndroidView` factories run once.
- Optional JSON fields get defaults (the app must tolerate an older or newer server). Parse lenient (`net/Json.kt`, `feature/chat/LenientJson.kt`).
- Errors shown to the user are plain English, one line. Strings are short; no greeting, no "Thinking...".
- No new dependency, permission or Google/Firebase SDK without the owner's OK; say why in the commit message.
- **No JDK 21-only collection methods**: never `removeFirst()`, `removeLast()`, `getFirst()`, `getLast()` (nor `reversed()` on a `List`) on lists. They compile on JDK 21 and crash on Android below 15 and on JDK 17 CI. Use `removeAt(lastIndex)`, `first()`, `last()`, `asReversed()`.
- Insets: `enableEdgeToEdge()` + `adjustResize` + ONE root `safeDrawing` padding; nothing else adds its own.
- Do not touch the Gradle wrapper, signing config, `applicationId`, or tool versions (AGP, Gradle, Kotlin, Compose BOM, compileSdk) unless the task is exactly that.

### R8 / minify traps

Release is always minified (`isMinifyEnabled`, `isShrinkResources`). Unit tests run unminified and cannot see R8 breakage; an earlier app shipped a crash-looping release because of it.
- Anything created **by name** needs a keep rule in `app/proguard-rules.pro` and a name in the dex check list in `ci.yml`: manifest components (Activity, Service, Receiver, TileService), Glance receivers and `ActionCallback`s, WorkManager workers (`WorkDatabase_Impl` is opened by `Class.forName`), `Class.forName`/`ServiceLoader` libraries, `@JavascriptInterface` objects (the Mermaid bridge).
- New `@Serializable` DTO outside `dev.dickey.hearth.model.**` silently loses its serializer in release. Put DTOs in `model/`.
- After a change: `assembleRelease`, then look for the class in `app/build/outputs/mapping/release/seeds.txt` as `pkg.Class: Class()`; add it to `check-release-dex.sh` arguments in `ci.yml`.
- Say "not verified" for anything that needs a phone.

### Design system

Spec: `docs/design/DESIGN.md`; tokens in `ui/theme/Theme.kt` (`HearthColors`, `AccentChoice`). Principles: dark first (background `#000000`, surface `#0E0E0E`, raised `#141414`, hairline `#1A1A1A`); text is `text` / `textSecondary` / `textMuted`; **the accent (default Gold `#E9B949`) means "act" or "live"** (Send, Connect, streaming caret, running dot, a switch that is on) and nothing else is accent-coloured. Light theme uses a darker `accentText` per accent. Use `Hearth.colors.*` and `Hearth` type tokens, never hard-coded colours. The transcript is the interface: assistant text on the background, no bubbles, non-message events as one quiet grey line. No root `Surface` means text defaults to black on black, so keep the themed root. A new screen reuses `ui/components` (`SettingsKit`, `Basics`) before adding components. Mockups are HTML in `docs/design/mockups/`.

## 5. Testing expectations and definition of done

Per change:
1. A test that fails without the change: parser/controller test against `FakePiHost` or a fixture for protocol work, `*LogicTest` for logic, Robolectric for a screen (check text/semantics, then screenshot).
2. `scripts/gradle.sh testDebugUnitTest` green (run the class first, then everything).
3. Separate invocation: `scripts/gradle.sh assembleRelease` green, and `scripts/check-release-dex.sh` if you added anything created by name.
4. Screens changed: new screenshots in `docs/screenshots/<version>/`, looked at (open the PNG), invented data only.
5. API shape: take it from `docs/fixtures/`, the protocol doc, or the server code, never from memory. Add a fixture and a MockWebServer or `FakePiHost` test.
6. Never delete or loosen a test to get green.
7. Diff reviewed for section 8 (public repo), then commit.

Done = tests + minified build green, and a plain statement of what was and was not verified on a real device.

### Commits

Public-repo author: `justinmdickey <justinmdickey@users.noreply.github.com>`. Use
`git -c user.name=justinmdickey -c user.email=justinmdickey@users.noreply.github.com commit -m "..."`. Do not use any other identity (older history contains one; do not repeat it). Style as in `git log`: `feat:`, `fix:`, `docs:` prefix, one line saying what the user sees, optionally a body saying why. Release commits: `1.13.1: <what changed>`. No secrets, hostnames or real chat text in messages. **Do not push or tag unless the owner says so.**

## 6. Releasing the app

The version lives in `app/build.gradle.kts` as plain values, each on its own line and appearing once: `versionName = "1.37.5"` and `versionCode = 63`. The workflow reads both with `sed` from exactly those two lines, so keep their shape. versionCode is a plain increment (1.13.1 is 23), **not** derived from the tag; always raise it.

### How to ship

Ship only from `main`, after CI is green for the commit. Bump both version lines in `app/build.gradle.kts` to the new version (next patch) and a `versionCode` one higher than the current one, then run, in order:

```sh
git checkout main
git merge --ff-only agent/<topic>
git add app/build.gradle.kts
git -c user.name=justinmdickey -c user.email=justinmdickey@users.noreply.github.com commit -m "Version X.Y.Z"
git push origin main
git tag -a vX.Y.Z --cleanup=verbatim -m "X.Y.Z release notes"
git push origin vX.Y.Z
```

The tag must be `v` plus the new `versionName`. Do not move or delete a pushed tag; fix forward with the next patch.

Steps (owner approves the push and tag):
1. Bump `versionName` and `versionCode` in `app/build.gradle.kts`. Commit as `<version>: <summary>`.
2. Run on JDK 17, as separate invocations: `scripts/gradle.sh testDebugUnitTest`, then `scripts/gradle.sh assembleRelease`; check the dex list.
3. main CI green for the commit (push to main first, with the owner's OK).
4. Annotated tag whose **message is the release notes** (plain English, what the user sees; `#` lines are stripped unless you use `--cleanup=verbatim`):
   `git tag -a vX.Y.Z --cleanup=verbatim -F notes.txt && git push origin main vX.Y.Z`
   The tag **must equal `v` + versionName**, or the workflow stops. A pushed tag is never moved or deleted; fix forward with the next patch. Releases must not be prereleases or drafts (the updater reads `releases/latest`).
5. `release.yml` (on tag `v*`): refuses to run if a signing secret is empty; checks tag vs versionName; runs unit tests; decodes the keystore and builds `assembleRelease`; verifies with `apksigner verify --print-certs` and refuses a `CN=Android Debug` APK; publishes three assets: `hearth-<version>.apk`, `hearth-<version>.apk.sha256` (`sha256sum` format), `latest.json` (`{"versionName","versionCode","apk"}`), with the sha256 appended to the notes.
6. Signing secrets (GitHub repository secrets, **names only**): `HEARTH_KEYSTORE_B64` (base64 keystore), `HEARTH_STORE_PASS`, `HEARTH_KEY_ALIAS`, `HEARTH_KEY_PASS`. The keystore lives outside git; agents never create, print or move it. A different key cannot update an existing install.
7. Verify: `gh release view vX.Y.Z --repo justinmdickey/hearth` shows all three assets, not prerelease; download the APK and `sha256sum -c` against the `.sha256`; `latest.json` carries the new versionCode; ideally open Settings, About, Updates on a phone (not verified from here). The in-app updater (`update/`) reads `releases/latest` of `UpdateConfig.REPO`, checks the sha256, hands the APK to the package installer.
8. Local signed builds: `scripts/gradle.sh assembleRelease` signs only when `$HEARTH_SIGN_DIR` (default `~/.config/hearth-release`) has the keystore and `signing.env`. Never commit those.

## 7. Common tasks

**Add a screen.** Composable in `feature/<area>/`, state in a controller or `*Logic.kt`, navigation entry from the drawer/Settings/Controls (`feature/shell/`). Tokens from `ui/theme`. Add a Robolectric screen test with a screenshot in `docs/screenshots/<version>/` and a logic test.

**Add a server endpoint plus the client call.** (1) Server first, in `hearth-server`: route in `server/src/durable/*-api.ts`, test in `server/test/`, deploy. (2) Here: DTO in `model/` with defaulted optional fields; call in the matching `net/*Api.kt`; repository method in `data/` mapping errors to plain English; MockWebServer test in `net/`; a route in `scripts/fake-host/server.js` if emulator checks need it; protocol note in `docs/backend/PROTOCOL.md`. Errors use `{"error":code,"message":text}`.

**Add a model provider.** Providers are server-side (`hearth-providers.ts`: preconfigured `llm-collective` and `openrouter`, plus user-defined ones with fetched model lists via `/api/providers`). The app only lists them (`feature/profiles/ModelPicker.kt`, Settings) and edits keys/addresses. Model entries carry `reasoning` and `thinkingLevels`; the app hides the thinking control when a model does not think. A new provider kind is a server change plus a picker/label change here.

**Change the wire format.** Update `PROTOCOL.md`, a fixture and the parser test in the same commit. Never break an older server.

**Bump version and release.** Section 6.

## 8. Public-repo rules (hard)

- **No** IP addresses (the emulator loopback `10.0.2.2` is the only allowed one), hostnames, tailnet names, tokens, keys, email addresses other than the noreply one, personal data, or real chat content in code, tests, fixtures, screenshots, docs, or commit messages. Use invented names and `example.com`/`<server-host>` placeholders. `RepoHygieneTest` scans sources for private IP ranges and key material, but it is not a review.
- **Run `git diff --cached` (and `git status`) before every commit** and read it for the above, including screenshots (open the PNGs).
- Never use real AI-provider or Home Assistant credentials in tests; fakes only. Tests must not contact any real host.
- `docs/backend/BRAIN-API.md`, keystores, `signing.env`, `*.env`, `local.properties` are git-ignored; keep it so.
- History leaks need an owner-ordered rewrite; never force-push without being told to.

## 9. Known gaps and in-flight work

- Owner-stated roadmap (not written down in this repo): **1.14** = full profile switch (a profile switch that changes everything in the shell, not just the next chat), **profile colours**, **model logos** in the picker. Check `git log` and open issues before starting; confirm scope with the owner.
- The 1.13 chats contract is not in this repo (see section 1); ask the owner for `hearth-113-contract.md` or read the server tests.
- `docs/design/DESIGN.md` still describes the pre-1.13 "one conversation" design in places and says "nothing here is built yet"; the code is the truth. The README screenshots are from 1.3.
- `app/src/src/test/java/.../Release113ScheduleTest.kt` sits in a mistyped directory (`app/src/src/...`) and is **not compiled or run** by Gradle. Move it to `app/src/test/java/dev/dickey/hearth/feature/` (and make sure it passes) before relying on it.
- The `Release*Test` / `Screens*Test` classes are per-version and large; prefer adding new feature-named test files.
- Deprecated server endpoints (`/api/brain/target`, topics/timeline, `/api/profiles/active`) are served for older apps until at least server 1.15; the 1.13+ app should not call them.
