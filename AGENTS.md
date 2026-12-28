# AGENTS.md: Hearth (Android app)

Operating manual; see README.md, docs/backend/PROTOCOL.md, docs/design/DESIGN.md, HISTORY.md (why the rules exist).

## 1. What this is

Native Android client (Kotlin, Compose, Material 3) for a personal AI assistant on the owner's server. `dev.dickey.hearth`, minSdk 31, targetSdk 37, compileSdk 37.1, JDK 17. OLED-black dark theme, one accent (Gold). **This repo is PUBLIC** (MIT) — read §8 before every commit.

Server: separate **private** repo `../hearth-server` (daemon `pi-host`, own AGENTS.md); features usually need both — **ship the server first**; app must tolerate an older server. Engines: durable Hearth (default) or sandboxed Claude Code, per profile. Transport: WS `/ws` + REST `/api/*`, one Bearer token (Keystore, `SecretBox`); server address never compiled in.

- **Active profile = account**: `AppContainer.switchProfile` scopes chats, Brain, Files, approvals, caches, models, last-open chat; tap for another profile switches first; devices/Home Assistant stay global.
- **Approvals** (`ApprovalText.kt`): exact text (monospace, breaks kept, hidden chars written out); partial views say how much more; nothing scrolls first; **never Allow on `truncated`**. Notification: Allow only for a whole visible shell command on unlocked phone, else Open/Deny; Deny always works; all new approval surfaces follow. Artifact links: real tap, one question, real site + whole address. Allow/Always (connectors, Inbox): only after 400 ms stillness.
- **Connectors**: approvals in the app's own words; no Allow in notifications; sign-in only via `ConnectorLogic.signInUrl`. **Inbox**: Allow only while whole text visible; swipe never answers; nothing of another profile shown/counted/kept (a dot); rows never move; unsent messages get a "Not sent" row.
- **Home layout**: `LayoutLogic.kt` the only reader (unknown fields left out, never throws); Settings/Inbox/New chat/Controls/approvals never hidden; all taps via `HomeTouch`.
- **Questions**: one answer, always the stored `requestId`; settled anywhere = gone everywhere; swipe never settles.
- **Messages/files**: `rest` message only over REST under its own id; approval notification never gets a reply. Files as `ImageData` with `file` set (never `base64`); share fills the box, never sends.
- **Chats/Brain/Voice/Lists**: chat id = `sessionId`; `GET /api/chats`; one push `chats.changed`. Brain per-profile; automations post into their own chat. Voice: recordings stay on disk until transcribed; a saved key goes only to its saved-with address. Lists: Loading/Ready/Failed; "No …" only when Ready; Failed offers "Try again"; failed search returns null.

## 2. Repo map

```
app/build.gradle.kts        module :app (version, signing, deps)
app/proguard-rules.pro      R8 keep rules
gradle/libs.versions.toml   version catalog — do not bump casually
scripts/gradle.sh           Gradle on shared machines
scripts/check-release-dex.sh  CI guard: by-name R8 classes
scripts/fake-host/server.js    fake pi-host (emulator)
.github/workflows/ci.yml    CI: tests, minified release, dex
.github/workflows/release.yml  v* tag: tests, signed APK, release
docs/backend/PROTOCOL.md    wire protocol (BRAIN-API.md ignored)
docs/design/DESIGN.md       design spec (HTML mockups)
docs/fixtures/              JSON fixtures
docs/screenshots/<version>/ Roborazzi PNGs
```

Packages under `dev.dickey.hearth`: `App`/`AppContainer`/`MainActivity` (manual DI; one root `safeDrawing` padding) · `net/` WS+REST clients · `model/` `@Serializable` DTOs — **keep here** · `data/` repositories · `feature/` chat UI, reply blocks, slash commands, drawer/Controls/`AskSheet`, profiles, model picker, Brain, Files, Settings + updater, endpoints, Home Assistant, first-run · `reply/` Mermaid/TeX/highlight/calc/speech · `notify|voice|widget|update/` run, notifications, STT, widgets, updater · `ui/theme|components/` tokens; shared components (irreversible ask first, reversible Undo). Tests mirror packages; helpers `FakePiHost`, `FakeBrain`, `FakeLibrary`, `Eventually`.

