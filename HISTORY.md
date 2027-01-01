# HISTORY.md

Scars behind the rules in [AGENTS.md](AGENTS.md). One line per item; reference, not prose.

## Build machines and shared dev boxes

- Running `testDebugUnitTest` and `assembleRelease` in one Gradle invocation OOM-killed the daemon; hence separate invocations.
- Parallel builds/emulators hung the dev box twice; hence one Android build or emulator at a time, memory-capped, never alongside a build.
- Maven Central rate-limited the shared IP; hence the Google read-only mirror first in `settings.gradle.kts`.
- Shared machines run Gradle in Docker under `flock` via `scripts/gradle.sh`; `HEARTH_GRADLE_MEM` defaults to 8g, kept at 4g there.
- Small VMs/sandboxes cannot build (Gradle needs several GB of RAM); hence the `agent/<topic>` + GitHub Actions workflow.
- Debug and release installs sit side by side (`.debug` suffix); different signing keys cannot overwrite — uninstall first.
- `HEARTH_JAVA_HOME=/home/builder/jdk17` is the path inside the CI image.

## Java / Android API level

- JDK 21 hides Java 21-only calls that break JDK 17 CI; hence run tests on JDK 17 before a release.
- JDK 21-only list methods (`removeFirst`, `removeLast`, `getFirst`, `getLast`, `List.reversed`) compile fine and crash on Android below 15 and on JDK 17 CI.
- Android 17 needs `ACCESS_LOCAL_NETWORK` granted for the emulator to reach the fake host at `10.0.2.2`.

## R8 / minify

- An earlier app shipped a crash-looping release because unit tests run unminified and could not see R8 breakage.
- Blocks in `app/proguard-rules.pro` each exist because a minified build broke; `WorkDatabase_Impl` is opened by `Class.forName`.
- A `@Serializable` DTO outside `model/` silently loses its serializer in release.
- `check-release-dex.sh` guards classes created by name: `MainActivity`, `UpdateInstallReceiver`, `ListenService`, `ApprovalReceiver`.
- `@JavascriptInterface` objects (the Mermaid bridge) need keep rules.

## Data, protocol and servers

- Older servers may cut approval text at 2,000 characters; hence never offering Allow on `truncated` text.
- An approval's notification offered a reply once it should not have; approval notifications never get one.
- A connector's tool called `bash` looked like the shell; connector approvals now speak in the app's own words.
- A 400 ms stillness guard exists because a tap acted on whatever moved under the finger.
- Reads of files the app itself had written needed `ShareLogic.mayRead` to stop other apps pointing Hearth at its own files.
- The 1.13 chats contract lives in the owner's separate `assistant-design` repo (in neither repo); the executable form is the server's `hearth113.test.ts` and `hearth-chats*.ts`.
- Server endpoints are deprecated (`/api/brain/target`, topics/timeline, `/api/profiles/active`) but served for older apps until at least server 1.15.
- The server hides `e2e-` chats from lists; hence throwaway `e2e-…` live-check chats.

## Tests and screenshots

- Roborazzi's record switch is `-Proborazzi.test.record=true`; whether a plain run already writes files was never verified — add the flag if images do not appear.
- Screenshot PNGs land in `docs/screenshots/<version>/` because Roborazzi writes relative to the module dir.
- `Release113ScheduleTest.kt` sits in a mistyped directory (`app/src/src/...`) and is not compiled or run by Gradle.
- `RepoHygieneTest` exists because the repo is public and secrets/hostnames are the recurring leak.
- An older git history contains a non-noreply commit identity; do not repeat it.
- CI splits unit tests across three JVMs (`HEARTH_TEST_FORKS`).
- CI artifacts: `review` = screenshots from `docs/screenshots/`, `review-apk` = the unsigned release APK.

## Design

- No root `Surface` means text defaults to black on black — hence "keep the themed root".
- Design hex values live in DESIGN.md/Theme.kt; AGENTS.md keeps only the palette rule and the accent.

## Versions and docs

- 1.14 introduced "active profile = account" scoping (chat list, Brain, Files, approvals, caches, recent models, last-open chat).
- 1.37.2 introduced "lists say where they stand" (Loading/Ready/Failed).
- 1.13 introduced named chats with drawer, search, pinning, unread.
- README screenshots are from 1.3; versionCode is a plain increment (1.13.1 is 23), not derived from the tag.
- `docs/design/DESIGN.md` still describes the pre-1.13 "one conversation" design and says "nothing here is built yet"; the code is the truth.
- The in-app updater reads `releases/latest` of `UpdateConfig.REPO`, so releases must never be prereleases or drafts.