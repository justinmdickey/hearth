# Hearth for the Linux desktop

A native GTK app (Rust, gtk4 + libadwaita) for the same server as the phone app: chats, profiles,
projects with their checks and shipping, questions (Deny / Allow), notifications, settings and
its own update. It has its own version number, apart from the phone app's.

```
core/       everything that is not a window: connection, chat model, saved copies, keyring, markdown
app/        the window (binary `hearth`); it only draws what core hands it
fakehost/   a pretend server with invented data, for tests and screenshots
scripts/    shots.sh: the headless screenshot walks
packaging/  the Arch package: PKGBUILD, desktop file, icon
```

## Build and test

Needs Rust 1.95 or newer, gtk4, libadwaita and WebKitGTK 6 (Arch: `pacman -S rust gtk4 libadwaita webkitgtk-6.0 libpulse libsecret`).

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
opening a window (in a headless Weston, which has to be installed), checks each step and saves a
picture of it. With a name behind the folder it does one walk, `--list` prints the names: the
whole app in dark and light at three widths, the sizes of the interface, everything a reply can
hold (`rich-dark`), the newer parts of a layout (`pieces`: values that are set, drawings, lanes,
marks, timers), chats, pages, a long chat. CI runs every walk of the list as a job of its own
and keeps its pictures as `screens-<walk>`; a walk that did not get to its end fails the run.

## Sizes

The window's content is laid out at 100% and drawn at the person's size (`app/src/ui/scale.rs`), so
write every size in plain pixels: CSS `px`, `spacing`, `width_request`. No `pt`, `rem` or `sp`; give
`adw::Clamp` and `OverlaySplitView` the unit `Px`, and add breakpoints to the shell's bin, not the
window. A popover is its own surface: `.child(&scaled(&content))`. Never read the window's width.

## Groups

A page's sections are `Group`s with rows (`app/src/ui/group.rs`): ground `raised`, lines `track`, radius
14. The phone draws its groups on `surface`; here the side list and the panes are `surface` already.

## The chat's column

Everything in the chat shares one left and right edge: `rich::in_column` (up to `COLUMN` wide), and
`rich::in_lines` for running text, which starts at the same edge. Things side by side go into
`rich_draw::Columns`, which fills its rows evenly. `devshot/edges.rs` measures all of it.

`rubber::band(&scroller)` gives a page the spring at its ends. It moves only what is drawn.

## Pages and diagrams

A page the assistant wrote is drawn in WebKitGTK (`rich_page.rs`, rules in `core/src/rich_page.rs`) and
treated as hostile. It loads nothing but itself and `data:`: its policy says so, the engine's filter
says so again, and behind both is a proxy that leads nowhere. No storage, files, devices, windows,
downloads, dialogs or clipboard, and no message channel into the app. A link opens only after a press
and a question, https only. The engine's sandbox (bubblewrap) is tried first; without it no page is
drawn and the card says so. At most three run at once, near what is seen, and one that stops says so.

Mermaid is the phone's own copy (`app/src/main/assets/mermaid`), built into the program. A hidden view
of the same kind makes a picture of a diagram; one that cannot be drawn shows its source.

`HEARTH_WALK=pages` lets a page try all of it against a server that counts who calls.

## The Tracker

When the server offers `projectTracker`, a project's page leads with its Tracker board
(`GET /api/projects/:id/tracker`, rules in `core/src/tracker.rs`): a summary of how many
tasks sit in each of the five columns (Backlog, Ready, In progress, Review, Done) and how
many agents are running, then a group per column with its task cards — title, assignee,
model and checks, a blocked reason, and the running agent's step. A card opens a detail
view with its detail, checks, assignee, reviewer and history; Approve is shown only when
the task is in review, its checks are not failed, and a reviewer other than the assignee
is named. The board is read-only in v1: tasks cannot be moved or claimed here yet, and
Chats, Settings and the Changes/Checks/Ship panel work as before. With the flag off the
board is hidden entirely. In the side list a project's chevron expands up to five of its
most recent chats underneath it.

## The panel at the right

What a turn did is one line in the chat. It opens the steps in a panel at the right, where a page or
a diagram opened large gets a tab too (six at most; the one not looked at for longest goes first).
Beside the chat from about 1100 px of window at the current size, over it below that, and the whole
window when that is narrow.

| Key | Does |
|---|---|
| Ctrl+J | Opens or closes the newest steps |
| Ctrl+W | Closes the tab, while the panel has the focus |
| Escape | Closes the panel |
| Left, Right on its edge | Narrower, wider |
| Ctrl+wheel, + and −, 0 on a diagram | Larger, smaller, its own size; drag to move |

