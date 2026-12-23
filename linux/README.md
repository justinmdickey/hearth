# Hearth for the Linux desktop

A native GTK app (Rust, gtk4 + libadwaita) for the same server as the phone app. Early: it
connects, lists chats, opens one, streams answers, sends, stops, and answers questions. Projects,
profiles, the brain, settings, updates and packaging are not built yet.

```
core/       everything that is not a window: connection, chat model, saved copies, keyring, markdown
app/        the window (binary `hearth`); it only draws what core hands it
fakehost/   a pretend server with invented data, for tests and screenshots
scripts/    shots.sh: the headless screenshot walk
```

## Build and test

Needs Rust 1.95 or newer, gtk4 and libadwaita (Arch: `pacman -S rust gtk4 libadwaita libsecret`).

```sh
cargo test --workspace          # no server, no display needed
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