## 3. Build, test, run

Prerequisites: JDK 17, Android SDK (platform 37.1, build-tools 37.0.0). Shared machines: `scripts/gradle.sh` (Docker, `flock`, one at a time); else `./gradlew`. Via `scripts/gradle.sh`: `testDebugUnitTest` (unit + Robolectric; `--tests '*SomeClass'` one class), `assembleDebug`, `assembleRelease` (minified R8; signed only with signing dir).

- **Unit tests and `assembleRelease`: separate invocations, never combined.** Shared: `HEARTH_GRADLE_MEM=4g`. Knobs: `HEARTH_BUILD_LOCK`, `HEARTH_SIGN_DIR` (keystore + `signing.env`, never in repo), `HEARTH_JAVA_HOME`, `CI_IMAGE`, `VOLUME`.
- **Tests on JDK 17 before a release.** Daemon off / Kotlin in-process / Google Maven mirror: by design — keep.
- Screens: Robolectric (`@GraphicsMode(NATIVE)`, `@Config(sdk=[34], qualifiers="w360dp-h800dp-xxhdpi")`) + Roborazzi PNGs in `docs/screenshots/<version>/` — new folder per version, **invented data only**, new test file per feature (not `Release*`/`Screens*`).
- Emulator only when truly needed: memory-capped, **never alongside a build**, one at a time. Fake server `node scripts/fake-host/server.js 18787`, app at `http://10.0.2.2:18787`, any token. Different signing keys cannot overwrite — uninstall first.
- No big machine? Push `agent/<topic>`, let CI build (`gh run watch`; artifacts `review`, `review-apk`). Owner merges/tags. CI = tests in 3 JVMs + minified release + dex check; **Actions pinned to SHAs** (hygiene test).
- No server for tests. Live checks only in throwaway `e2e-…` chats, deleted after. No real server address/token in the repo.

## 4. Conventions

- **Logic out of composables**: branches in a pure `*Logic.kt`/controller + JVM test; composables draw. Effect/`remember` keys value-equal; `AndroidView` factories run once.
- Optional JSON fields get defaults; parse lenient.
- User-facing errors: plain English, one line; no greetings/"Thinking...".
- No new dependency, permission or Google/Firebase SDK without the owner's OK.
- **No JDK 21-only list methods** (`removeFirst/removeLast/getFirst/getLast`, `List.reversed()`); use `removeAt(lastIndex)`, `first()`, `last()`, `asReversed()`.
- Insets: `enableEdgeToEdge()` + `adjustResize` + ONE root `safeDrawing` padding; nothing else adds its own.
- Don't touch wrapper, signing config, `applicationId`, tool versions unless the task is exactly that.

### R8 / minify traps

Release always minified; unit tests unminified, blind to R8.

- Anything created **by name** → keep rule in `app/proguard-rules.pro` + name in the dex check list (`ci.yml`): manifest components, Glance receivers/`ActionCallback`s, WorkManager workers, `Class.forName`/`ServiceLoader` libs, `@JavascriptInterface` objects.
- A `@Serializable` DTO outside `model/` loses its serializer in release.
- After a change: `assembleRelease`, confirm class in `mapping/release/seeds.txt`, add to `check-release-dex.sh`.
- Say "not verified" for anything needing a phone.

### Design system

Spec `docs/design/DESIGN.md`; tokens `ui/theme/Theme.kt`.

- Dark first (OLED-black bg); **accent Gold `#E9B949` = "act"/"live" only** (Send, Connect, streaming caret, running dot, on switch); light theme uses darker `accentText`.
- `Hearth.colors.*`/type tokens only, never hard-coded colours; keep the themed root.
- Transcript is the interface: assistant text on background, no bubbles; events one quiet grey line. Reuse `ui/components` first.