## Find in chat

Ctrl+F, or "Find in chat" in the menu under the chat's name. The bar stands in the place of the name. It
looks through all of the chat (`core/src/find.rs`, the same as the phone's, on
`docs/fixtures/find-in-chat.json`), from the newest match up. Searching all chats is Ctrl+K.

| Key | Does |
|---|---|
| Ctrl+F | Opens it, or goes back to its field |
| Enter, Ctrl+G | The match before (older) |
| Shift+Enter, Ctrl+Shift+G | The one after (newer) |
| Escape | Closes it; the page stays where it is |

## Files on a message
The + offers Photo and File; files can also be dropped on the chat or pasted. They go up in parts
while the message is written and go on after a break; a message waits for its files. A file is
read where it lies: one that changes meanwhile stops with a line that says so. What goes where is
in `core/src/attach.rs`, the drawing in `app/src/ui/attach.rs`.

## Changing a message and trying again
Beside each of your own messages, under the pointer and in its menu: "Change message" and "Try
again". The chat goes back to that message and on from there; "2 of 2" under it opens the versions
before in the panel, to read only. It asks first only where the old answer used a tool that may
have changed something (`core/src/again.rs`, `app/src/ui/again.rs`).

"Ask on the side" in the + asks about the chat without a trace in it. The answer comes in a tab of
the panel, or waits as a line above the message box (`core/src/side.rs`, `app/src/ui/aside.rs`).
All of this shows only when the server says the chat can.

## Connectors

The connectors of the server's Claude account, for each profile: Controls › Access, or the + of a
chat that runs on Claude. The rules are in `core/src/connectors.rs`, the page in
`app/src/ui/connectors_page.rs`. A switch moves at once and goes back when the server refuses it;
offline the last list is shown and nothing can be changed. A sign-in opens in the browser, only at
`https://claude.ai` or `https://claude.com` and only while Hearth is in front; back in the window
the connector is checked once. `HEARTH_WALK=connectors` walks through it against the pretend server,
which only notes the address and opens nothing.

## Dictation

The microphone in the message box, or Ctrl+D. Esc or the button again stops it. Words come while you
speak where the chosen model can do that, else after you stop. The model is chosen in Settings, for
each profile. A recording that could not be written down waits in its chat with "Try again" and
"Delete". The rules are in `core/src/dictation.rs`, `speech.rs` and `recordings.rs`; the sound comes
through libpulse (`app/src/mic.rs`), which PipeWire serves as well. `HEARTH_WALK=dictate` walks
through it with a tone in place of the microphone.

## Selecting and copying

One selection runs over the whole page of a chat (`app/src/ui/rich_pick.rs`); what the copied text
looks like is decided in `core/src/rich_copy.rs`. Every label is part of it by itself. In a new card:
give what only decorates the class `sign`, wrap what is drawn in `Whole` with its words, and say
with a class how the pieces of a box belong together (`c-pair`, `c-row`, `c-words`, `c-comma`,
`c-blocks`). The rich walk fails for any text that can be read but not picked, so add the card to
the pretend server's chat.

## Package

```sh
cd packaging && makepkg -f      # hearth-<version>-1-x86_64.pkg.tar.zst
```

Every package CI makes from a branch is a numbered test build, `0.1.0test57` (the number of the
workflow's run), and Settings > Update shows "Hearth 0.1.0, test build 57". pacman, the updater and
the installer all take a test build as older than the 0.1.0 released later, so that release is offered.

## Releases and updates

The phone app and this app share one repository. The phone's updater reads the release GitHub
marks as latest. Desktop releases therefore have their own tags, `linux-v<version>`, and are
created as not-latest by `.github/workflows/linux-release.yml`, so the phone never sees them.

The app's updater (Settings, last section) reads the list of releases and takes the newest that
has `hearth-<version>-1-x86_64.pkg.tar.zst` with a `.sha256` and that file's Ed25519 signature
(`.sha256.sig`) beside it. A release without a valid signature is never offered. Update downloads
the package, compares it with the signed sha256, and starts `/usr/lib/hearth/hearth-install`
(the `installer` crate) through pkexec, which asks for the password. That program copies the
package to a folder only root can write to, checks the signature again there, sees that it is
Hearth and newer than what is installed, and hands that copy to pacman.

The public key is one constant, `installer/src/key.rs`. While it is empty, the Update section says
that updates are not set up in this build and links to the releases. How to make the key:
`packaging/README.md`.

Tests use the pretend server as the release server (`HEARTH_DEV_RELEASES`, only read together
with `HEARTH_DEV_SERVER`); then a stand-in takes the place of the install command and nothing
is installed.
