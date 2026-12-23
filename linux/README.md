# Hearth for the Linux desktop

A native GTK app (Rust, gtk4 + libadwaita) for the same server as the phone app: chats, profiles,
projects with their checks and shipping, questions (Deny / Allow), notifications, settings and
its own update. It has its own version number, apart from the phone app's.

```
core/       everything that is not a window: connection, chat model, saved copies, keyring, markdown
app/        the window (binary `hearth`); it only draws what core hands it
fakehost/   a pretend server with invented data, for tests and screenshots
scripts/    shots.sh: the headless screenshot walk
packaging/  the Arch package: PKGBUILD, desktop file, icon
```

## Build and test

Needs Rust 1.95 or newer, gtk4 and libadwaita (Arch: `pacman -S rust gtk4 libadwaita libsecret`).

```sh
cargo test --workspace          # no server, no display needed
cargo fmt --all -- --check      # CI checks both of these
cargo clippy --workspace --all-targets -- -D warnings
cargo run -p hearth             # the app
```

The token is kept in the system keyring (Secret Service), never in a file.

## Try it without a server

```sh
cargo run -p hearth-fakehost    # prints its address and token
HEARTH_DEV_SERVER=http://127.0.0.1:18787 HEARTH_DEV_TOKEN=fake-token-for-tests cargo run -p hearth
```

With `HEARTH_DEV_SERVER` set the app leaves the keyring and the saved copies alone. Words in a
message pick the pretend answer: `table`, `code`, `long`, `delete` (asks first), `refuse this`
(the message comes back into the box).

## Screenshots

`scripts/shots.sh target/debug <folder>` walks the app against the pretend server without
opening a window (GTK's Broadway backend), in dark and light, wide and narrow, checks each step
and saves a picture of it. CI runs it on every push and keeps the pictures as the artifact
`linux-screens`.

The walk also runs at 1600 wide inside a headless Weston when `weston` is installed.

## Package

```sh
cd packaging && makepkg -f      # hearth-<version>-1-x86_64.pkg.tar.zst
```

## Releases and updates

The phone app and this app share one repository. The phone's updater reads the release GitHub
marks as latest. Desktop releases therefore have their own tags, `linux-v<version>`, and are
created as not-latest by `.github/workflows/linux-release.yml`, so the phone never sees them.

The app's updater (Settings, last section) reads the list of releases and takes the newest that
has `hearth-<version>-1-x86_64.pkg.tar.zst` with a `.sha256` beside it. It downloads the package,
compares its sha256 with that file, and only then runs `pkexec pacman -U` on it, which asks for
the password. With the checksum missing or different, the download is deleted and nothing is
installed. The package is not signed: the checksum guards against a damaged or swapped file,
not against someone who controls the releases of the repository.

Tests use the pretend server as the release server (`HEARTH_DEV_RELEASES`, only read together
with `HEARTH_DEV_SERVER`); then a stand-in takes the place of the install command and nothing
is installed.