## 5. Testing expectations and definition of done

Per change: (1) a test that fails without the change (protocol: vs fixture/`FakePiHost`; logic: `*LogicTest`; screen: Robolectric + screenshot); (2) tests green (class first, then all); `assembleRelease` green (§3); dex check for new by-name classes; (3) changed screens: new PNGs opened (§3), invented data; (4) API shape from fixtures/protocol/server code, never memory; add fixture + MockWebServer test; (5) never delete/loosen a test to get green; (6) diff reviewed vs §8, then commit. Done = tests + minified build green + plain statement of what was/wasn't verified on device.

### Commits

Author via `git -c user.name/user.email`: `justinmdickey <…@users.noreply.github.com>` — no other identity. Style per `git log`: `feat:`/`fix:`/`docs:` + one line on what the user sees (+ optional why); releases `<version>: <what>`. No secrets/hostnames/chat text. **No push or tag unless the owner says so.**

## 6. Releasing the app

## How to ship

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

Version in `app/build.gradle.kts`: `versionName` + `versionCode`, plain, one per line (workflow `sed`s those lines — keep shape). versionCode: plain increment, always raise. Ship from `main`, CI green, owner approves push + tag:

1. Bump both; commit `<version>: <summary>`; ff-merge to main; push.
2. JDK 17, separate invocations (§3); check dex list.
3. main CI green.
4. Annotated tag, **message = release notes** (`--cleanup=verbatim` for `#` lines); tag = `v`+versionName; never move/delete a pushed tag — fix forward; not prerelease/draft (updater reads `releases/latest`).
5. `release.yml`: checks secrets, tag vs versionName, tests, `assembleRelease`, `apksigner verify` (no debug cert); publishes APK + sha256 + `latest.json`.
6. Secrets (names only): `HEARTH_KEYSTORE_B64`, `HEARTH_STORE_PASS`, `HEARTH_KEY_ALIAS`, `HEARTH_KEY_PASS`. Keystore outside git; agents never create/print/move it; a different key cannot update an install.
7. Verify: `gh release view` (3 assets, not prerelease); `sha256sum -c`; `latest.json` has new versionCode; ideally phone Settings → About → Updates. Local signing only with `$HEARTH_SIGN_DIR`; never commit those.

## 7. Common tasks

- **Add a screen**: composable in `feature/<area>/`, state in `*Logic.kt`/controller, nav from `feature/shell/`; Robolectric + screenshot + logic test.
- **Add a server endpoint + client call**: server first (route in `server/src/durable/*-api.ts`, test, deploy); then DTO in `model/`, call in `net/*Api.kt`, repo method → plain-English errors, MockWebServer test, `PROTOCOL.md` note.
- **Add a model provider**: server-side (`/api/providers`); app only lists them, edits keys/addresses; hide thinking control when a model has no `thinkingLevels`.
- **Change the wire format**: `PROTOCOL.md` + fixture + parser test in one commit; never break an older server. **Release**: §6.

## 8. Public-repo rules (hard)

- **No** IPs (only `10.0.2.2`), hostnames, tailnet names, tokens, keys, non-noreply emails, personal data, real chat content — anywhere. Invented names, `example.com`/`<server-host>` placeholders. `RepoHygieneTest` scans but is not a review.
- **`git diff --cached` + `git status` before every commit**; read for the above; open screenshots.
- Tests: fakes only — no real provider/HA credentials, no real host contacted.
- Keep git-ignored: `docs/backend/BRAIN-API.md`, keystores, `*.env`, `local.properties`.
- History leaks need an owner-ordered rewrite; never force-push unasked.

## 9. Known gaps and in-flight work

- Roadmap (owner-stated): **1.14** = full profile switch, profile colours, model logos — confirm scope with the owner.
- Stale docs/tests/facts: see HISTORY.md.