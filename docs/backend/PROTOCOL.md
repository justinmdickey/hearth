# pi-gui wire protocol (daemon ⇄ client)

**Status:** v1, normative · 2026-10-21
**Executable form:** [`shared/`](../shared/src) (`@pi-gui/shared`) — zod schemas and inferred types. If this document and the schemas disagree, the schemas win.
**Companions:** [TECH-STACK.md §3.3](TECH-STACK.md) · [REQUIREMENTS.md §5–6](REQUIREMENTS.md) · [research/01 §2A](research/01-pi-protocol.md)

## The shape in five lines

- One WebSocket per client, JSON text frames, envelope `{ v: 1, seq, sessionId?, type, ... }`.
- Client frames always carry `id`; the daemon answers exactly one `result` per `id`.
- Session traffic is **pi's own RPC vocabulary**, wrapped, not re-modelled: `pi.command` / `pi.event` / `pi.response` / `pi.ui_request` / `pi.ui_response`.
- Everything pi lacks is daemon-level: `hello`, `sessions.*`, `pending_ui`, `files.*`, `git.*`, `health`, `error`.
- Sessions are addressed by **pi's session UUID**. Server file paths never round-trip through a client.

---

## 1. Envelope and correlation

| Field | Who | Meaning |
|---|---|---|
| `v` | both | Protocol version. Always `1`. A mismatch is fatal — close with `version_mismatch`. |
| `seq` | both | Per-connection, per-direction counter starting at `1`. A gap means frames were lost: re-attach with a cursor. It is **not** a cursor itself. |
| `type` | both | Message type (below). |
| `id` | client → daemon | Required on every client frame. Opaque; the daemon echoes it on `result` / `hello.ok`. |
| `sessionId` | both | Present on session-scoped messages only. pi's session UUID from the JSONL header. |

**Request/response.** Every client frame gets exactly one reply:

```jsonc
{"v":1,"seq":12,"type":"result","id":"r8","ok":true,"data":{ … }}
{"v":1,"seq":12,"type":"result","id":"r8","ok":false,"error":{"code":"blocked","message":"…"}}
```

`result.data` is not self-describing — its shape follows from the request `type` (`ResultDataSchemas` in `shared/src/messages.ts`). `hello` is the one exception: it is answered by `hello.ok`, which also echoes `id`.

A frame that fails schema validation is answered the same way it would be if it had parsed: `result { ok: false }` when its `id` can be recovered from the raw JSON (best-effort — the daemon just looks for a string `id` field), otherwise there is nothing to correlate to and the daemon pushes a bare `error` instead.

**Pushes** (`pi.event`, `pi.response`, `pi.ui_request`, `pending_ui`, `sessions.status`, `error`) carry no `id` and may arrive at any time, including between a request and its `result`.

**Framing.** One JSON value per frame, no trailing newline. The daemon's link to pi is LF-only JSON Lines and must use pi's `attachJsonlLineReader` — never Node `readline`, which also splits on U+2028/U+2029 (research/01 §1.1).

**WS close codes:**

| Code | Meaning |
|---|---|
| `4400` | `bad_request` — a protocol violation the daemon can detect at the transport level (e.g. a binary frame; text-JSON only) |
| `4401` | `unauthorized` — traffic before `hello`, or the upgrade itself failed auth |
| `4403` | `forbidden` |
| `4426` | `version_mismatch` — protocol `v` or pi version outside the supported range |
| `4500` | `internal` |
| `1012` | Daemon shutting down / restarting (standard "service restart"); reconnect with backoff. Daemons before 0.4.1 sent `1001`. |
| `1009` | Message too big — enforced by `ws`'s `maxPayload`, not application code |

---

## 2. Handshake

`hello` **must be the first frame**. Anything else before it is answered with `unauthorized` and the socket is closed.

```jsonc
→ {"v":1,"seq":1,"id":"r1","type":"hello",
   "clientVersion":"0.0.1",
   "capabilities":{"protocolVersions":[1],"reducedData":false,"wantsThinkingDeltas":true,"features":["ui2"]}}

← {"v":1,"seq":1,"id":"r1","type":"hello.ok",
   "daemonVersion":"0.0.1","piVersion":"0.84.3",
   "user":{"login":"user@github"},
   "workspaces":["/home/user/Dev"],
   "chatsDir":"/home/user/.pi/agent/pi-gui-chats",
   "assistantDir":"/workspace/assistant",
   "features":{"bash":false,"exportHtml":true,"fileSearch":true,"fileRead":true,
               "images":true,"notifications":true,"exposeSessionPaths":false,
               "permissionGate":true,
               "toolsProfiles":["full","readonly","plan","chat"],
               "chats":true,"toolsSwitch":true,"deltaCoalesceMs":50},
   "vapidPublicKey":"BN06..."}
```

- Authentication happened on the HTTP upgrade (Tailscale identity header, bearer token, or a session cookie from a password or Tailscale Identity (OIDC) login). `hello` does not carry credentials; `user.login` tells the client who the daemon thinks it is — for an OIDC session that is the mapped Tailscale login (e.g. `user@github`, with tsidp's `realishEmail` suffix undone).
  - The identity header (`Tailscale-User-Login` by default) is trusted **only** when the TCP peer is loopback — i.e. it really came from the local `tailscale serve` proxy, not from a client asserting its own header. Verified live: `tailscale serve` injects `Tailscale-User-Login` / `-Name` / `-Profile-Pic` on both plain HTTP requests and the WebSocket upgrade, and strips any client-supplied headers of those same names before forwarding.
  - The same `authenticate()` call guards the WS upgrade and every HTTP route (see "HTTP surface" in §10) — one rule, one place.
- `piVersion` below `MIN_PI_VERSION` (**0.84.3**) is refused: `toolcall_start` ids, streaming usage and the `message_update` delta break all land in 0.84.x (research/01 §9).
- `features` gates optional behaviour. **`hello.ok.features` is the single source of truth for gating** — a client reads it and nothing else (not a config file, not a build flag, not an inference from a failed request). A client must not send `bash` unless `features.bash` is true; the daemon refuses it either way.
  - `notifications` is `false` unless the daemon has an `ntfy` block configured. It advertises *server-side* fan-out only: a client's own Web Notifications (FR-N1/N2) are a client concern and are not gated by it.
  - `durableSessions` (issue #35) is `true` when the daemon runs the durable backend (`durable.enabled` in the config); absent or `false` otherwise. A client must not send `engine: "durable"` unless it is `true`; the daemon refuses it either way (`bad_request`).
- `workspaces` is the allowlist `sessions.create.cwd` is checked against.
- `vapidPublicKey` (issue #36) is the daemon's VAPID public key: the **65-byte uncompressed EC point** (`0x04 ‖ x ‖ y`), base64url (87 characters) — the shape `pushManager.subscribe({ applicationServerKey })` requires; the bare 64-byte `x ‖ y` is rejected by Chrome with "applicationServerKey is not valid". It is the same value `web-push` signs the VAPID JWT with. It is **optional** — absent on daemons older than web push, and a client then simply does not subscribe. The key is stable for the daemon's lifetime (generated once and persisted in the config volume); it is a public key, safe to expose.

---

## 3. Session lifecycle

```
sessions.list ──▶ pick ──▶ sessions.attach {since?} ──▶ (stream) ──▶ sessions.detach
      │                          ▲                                        │
      └── sessions.create ───────┘                                sessions.kill (stops pi,
                                                                  session file survives)
```

| Message | Result `data` | Notes |
|---|---|---|
| `sessions.list` | `{ sessions: SessionInfo[] }` | pi has **no** `list_sessions` command; the daemon scans `~/.pi/agent/sessions/**/*.jsonl` (FR-H2). Cheap; safe to poll on reconnect. For a **running** session, `name` and `firstMessage` come from the daemon's live view of that session, not from the file — see below. |
| `sessions.create` | `{ session: SessionInfo }` | `cwd` must be inside `workspaces`, else `forbidden`; it is optional only for `toolsProfile: "chat"` (anything else without one is `bad_request`). **Chats space:** a `chat` session always runs in the daemon-owned chats home (`hello.ok.chatsDir`, default `<piAgentDir>/pi-gui-chats`, created on demand) and any `cwd` the client sends for it is ignored; the chats home is not a workspace, so `build`/`readonly` sessions asking for it get `forbidden`, and it never appears in `workspaces.browse`. A session is a chat in the Chats sense when its `cwd` is `chatsDir` (a project session whose tools were switched off keeps its folder). `features.chats` says the daemon does all this; an older daemon omits it and still wants a workspace `cwd` for a chat. Optional `name`, `toolsProfile` (`full`/`plan`/`readonly`/`chat`; the UI calls them Build / Plan / Read-only / No tools). `plan` is the read-only tool allowlist plus planner instructions appended to pi's system prompt (`--append-system-prompt`, see `server/src/sessions/plan-prompt.ts`): the model investigates and answers a piece of work with a fenced ```` ```plan ```` block, one numbered step per line, which the web client renders as an editable plan card. An old daemon does not list `plan` in `features.toolsProfiles`, and clients then do not offer it, `model`, `thinkingLevel` (issue #239), `approvals` (`on`/`off`, issue #77), `scope` (`on`/`off`, issue #236), `engine` (`pi`/`claude-code`/`durable`, issue #35 — see below). `chat` spawns pi with `--no-tools`: no built-in, extension or MCP tools, just the model. The daemon records the profile per session (`<piAgentDir>/pi-gui-profiles.json`), re-applies it whenever pi is respawned for that session, and reports it as `SessionInfo.toolsProfile` (absent = `full`). Spawns a pi process. `model` is applied as a `set_model` immediately after spawn — no pi spawn/resume flag carries a starting model. `thinkingLevel` is applied as a `set_thinking_level` right after any `model`, so it lands on the chosen model; pi clamps a level the model doesn't support to the nearest one it does. `approvals: off` starts the session with the gate's state file written (the extension is still loaded, so a mid-session toggle back on works); when absent the daemon resolves it (per-project `approvals.json` override → its `default` → the daemon's master switch, on). Only applies at spawn — a later attach re-resolves from the file. `scope`, when absent, is resolved the same way from `scope.json` (per-project override → its `default` → the daemon's `pi.cwdScope` master switch, on): `on` loads the cwd-scope extension (pi) / scopes the conversation (durable) so the session may only work inside its cwd; `off` leaves it unscoped. v1 has no mid-session toggle — the mode is fixed at spawn and re-resolved from the file on the next open. |
| `sessions.attach` | `AttachSnapshot` | Subscribes this connection to the session's stream and returns everything needed to render it. Starts pi if it is not running. |
| `sessions.detach` | `{ sessionId }` | Unsubscribes. Does not stop pi. Idempotent: detaching a session this connection never attached still returns `{ sessionId }`, not an error. |
| `sessions.kill` | `{ sessionId, killed }` | Terminates the pi process. The JSONL file persists; the session can be attached again later. A session that is not currently running returns `{ sessionId, killed: false }` — not an error. |
| `sessions.rename` | `{ sessionId, name }` | Daemon issues `set_session_name` to pi *and* updates its index. |
| `sessions.delete` | `{ sessionId }` | Stops the session's pi process (if running) and removes its JSONL file. The session disappears from `sessions.list`; a later `sessions.attach` for it is a `not_found`. Deleting a session that is no longer in the index is a `not_found` too. The `sessions.changed` push follows, so other clients re-list. |
| `sessions.set_tools_profile` | `{ sessionId, toolsProfile }` | Switches a **project** session between `full` (Build), `plan`, `readonly` and `chat` (shown as "No tools" there), keeping the conversation. pi has no RPC for its tool set, so the daemon records the profile (`<piAgentDir>/pi-gui-profiles.json`; `full` clears the record) and restarts pi on the same session file, carrying attached clients across, like a model-config restart. Refused with `conflict` while the session is streaming or waiting on a dialog (the client disables its control in those states), `forbidden` for a session in the chats home (always no tools), `not_found` for an unknown session. A session with no process just records the profile for its next start. No-op when the profile is already in effect. Gated by `features.toolsSwitch`. |
| `sessions.set_approvals` | `{ sessionId, approvals }` | Flips the permission gate of a live session (issue #77 follow-up); `approvals` is `on`/`off`. No attach needed — the daemon starts the session if it is not running. The gate extension is loaded for every session the master switch allows; the per-session mode is a state file the extension re-reads on every tool call, so the flip applies to the very next command, no respawn. `off` writes the file, `on` removes it; when the session dies the file goes with it and the next open re-resolves from `approvals.json`. Unknown session → `not_found`. |

`AttachSnapshot`:

```jsonc
{"sessionId":"01a01d7b-…",
 "entries":[ /* SessionEntry[] — after `since`, or the whole session */ ],
 "leafId":"def456",
 "state":{ /* pi get_state, server paths stripped */ },
 "pendingUi":[ /* unanswered dialog requests */ ],
 "queue":{"steering":[],"followUp":[]},
 "status":"idle",
 "replacedHistory":false}
```

**Listing a running session tells the truth, not the file.** The scan is a parse of each JSONL plus an mtime cache, and pi buffers its writes — so a session that was just created with a `name`, or just prompted, lists as untitled with an empty `firstMessage` for as long as the write is in flight, while `get_state` on that very session already knows the name. For any session the daemon currently holds a process for, `name` comes from pi's live `get_state.sessionName` (kept current by `session_info_changed`) and `firstMessage` from the first user message the daemon has seen, with the on-disk values as the fallback. The cache is invalidated on create, rename, `session_info_changed` and `agent_settled`, so the next `sessions.list` after anything interesting is a fresh scan.

**`SessionInfo.approvals` says whether the session is gated** (issue #77): `on` — the permission-gate extension is loaded and its state file says ask (dangerous bash and `git push` ask first); `off` — the state file says pass. For a running session it is the live mode, mutable mid-session via `sessions.set_approvals`; for one without a process it is what the next open would get (the resolution above). The UI shows it in the status bar — where it is a toggle — and on the new-session page, so a missing approval card is never a mystery.

**`SessionInfo.scope` says whether the session is cwd-scoped** (issue #236): `on` — file tools (`read`/`write`/`edit`) are blocked from paths outside the session's cwd, and `bash` is blocked when it names an outside path that is not under an allowlisted system prefix (`/usr`, `/tmp`, `/app`, `~/.tools`, `~/.pi/agent`, …; other sessions' transcripts and the daemon config are denied even though an allow prefix contains them). Both engines block rather than ask — a scope boundary is a hard default, and the durable engine has no approval UI — and the block reason tells the model the session's directory and how to get out (a session with scope off). `off` — the session may work anywhere (the assistant). For a running session it is the live mode; for one without a process it is what the next open would get. The UI shows it in the status bar (a lock, indicator only — v1 has no toggle) and on the new-session page.

**The assistant home** (issue #238): `hello.ok.assistantDir` (default `/workspace/assistant`, override `PI_HOST_ASSISTANT_DIR`) names the always-on "main brain" session's cwd. Unlike the chats home it is a normal workspace cwd — a session created there is a regular session, scope off and gate off via the config files (`scope.json` / `approvals.json`), so the client sends no special flags, just the cwd. The PWA pins an "Assistant" entry that opens the singleton assistant session (a live one, else the most recent resumable one, else creates one); the daemon does not enforce the singleton — the client does. An older daemon omits `assistantDir` and the client hides the entry.

**One pi process per session file, always.** pi does not lock session JSONL; two writers corrupt it (research/01 §3.5). The daemon holds the mutex, so several clients may attach to the same session and all see the same stream (FR-H7).

### The durable engine (issue #35)

`sessions.create` accepts `engine: "pi" | "claude-code" | "durable"` (absent = the daemon's default engine — `durable` when the backend is enabled and `durable.defaultEngine` is not `pi`, else `pi`; `claude-code` is implied by a `claude-code` model, as before; `engine: "pi"` opts out of the durable default). `durable` runs the session in the **durable backend**: one in-process Pi Durable harness per daemon, one conversation per session, checkpointed to a SQLite file on the persistent volume. Gated by `features.durableSessions`.

- **No child process.** A durable session is a conversation in the daemon's own process; `sessions.kill` detaches the watch, the conversation stays in storage, and a later `sessions.attach` re-attaches the same conversation (same id). That is the feature: a durable session survives a daemon restart — the daemon reopens the same storage file and the conversation is still there — with no client action.
- **Session identity.** The wire `sessionId` is the conversation id (a small integer, stringified). `SessionInfo.path` is `durable:<id>`; there is no session file, so `exposeSessionPaths` never names one and `sessions.delete` is refused with `bad_request` (the conversation is deleted out of band, not through the wire).
- **Streaming.** Durable commits whole messages (plus a throttled partial of the in-flight assistant message), so the daemon synthesises the event stream from conversation-view diffs: `entry_appended`, `message_start`/`text_delta`/`message_end`, tool execution, run start/settle, queue and compaction all map onto the same event names a pi session produces. No token deltas — the partial is throttled, and a replaced partial (a retry) re-baselines instead of deltaing. `message_update` deltas therefore arrive in coarse steps, not per token.
- **Queue.** `prompt` while a run is active steers it (`whenBusy: "steer"`); a `followUp` waits for the boundary. `pi.inbox` maps onto the queue shape; `clear_queue` aborts each queued submission.
- **Model.** `set_model` configures the conversation; `get_available_models` is the full pi-ai catalog (the `ModelRuntime` the daemon already resolves models through), so the model picker needs no durable-specific UI. `set_thinking_level` configures the conversation's thinking level.
- **No extension UI.** Durable sessions have no `extension_ui_request` (no permission gate, no extension dialogs); `sessions.set_approvals` is refused with `bad_request`. The permission gate is a pi-extension concern and does not apply to the in-process harness. cwd-scope does apply: the backend installs a scope extension in the harness registry, and a scoped conversation's out-of-bounds tool calls come back as error results (the durable equivalent of a `tool_call` block); the mode is stored on the conversation (survives a restart) and re-resolved from `scope.json` on every open.
- **Unsupported commands.** Durable sessions answer the same command surface a pi session does, but commands with no durable equivalent (`new_session`, `cycle_model`, `bash`, `export_html`, `switch_session`, `fork`, …) return `success: false` with an explanatory error, like the Claude Code bridge does.

---

## 4. Reconnect and replay

Entry ids are durable cursors — stable across pi restarts and client restarts. `seq` is not; discard it on reconnect.

**Algorithm (client):**

1. Persist, per session, the id of the last entry you applied (`lastEntryId`) and the last `leafId` you saw.
2. On reconnect: `hello`, then `sessions.attach { sessionId, since: lastEntryId }`.
3. Apply `entries` in order. If `replacedHistory` is `true`, **discard your transcript first** — the cursor could not be honoured (unknown id, or it fell out of the daemon's buffer) and `entries` is a full replacement. If it is `false`, `entries` is exactly the delta after the cursor and your in-memory transcript stays authoritative: merge, never drop.
4. A `fork` arrives as `replacedHistory: true` — your cursor is not on the new branch, pi refuses it, and the daemon refetches the whole history. Do **not** try to detect a branch move from `leafId`: a changed leaf with an empty delta is the ordinary "nothing new since the cursor" case. The stored `leafId` only refreshes from snapshots, so it is expected to lag behind a session that has had turns; `lastEntryId` is the cursor, `leafId` is informational. (The old "leaf changed ⇒ rebuild" rule blanked real sessions: re-attach after any turn saw a newer leaf and an empty delta and discarded the transcript.)
5. Adopt `pendingUi`, `queue` and `status` wholesale — they are authoritative, not deltas.
6. Resume rendering live `pi.event` frames.

**Algorithm (daemon):** keep a per-session ring buffer keyed by entry id. On `attach { since }`, serve from the buffer when it covers `since`; otherwise call pi's `get_entries { since }`; if pi answers `success:false` (unrecognised id), call `get_entries` with no cursor and set `replacedHistory: true`.

**Find in chat** needs nothing of its own from the server: the apps search on the device. A phone that holds only a part of a long chat asks once for all of it (`pi.command` with `get_entries` and no cursor, one page) when the search is opened, and does not say "No matches" before that is there. The matching is tested in both apps against `docs/fixtures/find-in-chat.json`.

### Synthesized `entry_appended` (the cursor would otherwise never move)

**pi 0.84.3 does not emit `entry_appended` during a turn.** A 90-frame capture of a real session (`web/test/fixtures/pi-session.jsonl`) contains zero of them; entries only ever arrive by asking `get_entries`. Taken literally that breaks the algorithm above: a client's `lastEntryId` stays `null` for the life of the session, so every reconnect is a full-history `replacedHistory` rebuild.

The daemon closes the gap. After each event that can have written entries it calls `get_entries { since: <its own cursor> }` and pushes **one `pi.event` per new entry**, shaped exactly like pi's own `entry_appended`, with `synthesized: true` on the envelope:

```jsonc
← {"v":1,"seq":42,"type":"pi.event","sessionId":"01a01d7b-…","synthesized":true,
   "event":{"type":"entry_appended","entry":{"type":"message","id":"jkl012","parentId":"ghi789", …}}}
```

- **When.** `agent_settled`, `compaction_end`, `session_info_changed`. That is the minimal correct set: `agent_settled` is the end of a turn (`agent_end` is not — §7), `compaction_end` writes the compaction entry, and `session_info_changed` is what `set_session_name` (and therefore `sessions.rename`) produces. `message_end` is deliberately excluded — every entry it covers is covered again by the `agent_settled` that follows, so polling there buys latency at the cost of an RPC round trip per message.
- **Ordering.** The causing event is delivered first; the synthesized entries land behind it, before the `sessions.status` push (§7 "Ordering", C4).
- **No duplicates, ever.** The daemon remembers every entry id it has put on the wire by *any* route — an `AttachSnapshot`, pi's own `entry_appended` if a future version emits one, or a previous synthesis. `sessions.attach { since }` seeds that set from the entries it returns and moves the cursor to the returned `leafId`, so replay and synthesis cannot overlap. An unusable cursor (a `fork` moved the leaf) falls back to a full `get_entries`, and the same set keeps the push down to what is genuinely new.
- **Client rules.** `synthesized` is **information, not a branch**: treat a flagged event exactly like a real one. Advance `lastEntryId` from it, and rely on your own merge identity (`<role>:<message.timestamp>`, tool results by `toolCallId`) for the case where the entry restates a message you already streamed — which is the normal case, not the exception.

**What is *not* replayed:** in-flight `message_update` deltas. Deltas are transient; the authoritative record is the `message` entry that lands in the session file. A client that reconnects mid-stream sees the settled message via entries and then resumes deltas from wherever the stream is.

---

## 5. How pi traffic is wrapped

| Direction | Type | Payload |
|---|---|---|
| client → daemon | `pi.command` | `command`: a pi `RpcCommand`, verbatim, **including pi's own `id`** |
| client → daemon | `pi.ui_response` | `response`: a pi `extension_ui_response` |
| daemon → client | `pi.event` | `event`: a pi event (`JsonAgentSessionEvent`), plus optional `coalesced` count and `synthesized` flag (§4) |
| daemon → client | `pi.response` | `response`: a pi `RpcResponse`, plus optional `origin` |
| daemon → client | `pi.ui_request` | `request`: a pi `extension_ui_request` |

**Two ids, two jobs.** The envelope `id` correlates the client's request with its `result`. `command.id` is pi's own and is preserved end-to-end, so a client that also tracks pi ids (e.g. to match `bash_execution_update`, the only event that carries one) can do so. If a client omits `command.id`, the daemon injects one.

**Three ids, actually — `command.id` is namespaced on the pi wire.** `command.id` is *client*-chosen, and two connections routinely pick the same one (`c1`, `c2`, … is the obvious scheme). One pi process serves them all, so unqualified ids would collide inside pi's own correlation map. The daemon therefore rewrites the id it sends to pi as:

```
<connectionId>:<clientCommandId>          e.g.  8f2c1e40-…-000a:c7
```

and maps it back before the response reaches anyone: the issuing client's `result` and every `pi.response` push carry the **client's original `command.id`**, never the namespaced form. The namespaced id is an internal detail of the daemon↔pi link and never crosses the client wire.

**Where a pi response lands.** The pi response for a forwarded command comes back to the *issuing* client as `result { ok: true, data: { response } }`. Every *other* attached client gets the same response as a `pi.response` push, so a second device's model picker or queue view stays correct (FR-H7).

That push carries `origin: { connectionId }`, naming the connection that issued the command:

```jsonc
← {"v":1,"seq":19,"type":"pi.response","sessionId":"s1",
   "origin":{"connectionId":"8f2c1e40-0000-4000-8000-00000000000a"},
   "response":{"id":"c7","type":"response","command":"set_model","success":true,"data":{ … }}}
```

- `(origin.connectionId, response.id)` is the only pair a client can correlate on; `response.id` alone is not unique across the session.
- A `pi.response` is **never** the answer to the receiving client's own request — that always arrives as a `result` keyed by the envelope `id`. A client that sees its own `command.id` come back as a push is looking at *someone else's* identically-named command.
- `origin` is **absent** on a response to a command the daemon itself issued (`sessions.rename`'s `set_session_name`, attach's internal calls).
- A client that cannot use a foreign response should ignore it. The safe rule: key off `response.command`, adopt what is genuinely shared session state (`get_state`, and invalidating per-model caches on `set_model` / `cycle_model`), and drop the rest — the interesting consequences arrive as events anyway.

This holds even when pi itself refuses the command: a client `pi.command` that pi answers with `success: false` still comes back as `result { ok: true, data: { response } }` — the round trip to pi succeeded, pi just said no. The envelope-level `pi_error` code (§9) is reserved for commands the **daemon** issues on a client's behalf, not for pi's own refusals of a client-sent `pi.command`: `sessions.rename`'s `set_session_name`, and `sessions.attach`'s internal `get_entries` / `get_state` calls.

**Delta coalescing (FR-H4).** The daemon may merge consecutive `text_delta` / `thinking_delta` events that share a `contentIndex` inside a ~50 ms window (`features.deltaCoalesceMs`). The merged frame has the **same shape**: `delta` is the concatenation, `usage` is the newest one, and `coalesced` on the envelope carries how many source events were merged. Clients need no special case: `canCoalesce`/`coalesce` in `@pi-gui/shared` are the reference implementation. Never merge across `contentIndex`, across kinds, or across a non-delta event.

**Client contract for streaming** (unchanged from pi, research/01 §2A.6):

- Assemble partials yourself from `message_start` + deltas keyed by `contentIndex`; `message_update` carries **no** cumulative message since pi 0.84.0.
- `message_end.message` is authoritative — reconcile against it.
- How fast the model writes (cases for both apps: `docs/fixtures/speed.json`). A turn's average is the `usage.output` of its messages over the time they took to write, without the wait for their first token. The number shown meanwhile is an estimate from how much text there is.
  - With `features.liveSpeed: 1` in `GET /api/server-info` the durable engine says how much. `{"type":"message_progress","chars":1840,"ms":9200}` comes at most four times a second while a message is written: everything in it so far (text, thinking and tool arguments, without the words; a character of Chinese, Japanese or Korean counts for three), and the time since the first of it. The count only grows; one that is smaller belongs to another attempt or message. It is sent once to whoever is attached, never replayed and never stored, and it changes nothing in the chat: do not redraw for it. `message_end` then has `"generatingMs":9310` beside `message`, the time the model wrote on it; it is missing when that is not known.
  - Without them (an older server, the Claude Code engine) the apps go by when the deltas arrive, and take each message from its first content to its `message_end`. An older durable engine sends no deltas for thinking and tool arguments, so there is no live number while it writes those.
- `message_start` / `message_end` fire for **user** messages too. Filter on `message.role`.
- `tool_execution_update.partialResult` is cumulative, not a delta: replace, don't append.
- `agent_end` is not the end. `agent_settled` is.
- Unknown event types, entry types and delta kinds must render as "unknown" and never throw (FR-V8). The schemas parse them into loose objects on purpose. pi 1.0.4's session entries also include system-role `message` entries (the prompt/tool loadout and its mid-conversation patches: `sections`, `toolsAdded`, `toolsRemoved`), `usage` entries (model-attributed non-assistant usage, e.g. `kind: "cache_warm"`), and `context_edit` entries (append-only edits that omit or replace one earlier entry in model context); all three are typed in `@pi-gui/shared`.

**Server paths are scrubbed.** The daemon strips or rewrites `sessionFile`, `fullOutputPath` and `export_html`'s `data.path` before forwarding (FR-H6). `SessionInfo.path` is present only if `features.exposeSessionPaths` is true, and is informational — commands address `sessionId`.

---

## 6. Extension UI flow (approvals)

This is the only interactive channel pi has, and the whole approval story rides on it (research/01 §4.3).

```
pi ──extension_ui_request──▶ daemon ──┬── pi.ui_request ──▶ client A
   (agent BLOCKED)                    ├── pi.ui_request ──▶ client B
                                      └── mirrors it in `pendingUi`
                                                 ▲
client B ──pi.ui_response──▶ daemon ─────────────┘  first answer wins
   └─▶ result{ok:true,data:{accepted:true}}
       pending_ui push to A and B (reason:"answered")
pi ◀── extension_ui_response ── daemon
```

Rules:

1. **Dialogs** (`select`, `confirm`, `input`, `editor`) block pi until answered. **Fire-and-forget** (`notify`, `setStatus`, `setWidget`, `setTitle`, `set_editor_text`) never expect a response — render or ignore.
2. `extension_ui_request` is delivered to clients only as `pi.ui_request`. Even though it arrives on the same pi stdout stream as everything else, it is never additionally re-emitted as a `pi.event` — one event, one wire representation.
3. The daemon **mirrors** every unanswered dialog request. A client that connects late gets them in `AttachSnapshot.pendingUi`; changes arrive as `pending_ui`, which is always the **full** current set (idempotent).
4. **Any attached client may answer. First answer wins.** A later answer for the same request id is answered `result { ok: false, error: { code: "not_found" } }` and the client drops its dialog. Clients must not assume their own answer was the winning one — wait for the `pending_ui` push.
5. `timeout` (ms) is pi's own auto-resolve. pi resolves a timed-out dialog **itself**, silently — it does not notify the daemon over the RPC link when this happens. So the daemon runs its own expiry sweep, arming a timer per dialog for pi's `timeout` + 500 ms (grace for pi's own resolution to land first); if the dialog is still open when the timer fires, the daemon drops it and pushes `pending_ui` with `reason: "timeout"`. For the client this is still just a display hint — it never has to enforce `timeout` itself, only render the countdown if it wants to.
   - **`editor` is the exception: it never carries a `timeout` and is never swept.** An editor dialog is a human writing prose, which takes as long as it takes; expiring it would throw the text away. It stays in `pendingUi` — and the session stays `needs_input` — until it is answered or cancelled. A client must therefore not render a countdown for `editor`, and must not assume every dialog eventually resolves itself.
   - **`select` may carry optional display hints** (`default`, `kind`, issue #123): `default` is a numeric option index or a string option label, `kind` a string label. Both tell the client which option pi's timeout auto-resolves to, so the countdown can read "allows in N s" vs "blocks in N s" and the client may use the hinted option as its primary button. The daemon ignores both; the wire format is otherwise unchanged (both are optional on a loose object).
6. Answer shapes are pi's: `{value}` for select/input/editor, `{confirmed}` for confirm, `{cancelled: true}` for any dialog.
7. While any dialog is pending, session status is `needs_input` and notifications fire even for a session the user is not looking at (FR-N1/N2).
8. **A Hearth approval is a `confirm` whose `message` is the exact thing that runs**, whole: the command, the file call, the Home Assistant call with all its data. It is never a paraphrase and never cut silently. Servers after 0.26.0:
   - `message` carries up to 10,000 characters. Anything longer is **not asked about**: the tool call fails with a message telling the model to split it or put it in a file. (Before, `message` was cut at 2,000 characters while the whole command ran.)
   - Additive fields on the request, also on `GET /api/brain/approvals`: `truncated` (boolean; true = `message`/`detail` is NOT the whole thing) and `detailLength` (characters of the whole thing), plus `tool` and `risk` on the `confirm`. Older clients ignore them. A server that sends neither is an older one.
   - **Client rule: no Allow when `truncated` is true.** Otherwise Allow works at once, however long the `message` is, and a box that shows only part of the `message` says how many more lines there are. The whole `message` can always be read in the chat. Deny is always offered. Draw `message` as plain monospace text with line breaks kept and control or direction-changing characters made visible.
   - `title` is a headline only ("Hearth wants to: …", cut at 300 characters with a visible "…"). Never show it as if it were the command.
   - Additive: `connector` when a connector of the Claude account asks (see "Connectors"). Its tool can have any name, `bash` too: never draw it as the shell.
   - The ntfy push for an approval says only that one is waiting. It never carries the title or the message.

---

## 7. Status derivation

Precedence, evaluated in this order (`deriveSessionStatus` in `@pi-gui/shared`):

| Status | Condition |
|---|---|
| `needs_input` | ≥ 1 **dialog** extension UI request is pending. Wins over everything — pi's agent is blocked. |
| `streaming` | Between `agent_start` and `agent_settled`. Also entered by `compaction_start`, `auto_retry_start`, `summarization_retry_attempt_start`. |
| `error` | The last run ended in an error (assistant `stopReason: "error"`, `auto_retry_end.success: false`, `compaction_end` with `errorMessage`, or the pi process died) and nothing has superseded it. |
| `idle` | Otherwise. |

`running` (a pi process is alive) is **orthogonal** to `status`: a session can be `idle` and not running, or `needs_input` and running. Transitions are pushed as `sessions.status` to *every* connection, attached or not — that is what drives sidebar badges (FR-S5).

`agent_end` must never be treated as settled: retry, compaction and queued follow-ups continue after it.

**`AttachSnapshot.status` wins over `state.isStreaming`.** The snapshot carries both: `status` is the daemon's derived wire value (the table above), and `state` is pi's raw `get_state`, which has its own `isStreaming` / `isCompacting` booleans. They can legitimately disagree — `get_state` knows nothing about pending dialogs, so a session blocked on an approval reports `isStreaming: true` while `status` correctly says `needs_input`, and the two calls are made a moment apart so either can be the staler one. Render `status`. `state.isStreaming` is for detail views ("is a turn in flight at all"), never for the badge.

The table above is the wire contract (`needs_input > streaming > error > idle`), not an implementation detail: pi core's own internal buffer status (`EventBuffer.status`) ranks `error` ahead of `streaming`, which is the wrong precedence to show a client — a session mid-retry after one error is still `streaming`, not `error`. The hub re-derives the wire value from `deriveSessionStatus` on every change rather than forwarding `buffer.status` as-is.

**Ordering.** The pi event that causes a status change is always delivered before the `sessions.status` push it triggers. The daemon defers every status push by one microtask (`queueMicrotask`) so that a causal event — `agent_settled`, an exit, a pending-UI change — reaches the client first and the derived status second, matching the sequencing in §11.1.

**`sessions.changed` — the list is stale, re-list.** The sessions list is a per-connection snapshot: a client calls `sessions.list` once per connection (the hello handler) and patches create/rename/kill locally. A session created on another device, an auto-generated title, and the reorder-by-last-activity all freeze until the socket drops. The daemon emits a `sessions.changed` push — envelope only, no payload — to every connection, debounced ~500 ms, whenever the listing is invalidated (a session is created, renamed, killed, auto-titled, or a turn settles and reorders the list). The client answers it with a plain `sessions.list`; diffing is out of scope, a full re-list is fine (issue #41).

---

## 8. Command policy — what a client may send inside `pi.command`

`direct` = forwarded verbatim · `mediated` = daemon rewrites the command and/or response · `gated` = requires the matching `features` flag · `blocked` = always refused with `blocked`.

| pi command | Policy | Why |
|---|---|---|
| `prompt`, `steer`, `follow_up`, `abort`, `clear_queue` | direct | Core loop. `prompt` **must** set `streamingBehavior` while streaming or pi rejects it. `prompt`/`steer`/`follow_up` responses carry `data.disposition` (`"handled"` \| `"queued"` \| `"started"`, pi 0.89.0) — what pi did with the submitted input; `"handled"` means an extension/input handler consumed it and no run started. `clear_queue` (pi 0.84.4) removes the entire steering and follow-up queues and returns `data: { steering: string[], followUp: string[] }` — the cleared text, for re-inserting into the composer. |
| `abort_retry` | direct | |
| `get_state`, `get_messages`, `get_entries`, `get_tree`, `get_last_assistant_text`, `get_fork_messages`, `get_commands` | direct | Read-only. `get_state`'s `sessionFile` is stripped on the way back. |
| `set_model`, `cycle_model` | direct | |
| `get_available_models` | mediated | Response carries `baseUrl`/`headers` per model — internal endpoints. The daemon redacts them unless configured otherwise (research/01 §5.1). Needs a session; use `models.list` (§10) when there is none yet. |
| `set_thinking_level`, `cycle_thinking_level`, `get_available_thinking_levels` | direct | Levels are per-model; never hardcode the enum client-side (FR-M2). |
| `set_steering_mode`, `set_follow_up_mode` | direct | |
| `compact`, `set_auto_compaction`, `set_auto_retry` | direct | |
| `get_session_stats` | mediated | `sessionFile` stripped. |
| `fork` | direct | Moves the leaf inside the same session file; daemon re-emits `sessions.status`. |
| `clone` | mediated | Creates a **new** session file, but pi 0.84.3's response carries only `{cancelled}` — no new path or id. The daemon cannot hand back the clone's `sessionId` from this call; instead it invalidates its listing cache, and the client must re-run `sessions.list` to find the clone. |
| `set_session_name` | mediated | Prefer `sessions.rename`. Sent directly, the daemon still intercepts it to update its index. |
| `export_html` | mediated | `outputPath` is a **server** path and is never forwarded raw: a client-supplied `outputPath` is rejected (`forbidden`), the daemon picks a path under its own temp dir and rewrites `data.path` into a download handle (FR-H6). The handle is an opaque `GET /download/<uuid>` — no file extension in the URL; the real filename travels only in the `Content-Disposition` header when the client fetches it. |
| `bash`, `abort_bash` | gated | Client-initiated shell, outside the agent loop and outside the permission-gate extension. Off unless `features.bash`; then `forbidden`/`unsupported`. |
| `new_session` | **blocked** | Swaps the session out from under the process registry. Use `sessions.create`. |
| `switch_session` | **blocked** | Takes an arbitrary absolute path — bypasses the workspace allowlist and the one-process-per-file mutex (research/01 §9 #13). The daemon attaches sessions by spawning a process per file instead. |

`isClientSendablePiCommand(type, features)` in `@pi-gui/shared` is the executable form of this table.

---

## 9. Error codes

Returned as `result.error` or pushed as `error`.

| Code | Meaning | Client action |
|---|---|---|
| `bad_request` | Envelope or payload failed validation. `details` carries the zod issue tree. | Bug — log it. |
| `unauthorized` | Missing/invalid identity or bearer token, or traffic before `hello`. | Re-auth; do not retry blindly. |
| `forbidden` | Allowed client, refused target: `cwd` outside the allowlist, a path escaping the session cwd, a server path in a client payload. | Show the reason; do not retry. |
| `not_found` | Unknown `sessionId`, entry id, file, or an already-answered UI request. | Refresh `sessions.list` / drop the dialog. |
| `conflict` | Session already owned by another pi process. | Offer `sessions.kill`. |
| `not_attached` | Session-scoped frame for a session this connection has not attached. | `sessions.attach`, then retry. |
| `blocked` | pi command a client may never send (see §8). | Bug — log it. |
| `unsupported` | Feature disabled on this daemon, or an unknown message type. | Hide the affordance. |
| `version_mismatch` | Protocol `v`, or pi version, outside the supported range. | Show an upgrade prompt; stop reconnecting. |
| `pi_error` | pi answered `success: false`. `message` is pi's `error` string verbatim. | Surface it to the user. |
| `pi_unavailable` | pi is starting, dead or crashed. | Show it; re-attach with backoff. |
| `timeout` | The daemon gave up waiting for pi. | Retry once. |
| `payload_too_large` | Prompt, image or file over the configured limit. | Show the limit. |
| `internal` | Daemon bug. | Report. |

---

## 10. Message index

**Client → daemon** — all carry `id`: `hello`, `sessions.list`, `sessions.create`, `sessions.attach`, `sessions.detach`, `sessions.kill`, `sessions.rename`, `sessions.delete`, `sessions.set_approvals`, `sessions.set_tools_profile`, `pi.command`, `pi.ui_response`, `files.search`, `files.read`, `files.list`, `git.status`, `git.diff`, `models.list`, `workspaces.browse`, `workspaces.mkdir`, `workspaces.clone`, `config.read`, `config.write`, `health`.

**Daemon → client**: `hello.ok`, `result`, `pi.event`, `pi.response`, `pi.ui_request`, `pending_ui`, `sessions.status`, `sessions.changed`, `error`.

### `workspaces.browse` — picking a cwd deeper than a root

`workspaces.browse { path }` → `{ path, parent, entries: [{ name, path }], truncated, branch }`. Lists the immediate subdirectories of an absolute `path` (dotfiles and `node_modules` skipped, sorted, at most 500 with `truncated: true` past that). `path` must resolve inside a configured workspace root — the same check `sessions.create.cwd` gets — else `forbidden`; `parent` is the directory above, or `null` when stepping up would leave every root. `branch` is the directory's current git branch (`git rev-parse --abbrev-ref HEAD`, `"HEAD"` when detached), or `null` when it is not a git work tree — a missing `git` or a timeout also answer `null`; it is absent on daemons older than the field, which a client treats as "no branch to show". Needs no session. This is how the new-session sheet lets a cwd be chosen below `hello.ok.workspaces` without the client ever guessing at paths (FR-S2, FR-H6); the new-session page reuses the round-trip to validate the chosen folder and show the resolved path and branch before a session exists (issue #122).

### `workspaces.mkdir` — a greenfield directory (FR-S2)

`workspaces.mkdir { path }` → `{ path }`. Creates the directory at absolute `path`, one level only: the parent must already exist and be inside a configured workspace root (the same check `sessions.create.cwd` gets, applied to the parent's REAL path so a symlinked subdirectory cannot redirect the mkdir outside the allowlist), and the name may not be a dotname or `node_modules` — mirroring what `workspaces.browse` lists. `forbidden` outside the allowlist, `conflict` when the directory already exists, `bad_request` for a missing parent or a rejected name. Needs no session. This is the folder browser's "new folder" row: the created directory becomes the cwd a new session starts in, for greenfield projects (FR-H6).

### `workspaces.clone` — a repository into the workspace (issue #82)

`workspaces.clone { url, path, name? }` → `{ path }`. Runs a bounded `git clone` (2 minutes) of `url` into `<path>/<name>`: `path` must exist and resolve inside a configured workspace root (the same check `sessions.create.cwd` gets, applied to the REAL path so a symlinked directory cannot redirect the clone outside the allowlist), `name` is one `workspaces.browse` would list (defaulting to the repository's basename, `.git` stripped), and the target must not already exist — `conflict`, never overwritten. `forbidden` outside the allowlist, `bad_request` for a missing parent or a rejected name; a failed clone removes the partial directory and answers with git's stderr (`timeout` when the 2-minute bound trips). Needs no session. This is the folder browser's "clone repo" row: the cloned repository becomes the cwd a new session starts in (FR-H6).

### `config.read` / `config.write` — the settings editor (FR-S3)

`config.read { file, sessionId? }` → `{ file, label, exists, content, mtime, appliesTo }`; `config.write { file, sessionId?, content, ifMtime? }` → `{ file, mtime }`. `file` is one of a fixed set of keys — there is no free path form (FR-H6):

| `file` | Location | `appliesTo` |
|---|---|---|
| `models` | `~/.pi/agent/models.json` | `next-model-list` — pi re-reads it on `get_available_models` |
| `settings` | `~/.pi/agent/settings.json` | `new-sessions` |
| `agents` | `~/.pi/agent/AGENTS.md` | `new-sessions` |
| `project-agents` | `<session cwd>/AGENTS.md` | `new-sessions` |
| `compaction` | `~/.pi/agent/pi-gui/compaction.json` | `new-sessions` |
| `mcp` | `~/.pi/agent/mcp.json` | `new-sessions` — pi's MCP servers (issue #71) |
| `approvals` | `~/.pi/agent/pi-gui/approvals.json` | `new-sessions` — the permission gate: `{ default?: bool, projects?: { <dir>: bool } }` (issue #77) |
| `scope` | `~/.pi/agent/pi-gui/scope.json` | `new-sessions` — cwd-scope, same shape as `approvals` (issue #236) |
| `approval-rules` | `~/.pi/agent/pi-gui/approval-rules.json` | `immediately` — the gate's "Always allow" list: `{ allow?: string[] }` (issue #77) |
| `env` | `~/.config/pi-host/env` | `new-sessions` — re-read every time the daemon spawns a pi |

The `~/.pi/agent` and env-file locations are the daemon's `paths.piAgentDir` / `paths.envFile`. `label` is the display form (`~/.pi/agent/models.json`), never the raw absolute path. A missing file is not an error: `exists: false, content: "", mtime: null`. `project-agents` is the one session-scoped key: `sessionId` must name a session this connection has attached (`not_attached` otherwise) and its cwd must still pass the workspace allowlist (`forbidden`).

**Writes are whole-file replacements, validated before anything touches disk**, then written atomically (temp file + rename, `0600` for `env`, `0644` otherwise). `bad_request` when: `models` / `settings` / `compaction` / `mcp` / `approvals` / `approval-rules` is not a JSON object; `models` has no `providers` map (`{ providers: { <name>: { baseUrl?, api?, apiKey?, models?: [{ id, … }] } } }`, extra keys allowed); `compaction` is not `{ model: "provider/id", maxTokens?: positive int }`; `mcp` is not `{ mcpServers?: { <name>: { … } } }` (the per-server shape is pi's own and is kept loose — unknown fields round-trip); `approvals` is not `{ default?: bool, projects?: { <dir>: bool } }` (strict — unknown keys are refused); `scope` is not the same shape; `approval-rules` is not `{ allow?: string[] }`; an `env` line is not blank, a `#` comment, or `KEY=value` with `KEY` matching `[A-Z_][A-Z0-9_]*` (a leading `export ` is tolerated).

**Optimistic concurrency.** Pass the `mtime` from the last `config.read` as `ifMtime` (`null` for "the file did not exist"). If the file's current mtime differs — including "exists now but you saw `null`" and "you saw an mtime but it is gone" — the write is refused with `conflict` and nothing is written; re-read and retry. Omit `ifMtime` to overwrite unconditionally.

**`env` never leaks secrets.** On read every `KEY=value` line comes back as `KEY=<redacted>` (`REDACTED_VALUE` in `@pi-gui/shared`); comments and blank lines pass through. On write a line whose value is exactly `<redacted>` keeps the value currently stored for that `KEY`; a redacted value for a key that has no stored value is `bad_request` ("no stored value for KEY"). New pi processes get `{ ...process.env, ...envFile, ...config.pi.env }`, so a change reaches the next `sessions.create` without a daemon restart; running sessions keep the environment they started with.

### `models.list` — the catalogue before a session exists

```jsonc
→ {"v":1,"seq":2,"id":"r2","type":"models.list"}
← {"v":1,"seq":2,"type":"result","id":"r2","ok":true,
   "data":{"models":[{"id":"qwen3.8-27b","name":"Qwen 3.8 27B","api":"openai-completions",
                      "provider":"llm-birks-dev","reasoning":true,"input":["text"],
                      "contextWindow":131072,"maxTokens":8192,
                      "cost":{"input":0,"output":0,"cacheRead":0,"cacheWrite":0}}],
           "cachedAt":"2026-08-27T12:00:00.000Z"}}
```

pi's `get_available_models` is **session-scoped**, so a client had no way to populate a model picker on the *new session* sheet — the one place a model most needs choosing (§11.5's `sessions.create.model`). `models.list` is the daemon-level answer:

- **Not session-scoped.** The frame carries no `sessionId` and needs no `sessions.attach`.
- **How the daemon answers.** It asks any running pi (the catalogue is per install, not per session); if none is running it spawns a short-lived `pi --mode rpc` with a throwaway `--session-dir`, asks, and stops it. That spawn is why a client should allow a longer timeout than usual for this one request.
- **Cached for 5 minutes.** `cachedAt` is when the answer was actually obtained. `{ refresh: true }` bypasses the cache.
- **`baseUrl` and `headers` are stripped** from every model, exactly as for the mediated `get_available_models` (FR-H6, research/01 §5.1).
- **Degrading.** A daemon that cannot enumerate models answers `{ models: [] }` rather than failing; a client should fall back to a free-text `provider/id` field.

### Not supported: removing one queued item

There is **no `sessions.queue.remove`** for a single item. pi 0.84.4 added `clear_queue`, which removes the **entire** steering and follow-up queues and returns their text (`data: { steering: string[], followUp: string[] }`) — a client can re-insert it into the composer — but it is all-or-nothing; there is still no command that removes one queued item. The pi-gui web client uses `clear_queue` for its queue panel's "clear queue" action: it sends the command, restores the returned text to the composer (steering + follow-up joined by a blank line), and relies on pi's empty `queue_update` to clear the panel.

FR-I2's "remove a queued item" is therefore **client-local**: the row disappears from the client's own rendering of `queue`, and the item is still in pi's queue and will still run. A client that offers the affordance must say so (pi-gui shows a toast), and must expect the next `queue_update` — which is authoritative — to bring the item back. Do not model this as a protocol gap the daemon could paper over: the daemon has no more power here than the client does.

`files.search { sessionId, query, limit? }` → `{ matches: [{ path, score?, isDirectory? }] }`, `files.read { sessionId, path, maxBytes? }` → `{ path, content, size, truncated, encoding }`, and `files.list { sessionId, path?, maxEntries? }` → `{ entries: [{ name, path, isDirectory }] }`. All three take paths **relative to the session cwd**; absolute paths and `..` escapes are `forbidden` (FR-F2, FR-I5). All three also require an active `sessions.attach` on that `sessionId` — the daemon needs the attached session's cwd to resolve the path against; without it, `not_attached` (§9). `files.list` lists the immediate entries of one directory — directories first, then files, both sorted — capped (500 by default); a missing path or a path that is not a directory is `not_found`. It is the files browser's navigation primitive: `files.search` finds a file anywhere in the tree, `files.list` walks it.

### `git.status` / `git.diff` — the Git panel (issue #28)

`git.status { sessionId }` → `{ isRepo, branch, changes: [{ path, status, added, removed }] }`; `git.diff { sessionId, path }` → `{ path, diff }`. Both are **gated on `features.fileRead`** — `unsupported` when it is off, the same flag as `files.read` — and both need an active `sessions.attach` on the `sessionId` (`not_attached` otherwise). Paths are cwd-relative like the `files.*` methods.

- **Read-only.** The daemon only ever runs `git status --porcelain`, `git diff --numstat HEAD` and `git rev-parse` (for `git.status`), or `git diff HEAD -- <path>` (for `git.diff`), inside the session cwd — never a write. Every invocation runs with `--no-optional-locks`, a 5 s timeout and an 8 MiB output cap; a missing `git`, a timeout or a non-zero exit resolves to empty output, whose safe reading is "no changes".
- **`isRepo: false` is not an error.** A cwd that is not a git work tree answers `isRepo: false, branch: "", changes: []`. `branch` is `git rev-parse --abbrev-ref HEAD` — `"HEAD"` when detached.
- **`changes`** has one row per changed path, sorted by path. `status` is a porcelain letter (`M`/`A`/`D`/`R`/`U`/`?`, with `??` reported as `?` — untracked); a rename (`R  old -> new`) is keyed by the destination path. `added` / `removed` come from `git diff --numstat HEAD` (staged + unstaged vs HEAD); a binary file (numstat `-`) counts as `0`.
- **`diff`** is the unified diff of one file vs HEAD (staged + unstaged); `""` when the file has no changes vs HEAD.

### `push.*` / `notifications.*` — Web Push (issue #36)

Notifications for a session the user is not looking at (input required, turn settled) reach a **closed** app via Web Push. The daemon is the push origin: it holds the VAPID keypair (the public key is in `hello.ok`, above) and a per-user subscription store on the config volume; the client registers its browser subscriptions over the socket.

- `push.subscribe { subscription }` → `{}` — register one of the user's subscriptions (`{ endpoint, keys: { p256dh, auth } }`, base64url keys). **Idempotent on `endpoint`**; the daemon never interprets the keys, it hands them to the push service verbatim.
- `push.unsubscribe { subscription }` → `{}` — forget one (opt-out, or the browser dropped it). Unknown endpoints are a no-op.
- `push.list` → `{ subscriptions: [...] }` — the authenticated user's registered subscriptions.
- `notifications.set { notifyOnInput, notifyOnComplete }` → `{}` — the user's notification preferences, **server-side**: when a flag is false the daemon does not push that kind, on *any* of the user's devices. The client sends it on start-up and on every change, so a daemon restart does not re-enable a channel the user turned off.
- `notifications.get` → `{ notifyOnInput, notifyOnComplete }` — the settings UI renders from the server, not from a local mirror.

**Fan-out.** On every status transition to `needs_input` or `idle` (settled) the daemon pushes to all of the user's subscriptions, gated by the per-user settings above. The payload carries `kind` (`needs_input` / `settled`), `sessionId`, a `label` (the waiting dialog's title, or the session name) and, for `needs_input`, the dialog's `id` / `method` / `options` — enough for a notification action button to answer it. A **410** from the push service (the subscription is gone) prunes it from the store; other failures (including 429) are logged and the subscription stays. The settings default to **off** for a user the store does not know yet, so a daemon restart never re-enables a channel the client has not re-announced.

The in-browser Web Notifications (FR-N1/N2) are a separate, client-side path; the two dedupe against each other (the page and the service worker share one fire window). `features.notifications` (the `ntfy` fan-out) is unrelated and still gates only that.

### HTTP surface

Alongside `/ws`, the daemon exposes a small HTTP surface on the same origin — useful for anything that isn't worth opening a socket for:

| Endpoint | Auth | Notes |
|---|---|---|
| `GET /health` | none | Liveness, versions, session counts — the same shape as the WS `health` result |
| `POST /api/auth/token` | none (the token *is* the credential) | One-time token paste; sets an httpOnly cookie so the PWA never has to hold the raw secret itself |
| `POST /api/auth/password` | none (the password *is* the credential) | One-time password paste; sets an httpOnly *session* cookie backed by an in-memory store (`404` when no password is configured) |
| `GET /api/auth/options` | none | `{ token, password, oidc, tailscale }` — which sign-in methods the daemon actually has; the PWA shows/hides them proactively |
| `GET /api/auth/oidc/redirect` | none | OIDC (tsidp) sign-in start: creates `state` + PKCE + `nonce`, `302` to the IdP's `/oidc/authorize` (`404` when not configured) |
| `GET /api/auth/oidc/callback` | none | OIDC callback (`?code&state`): exchanges the code, verifies the RS256 ID token, maps the login, sets the session cookie, `302 /` — failures `302 /?auth_error=<code>` |
| `POST /api/auth/logout` | required | Ends the session (if any) and clears both auth cookies |
| `GET /api/whoami` | required | `{ user, daemonVersion, piVersion, workspaces, features }` |
| `GET /api/sessions` | required | Same data as `sessions.list`, for non-WS callers |
| `GET /api/forward/authorize` | required | Port-forward sign-in hand-off: mints a single-use ticket bound to the login + port and `302`s to the forwarded host's `/__pi-gui/forward-auth` (the `portForward` config; the forwarded host then redeems it for its own cookie) |
| `GET /download/:token` | required | Resolves a mediated `export_html` download handle (§8) |
| `GET /api/sessions/:sessionId/file`, `/api/sessions/:sessionId/file/*` | required | The session file endpoint (FR-F2): the previewer's source. `?path=<rel>` or the path form `/file/<rel>` (so a sandboxed iframe's relative assets resolve against it); `Content-Type` by extension, `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`; `403` for a path escape (including through symlinks), `404` for a missing file or a directory, `413` past the size cap, `400` for malformed percent-encoding |
| `POST /api/sessions/:sessionId/artifact-data` | required | The interactive artifact's save (issue #172): `{ path, data }` writes the artifact's sibling data file — `path` must end in `.data.json` (the sibling of the `<name>.html` the page was served from), resolve inside the session cwd, be valid JSON, and be under 1 MiB. No directory creation, no deletes, no other paths: `403` for a path escape or a non-`.data.json` path, `404` for an unknown session or a missing parent directory, `400` for a malformed body or invalid JSON, `413` at 1 MiB or more. On success `{ ok: true }` |
| `GET /api/agent/projects` | required | Folders a job can run in: each workspace root and its non-hidden direct sub-folders, as `{ name, cwd }` |
| `POST /api/agent/jobs` | required | `{ project \| cwd, message, name?, readonly? }` → starts a normal session there (it shows in the sidebar), prompts it, returns the job. `project` matches a folder name case-insensitively; `readonly: true` uses the read-only tools profile. `404` unknown project, `403` cwd outside the workspaces |
| `GET /api/agent/jobs/:id` | required | `{ id, name, cwd, working, needsInput, status, reply }` — `reply` is the latest assistant text; starts pi on the session if it was reaped. The id is pi's session id |
| `POST /api/agent/jobs/:id/messages` | required | `{ message }` → a follow-up in the same session, queued behind the current turn if it is busy (`streamingBehavior: "followUp"`) |
| `POST /api/agent/jobs/:id/abort` | required | Stop the current turn of a running job |
| `GET /api/agent/overview` | required | Read-only status for non-interactive callers (issue #173): `{ sessions, projects, totals }`. `sessions` — one entry per session the hub knows (live + rail): `id`, `title` (name, else first message, else "untitled"), `project` (the workspace folder it lives in), `cwd`, `state` (`working` / `idle` / `waiting_approval` / `error` / `stopped`), `startedAt`, `lastActivityAt`, `pendingApprovals` (each blocking dialog: `tool` + a short `summary`), `lastAssistantText` (plain text, capped at 600 chars, from the stored transcript). `projects` — per job folder: `name`, `branch`, `dirtyFiles`, `ahead`/`behind` (`null` without an upstream), `lastCommit` `{ subject, author, at }`; local refs only, never a `git fetch`, ~10 s cache. `totals` — `{ working, waitingApproval, sessions }`. **Never creates or wakes a session, and sends nothing to a pi process that is not already running** |
| `GET /api/agent/sessions/:id/brief` | required | One session's overview entry as `{ session }`; `404` unknown id. Same read-only guarantees as `/overview` |

**The agent token.** Every session the daemon spawns (pi and Claude Code) gets `PI_GUI_AGENT_TOKEN` and `PI_GUI_URL` in its env, so an agent can start jobs itself (e.g. Claude Code starting Qwen reviewers that show up in the sidebar): `curl -H "Authorization: Bearer $PI_GUI_AGENT_TOKEN" "$PI_GUI_URL/api/agent/jobs" -d '{"project":"…","message":"…","name":"review: …"}'`. The token is random per daemon start and held only in memory. It is accepted **only on `/api/agent/*` and only from loopback** (anywhere else it is an unknown bearer: `401`). Jobs it starts are **always read-only** (`read grep find ls` — no bash, so a job cannot use the token in turn); at most **4** of them may be working (streaming or waiting on input) at once (`429 too_many_jobs`); it may only message or abort the jobs it started (`403` otherwise), but may read any job and the overview. Jobs run on pi's default model. `pi.agentToken: false` (`PI_HOST_PI_AGENT_TOKEN=false`) turns it off.

"Required" routes accept the same proofs as the WS upgrade (§2): a trusted Tailscale identity header, the bearer token / cookie, or a session cookie from a password or OIDC login — one `authenticate()` call guards both transports.

---

### Hearth 1.6 additions (agent server)

All use the same bearer token as `/ws`.

- `WS /api/voice/stt`: live dictation. Client sends `{"type":"start","sample_rate":16000}`, then binary PCM16 mono little-endian frames (about 100 ms each), then `{"type":"stop"}`. Server sends `{"type":"partial","text"}` (replaces the current segment), `{"type":"final","text"}` (appended; the server cuts a segment after about 0.8 s of silence, so several arrive per session), `{"type":"done","text"}` (the whole transcript; the socket then closes) and `{"type":"error","message","fallback"}`. `fallback:true` means the live model is down: the server buffers the audio and transcribes at stop, and the client keeps streaming. 60 s per session at most. A server with `features.voiceModels` also takes a `model`: see "Speech to text models".
- `GET /api/brain/checks?session=<id>` returns `{"checks":{"<entryId>:<listIndex>":[bool,...]}}`; `PUT /api/brain/checks` with `{session, entry, list, index, checked}` returns `{"ok":true}`. `list` is the n-th run (from 0) of consecutive `- [ ]` / `- [x]` lines in that assistant message, code fences skipped; `index` is the item in that run.
- `GET /api/files/<path>` returns a file the assistant made. In replies, links and images that start with `files/` are resolved against `/api/files/`.
- New fenced blocks in assistant text: ```` ```chart bar|line ````, ```` ```card ````, ```` ```calc ````, ```` ```artifact <Title> ````, plus the existing mermaid, math, callout, table and checklist forms. A block that does not parse is shown as code.
- Chart units: an optional first line `unit: GB` inside the fence (before the table) adds the unit to every value ("16 GB"; "%" sticks to the number). Example: ```` ```chart bar ```` / `unit: GB` / `| Model | Size |` / `|---|---|` / `| Qwen3.8 27B | 16 |`. Long labels (over 45% of the width) go on their own line above the bar.
- Chart reference line: an optional head line `ref: 32 limit` (before or after `unit:`, at most one of each) marks the value a chart is measured against. A line chart draws it dashed at its height and scales to include it; a bar chart scales to include it; both show a quiet caption under the chart ("— limit 32 GB", or "— Reference 32 GB" without a label). The `ui` block's chart node takes `"ref": 32` or `"ref": {"value": 32, "label": "limit"}`; anything else makes the block malformed.
- Grouped bar charts: a `chart bar` (no `stacked`) whose table has several value columns draws one group of side-by-side columns per label, with a legend and an axis labelled in the chart's unit. `chart bar stacked` keeps the old one-row-per-label layout; a single value column is unchanged.

## 11. Example sequences

### 11.1 Connect, list, attach, prompt, stream

```jsonc
→ {"v":1,"seq":1,"id":"r1","type":"hello","clientVersion":"0.0.1","capabilities":{"protocolVersions":[1]}}
← {"v":1,"seq":1,"id":"r1","type":"hello.ok","daemonVersion":"0.0.1","piVersion":"0.84.3", …}

→ {"v":1,"seq":2,"id":"r2","type":"sessions.list"}
← {"v":1,"seq":2,"type":"result","id":"r2","ok":true,
   "data":{"sessions":[{"id":"01a01d7b-…","cwd":"/home/user/Dev","name":"protocol work",
                        "created":"2026-08-20T04:43:47.865Z","modified":"2026-08-27T11:02:00.000Z",
                        "messageCount":12,"firstMessage":"write the protocol",
                        "running":false,"status":"idle","approvals":"on"}]}}

→ {"v":1,"seq":3,"id":"r3","type":"sessions.attach","sessionId":"01a01d7b-…"}
← {"v":1,"seq":3,"type":"result","id":"r3","ok":true,
   "data":{"sessionId":"01a01d7b-…","entries":[…],"leafId":"def456","state":{…},
           "pendingUi":[],"queue":{"steering":[],"followUp":[]},
           "status":"idle","replacedHistory":false}}
← {"v":1,"seq":4,"type":"sessions.status","sessionId":"01a01d7b-…","status":"idle","running":true}

→ {"v":1,"seq":4,"id":"r4","type":"pi.command","sessionId":"01a01d7b-…",
   "command":{"id":"pi-1","type":"prompt","message":"summarise the protocol"}}
← {"v":1,"seq":5,"type":"result","id":"r4","ok":true,
   "data":{"response":{"id":"pi-1","type":"response","command":"prompt","success":true}}}

← {"v":1,"seq":6,"type":"sessions.status","sessionId":"01a01d7b-…","status":"streaming","running":true}
← {"v":1,"seq":7,"type":"pi.event","sessionId":"01a01d7b-…","event":{"type":"agent_start"}}
← {"v":1,"seq":8,"type":"pi.event","sessionId":"01a01d7b-…",
   "event":{"type":"message_update","usage":{…},
            "assistantMessageEvent":{"type":"text_start","contentIndex":0}}}
← {"v":1,"seq":9,"type":"pi.event","sessionId":"01a01d7b-…","coalesced":11,
   "event":{"type":"message_update","usage":{…},
            "assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"The protocol wraps pi's own RPC"}}}
← … message_end (authoritative) … turn_end … agent_end …
← {"v":1,"seq":40,"type":"pi.event","sessionId":"01a01d7b-…","event":{"type":"agent_settled"}}
← {"v":1,"seq":41,"type":"pi.event","sessionId":"01a01d7b-…","synthesized":true,
   "event":{"type":"entry_appended","entry":{"type":"message","id":"ghi789","parentId":"def456", …}}}
← {"v":1,"seq":42,"type":"pi.event","sessionId":"01a01d7b-…","synthesized":true,
   "event":{"type":"entry_appended","entry":{"type":"message","id":"jkl012","parentId":"ghi789", …}}}
← {"v":1,"seq":43,"type":"sessions.status","sessionId":"01a01d7b-…","status":"idle","running":true}
```

The two `synthesized` frames are the daemon's, not pi's (§4). They are what moves the client's `lastEntryId` to `jkl012`, so the reconnect in §11.2 can ask for a delta instead of the whole session.

`success: true` on `prompt` means *accepted*, not *completed*. Failures after acceptance arrive as events, never as a second `result` for `r4`.

**`contextUsage.percent` is 0–100, not 0–1.** `get_session_stats` answers `contextUsage: { tokens, maxTokens, percent }`, where `percent` is already scaled for display: `12.5` means 12.5 % of the context window, and a client that multiplies by 100 will render `1250 %`. All three fields are nullable — pi reports `null` when the active model has no known context window — so a gauge must handle "unknown" rather than defaulting to zero.

### 11.2 Reconnect after a phone drops to cellular

```jsonc
→ {"v":1,"seq":1,"id":"r1","type":"hello", …}
← {"v":1,"seq":1,"id":"r1","type":"hello.ok", …}

→ {"v":1,"seq":2,"id":"r2","type":"sessions.attach","sessionId":"01a01d7b-…","since":"def456"}
← {"v":1,"seq":2,"type":"result","id":"r2","ok":true,
   "data":{"entries":[{"type":"message","id":"ghi789","parentId":"def456", …},
                      {"type":"message","id":"jkl012","parentId":"ghi789", …}],
           "leafId":"jkl012","state":{"isStreaming":true, …},
           "pendingUi":[],"queue":{"steering":[],"followUp":["and then run the tests"]},
           "status":"streaming","replacedHistory":false}}
← {"v":1,"seq":3,"type":"pi.event", …}   // live deltas resume
```

Cursor unusable (buffer aged out, or the client was away for days):

```jsonc
← {"v":1,"seq":2,"type":"result","id":"r2","ok":true,
   "data":{"entries":[ /* full history */ ],"leafId":"zzz999",
           "replacedHistory":true, …}}
```
→ the client **drops its transcript** and rebuilds.

### 11.3 Approval prompt, two clients, first answer wins

```jsonc
← {"v":1,"seq":21,"type":"pi.ui_request","sessionId":"s1",
   "request":{"type":"extension_ui_request","id":"uuid-1","method":"select",
              "title":"Allow dangerous command?","options":["Allow","Block"],"timeout":10000}}
← {"v":1,"seq":22,"type":"pending_ui","sessionId":"s1",
   "pending":[{"type":"extension_ui_request","id":"uuid-1","method":"select", …}],
   "changedId":"uuid-1","reason":"added"}
← {"v":1,"seq":23,"type":"sessions.status","sessionId":"s1","status":"needs_input","running":true}

// laptop answers
→ {"v":1,"seq":9,"id":"r9","type":"pi.ui_response","sessionId":"s1",
   "response":{"type":"extension_ui_response","id":"uuid-1","value":"Allow"}}
← {"v":1,"seq":24,"type":"result","id":"r9","ok":true,"data":{"accepted":true}}
← {"v":1,"seq":25,"type":"pending_ui","sessionId":"s1","pending":[],
   "changedId":"uuid-1","reason":"answered"}

// phone answered a moment later
← {"v":1,"seq":26,"type":"result","id":"r7","ok":false,
   "error":{"code":"not_found","message":"uuid-1 was already answered"}}
```

Fire-and-forget requests take the same path and never appear in `pending_ui`:

```jsonc
← {"v":1,"seq":27,"type":"pi.ui_request","sessionId":"s1",
   "request":{"type":"extension_ui_request","id":"uuid-5","method":"notify",
              "message":"Command blocked by user","notifyType":"warning"}}
```

### 11.4 Blocked and gated commands

```jsonc
→ {"v":1,"seq":5,"id":"r5","type":"pi.command","sessionId":"s1",
   "command":{"type":"switch_session","sessionPath":"/home/user/.pi/agent/sessions/…jsonl"}}
← {"v":1,"seq":30,"type":"result","id":"r5","ok":false,
   "error":{"code":"blocked","message":"switch_session is daemon-mediated; use sessions.attach"}}

→ {"v":1,"seq":6,"id":"r6","type":"pi.command","sessionId":"s1",
   "command":{"type":"bash","command":"rm -rf /"}}
← {"v":1,"seq":31,"type":"result","id":"r6","ok":false,
   "error":{"code":"unsupported","message":"client bash is disabled (features.bash=false)"}}

→ {"v":1,"seq":7,"id":"r7","type":"pi.command","sessionId":"s1",
   "command":{"type":"export_html","outputPath":"/etc/passwd.html"}}
← {"v":1,"seq":32,"type":"result","id":"r7","ok":false,
   "error":{"code":"forbidden","message":"export_html outputPath is chosen by the daemon"}}

→ {"v":1,"seq":8,"id":"r8","type":"pi.command","sessionId":"s1","command":{"type":"export_html"}}
← {"v":1,"seq":33,"type":"result","id":"r8","ok":true,
   "data":{"response":{"type":"response","command":"export_html","success":true,
                       "data":{"path":"/download/8f2c…html"}}}}
```

### 11.5 Create a session, steer it, kill it

```jsonc
// The picker is populated first — there is no session to ask yet (§10).
→ {"v":1,"seq":1,"id":"r1","type":"models.list"}
← {"v":1,"seq":9,"type":"result","id":"r1","ok":true,"data":{"models":[ … ],"cachedAt":"…"}}

→ {"v":1,"seq":2,"id":"r2","type":"sessions.create",
   "cwd":"/home/user/Dev/pi-gui-claude","name":"protocol","toolsProfile":"readonly",
   "model":{"provider":"local","modelId":"muse-glimmer-30b"},"thinkingLevel":"high"}}
← {"v":1,"seq":10,"type":"result","id":"r2","ok":true,
   "data":{"session":{"id":"7c1f…","cwd":"/home/user/Dev/pi-gui-claude","name":"protocol",
                      "created":"2026-08-27T11:55:00.000Z","modified":"2026-08-27T11:55:00.000Z",
                      "messageCount":0,"firstMessage":"","running":true,"status":"idle"}}}

→ {"v":1,"seq":3,"id":"r3","type":"pi.command","sessionId":"7c1f…",
   "command":{"type":"prompt","message":"read the docs","streamingBehavior":"steer"}}
← {"v":1,"seq":11,"type":"result","id":"r3","ok":true,"data":{"response":{ … "success":true}}}
← {"v":1,"seq":12,"type":"pi.event","sessionId":"7c1f…",
   "event":{"type":"queue_update","steering":["read the docs"],"followUp":[]}}

→ {"v":1,"seq":4,"id":"r4","type":"sessions.kill","sessionId":"7c1f…"}
← {"v":1,"seq":13,"type":"result","id":"r4","ok":true,"data":{"sessionId":"7c1f…","killed":true}}
← {"v":1,"seq":14,"type":"sessions.status","sessionId":"7c1f…","status":"idle","running":false}
```

### 11.6 `@path` mention: file search then read

```jsonc
→ {"v":1,"seq":6,"id":"r6","type":"files.search","sessionId":"s1","query":"proto","limit":5}
← {"v":1,"seq":20,"type":"result","id":"r6","ok":true,
   "data":{"matches":[{"path":"docs/PROTOCOL.md","score":0.98},
                      {"path":"shared/src/protocol.test.ts","score":0.71}]}}

→ {"v":1,"seq":7,"id":"r7","type":"files.read","sessionId":"s1","path":"docs/PROTOCOL.md"}
← {"v":1,"seq":21,"type":"result","id":"r7","ok":true,
   "data":{"path":"docs/PROTOCOL.md","content":"# pi-gui wire protocol…",
           "size":18422,"truncated":false,"encoding":"utf8"}}

→ {"v":1,"seq":8,"id":"r8","type":"files.read","sessionId":"s1","path":"../../.ssh/id_ed25519"}
← {"v":1,"seq":22,"type":"result","id":"r8","ok":false,
   "error":{"code":"forbidden","message":"path escapes the session cwd"}}
```

### 11.7 pi dies mid-run

```jsonc
← {"v":1,"seq":50,"type":"error","sessionId":"s1","fatal":true,
   "error":{"code":"pi_unavailable","message":"pi exited with code 1"}}
← {"v":1,"seq":51,"type":"sessions.status","sessionId":"s1","status":"error","running":false,
   "detail":"pi exited with code 1"}
```
The client keeps its transcript, marks the session errored, and re-attaches (`since: lastEntryId`) when the user retries — the session file is intact.

---

## 12. Decisions worth remembering

| # | Decision | Reason |
|---|---|---|
| P1 | Sessions are addressed by pi's session UUID, never by path | pi has no session listing and `switch_session` takes arbitrary paths; the daemon owns the id→path map and the allowlist |
| P2 | pi's RPC vocabulary is wrapped, not re-modelled | One event model end to end; pi's docs stay usable as client documentation |
| P3 | `result` per request `id`, pushes for everything else | Multi-client sessions need pushes to be independent of who asked |
| P4 | Coalescing changes the frame count, never the frame shape | 152 thinking deltas for a two-token answer is unshippable on cellular; a shape change would be |
| P5 | Pending UI mirrored in the daemon, first answer wins | pi blocks on the dialog; a dropped phone must not deadlock the agent |
| P6 | `needs_input` outranks `streaming` | The agent is blocked, not working — the badge must say so |
| P7 | Server paths never round-trip | `sessionFile`, `fullOutputPath` and `export_html` paths are the daemon's, not the client's |

### Clarifications (2026-08-27)

Found while implementing the daemon (`server/src/ws/*.ts`, `server/src/http/*.ts`); folded into the sections above, logged here for the same reason as P1–P7.

| # | Decision | Reason |
|---|---|---|
| C1 | pi's `success:false` still comes back as `result{ok:true}`; `pi_error` is reserved for commands the daemon itself issues | The round trip to pi succeeded — pi just said no. That's a client-visible pi response, not a daemon error |
| C2 | Wire status precedence (`needs_input > streaming > error > idle`) is re-derived by the hub, never read off pi core's buffer status directly | pi core's own `EventBuffer.status` ranks `error` first, which would misreport a session mid-retry as `error` |
| C3 | `clone` invalidates the listing cache instead of returning a new `sessionId` | pi 0.84.3's `clone` response carries only `{cancelled}` — there is no new id to hand back |
| C4 | The causing pi event is always delivered before the `sessions.status` push it triggers | The status push is deferred by one microtask so causal order survives on the wire |
| C5 | `extension_ui_request` is delivered only as `pi.ui_request`, never also as `pi.event` | One event, one wire representation — no duplicate dialog on two channels |
| C6 | Dialog `timeout` is enforced by the daemon's own sweep at pi's `timeout` + 500 ms | pi resolves its own timeout silently and never tells the daemon; without a sweep, a resolved dialog would stay `needs_input` forever |
| C7 | `files.*` require an attach (`not_attached`); `sessions.detach` is idempotent; `sessions.kill` on a stopped session returns `killed:false`; a schema-invalid frame degrades to `result{ok:false}` when its `id` is salvageable, else a bare `error` | Predictable, non-fatal failure modes for a multi-client daemon |
| C8 | Download handles are extension-less `GET /download/<uuid>`; WS close codes are fixed (4400/4401/4403/4426/4500, 1012, 1009) | The filename lives in `Content-Disposition`, not the URL; close codes are a stable client-facing contract |
| C9 | `sessions.create.model` is applied as a `set_model` immediately after spawn | No pi spawn or resume flag carries a starting model |
| C10 | A small HTTP surface (`/health`, `/api/auth/token`, `/api/auth/password`, `/api/auth/options`, `/api/auth/oidc/redirect`, `/api/auth/oidc/callback`, `/api/whoami`, `/api/sessions`, `/download/:token`) sits alongside `/ws` on the same origin | Non-WS callers need a way in without opening a socket |
| C11 | Identity headers are trusted only when the TCP peer is loopback | Confirms the header could only have come from the local `tailscale serve` proxy, never a client |

### Clarifications (2026-08-27, from the web client's end-to-end run)

Found by driving the real daemon from the real PWA against a real model — every one of these is something the docs implied but the wire did not do.

| # | Decision | Reason |
|---|---|---|
| C12 | The daemon synthesizes `entry_appended` after `agent_settled` / `compaction_end` / `session_info_changed`, flagged `synthesized: true` | pi 0.84.3 emits none during a turn, so `lastEntryId` never advanced and every reconnect was a full-history rebuild |
| C13 | Entry ids already sent by any route are remembered per session; `attach { since }` seeds that set and the cursor from its own reply | Replay and synthesis run against the same session and must not double up |
| C14 | `sessions.list` overlays a **running** session's live name and first user message over the on-disk index | `SessionManager` parses the JSONL and pi buffers its writes, so a just-named session listed as "untitled" while `get_state` already knew the name |
| C15 | `command.id` is namespaced as `<connectionId>:<clientCommandId>` on the pi wire, and `pi.response` pushes carry `origin.connectionId` | Client-chosen ids collide across connections; without either half the fan-out is uncorrelatable |
| C16 | `models.list` is daemon-level, cached 5 minutes, answered by a running pi or a short-lived spawn | `get_available_models` needs a session, and the one place a model must be chosen is *before* the first one exists |
| C17 | `editor` dialogs carry no `timeout` and are never swept; `contextUsage.percent` is 0–100; `AttachSnapshot.status` outranks `state.isStreaming` | Three details a client gets silently wrong: a discarded draft, a `1250 %` gauge, and a badge that says "streaming" while the agent is blocked |
| C18 | `sessions.queue.remove` does not exist and is deferred to pi | pi's `clear_queue` (0.84.4) clears the whole queue, not one item; "remove queued item" is client-local rendering, and the next `queue_update` overrules it |
| C19 | The daemon spawns pi with `--no-extensions` (default); since pi 0.89.0 this also disables pi's built-in extensions (`builtin:mcp`, `builtin:codemode`, `builtin:tool-search`, llama.cpp). The built-ins are re-enabled explicitly via `pi.builtins` (default `["mcp"]`), emitted as `-e builtin:<name>`, which pi honours even under `--no-extensions`. GUI sessions also load `<agentDir>/extensions/subagent/index.ts` when present (`pi.subagent`, default true), which is what makes subagent cards/tabs appear; a bash `pi -p` spawn renders as an ordinary bash card (issue #75), and a long-silent running bash card carries a "possibly a spawned agent" hint | GUI sessions load MCP by default and user-extension discovery stays off; `pi.builtins: []` turns the built-ins off, `["mcp","codemode"]` etc. adds more (issue #71) |

## Reply blocks (1.8)

Fenced blocks in assistant messages (three or more backticks or tildes; closed; a block inside a longer fence is plain text). A block that breaks its rules shows as ordinary code. Full rules: the server contract. Blocks: `choices`, `form`, `map`, `weather`, `audio`, `device`, `details`, `diff`, `timeline`, `compare`, `steps`, `sources`, `chart [bar|line] [stacked]`, `calc` (more functions).

- Block id: `<entryId>:<n>`, n = index among blocks of the same name in that message.
- The app sends to the model only on a choices tap (the label as the next user message) or a form submit (readable lines plus a final fenced `json` object with `"hearth":"form"`, `id`, `title`, `values`). The user bubble hides that json fence. Orders, changes and settings that a `ui` layout asks for go the same way: see "Answered in place".
- `sources`: one line each, `Title | https://link or files/path | optional note`, 1 to 12 lines. Tap opens the link or saves the file.
- `audio` fetches `GET /api/files/<path>`. `device` uses `GET /api/devices/<entity>` and `POST /api/devices/<entity>/action` with `{"action","data","session"}`.
- No block scrolls sideways. Narrow tables become stacked rows; code, diffs and chips wrap.

## Claude Code integration (1.15)

Additive: an older app ignores all of this, and this app keeps working on an older server (fallbacks below). Shapes are those of the shared Phase 1 contract; fixtures (the server's shapes, invented values): `docs/fixtures/commands-claude.json`, `models-claude.json`, `panel-usage.json`.

Profile resolution for `/api/commands`, `/api/panels/*` and `/api/models` from a chat: the app sends `profile` only when its chat list knows the chat's profile; otherwise it sends just `chat`, and the server finds the profile from the chat. When both are sent and disagree, the chat wins. The app never substitutes the active profile for an unknown chat.

### `GET /api/commands?profile=<id>[&chat=<chatId>]`

```json
{ "engine": "claude-code",
  "commands": [
    { "name": "model", "aliases": [], "description": "Switch model", "argumentHint": "[name]",
      "source": "hearth", "run": "picker", "target": "model" },
    { "name": "usage", "aliases": [], "description": "Plan limits and this chat's cost",
      "source": "hearth", "run": "panel", "target": "usage" },
    { "name": "garden-plan", "aliases": [], "description": "Plan the week's garden jobs", "argumentHint": "[month]",
      "source": "skill", "run": "prompt" } ] }
```

- `argumentHint` is omitted when there is none; `target` is absent on `prompt` entries.
- `name` has no slash, lowercase, `[a-z0-9][a-z0-9:_-]{0,63}`; `description` at most 120 characters, `argumentHint` at most 40, plain text (the app also strips control characters and caps the lengths).
- `source`: `hearth` | `claude` | `skill` | `command` | `plugin`. The popup shows `Skill`, `Command` or `Plugin` as a muted caption on pass-through rows.
- `run` + `target` (closed set; the app hides any entry whose `run` or `target` it does not know):
  - `client`, `new` | `compact`: run by the app. `/compact <instructions>` sends pi `compact` with `customInstructions`.
  - `picker`, `model` | `effort`: no argument opens the sheet; with one it switches directly (`model` via `POST /api/sessions/:id/model`, `effort` via pi `set_thinking_level`). In a new chat the choice is kept for chat creation (`POST /api/chats` `model` / `thinking`).
  - `panel`, `context` (the app's own Context sheet) | `usage` (`GET /api/panels/:name`).
  - `prompt`: sent as the prompt `/<name> <args>`; Claude Code expands skills and custom commands itself.
- Unknown `profile`: 404 `not_found`. Missing `profile`: the default profile.
- Order: `model`, `usage`, `context`, (`effort` on Claude Code), `compact`, `new`, then the pass-through entries. Durable profile: `model`, `usage`, `context`, `compact`, `new`. Claude Code profile: those plus `effort` and pass-through entries for the skills and commands seen in that profile's Claude Code `system/init`, minus the ones Hearth handles itself or that make no sense on a phone.
- App: 404 or a network error gives the built-in `new` and `compact` (pre-1.15 behaviour); a network error keeps the last good list for the profile.

Popup rules: shown while the field starts with `/` and has no space; exact name first, then name prefixes, then alias prefixes; at most five 48 dp rows, then it scrolls; the top match on `accentMuted`. A tap runs a command that takes nothing to type (pickers open their sheet); a command with an `argumentHint` (other than a picker) fills `/name ` instead. Send runs an exact command (name or alias) with its arguments. On a bare prefix such as `/mo` it runs the command only when exactly one command (by name or alias) starts with it; when several do (`/co`: `context` and `compact`) Send does nothing and the popup stays, so `/co` never compacts. A command with no hint, not a picker and not a prompt, followed by text (`/new thing`) is an ordinary message.

### `GET /api/models?profile=<id>` (or `?chat=<chatId>`)

Without `profile` or `chat` the answer is unchanged. With it, only the models valid for that profile's engine. Claude Code entries are the usual model shape plus:

| Field | Meaning |
|---|---|
| `available` | `true` (a run on it worked), `false` (it failed with a model error; `reason` is "Not available on this plan"), `null` or missing (not tried yet / older server) |
| `resolvedModel` | the full id the alias stands for, e.g. `claude-opus-5-6`: what Claude Code itself lists, or what a run reported when that is newer. The app reads the version from it when `versionName` is absent (an older server) |
| `versionName` | 1.28.1: the version the alias is right now, e.g. `Opus 5.6`, read by the server from Claude Code (never a table). Absent = not known: the app shows the plain name. Never on `opusplan`, whose `description` names both versions when known ("Opus 5.6 plans, Sonnet 5.6 does the work"). The alias stays the id that is sent |
| `description` | a few words, e.g. `Most capable` |
| `thinkingLevels` | `["auto","low","medium","high","xhigh","max"]` (never pi's `off`/`minimal` for Claude) |
| `contextWindow` | observed window when known, else the default (1000000 for opus, sonnet, fable, opusplan; 200000 for haiku) |

Listed: `opus`, `sonnet`, `haiku`, `fable`, `opusplan` (plus the profile's current model when it is another alias). `best`, `opus[1m]`, `sonnet[1m]`, `fable[1m]` are accepted but not listed; the app shows them as "Best available", "Opus 1M" and so on. `set_model` also takes any `^claude-[a-z0-9.-]{3,60}(\[1m\])?$`. The plain `/api/models` reports the Claude thinking levels for `claude-code` models.

App: after a profile's engine changes, the list is read again. Rows with `available:false` are muted with their `reason` and still tappable. An older server ignores `profile` and answers every model; for a Claude Code profile the app then keeps only `provider: "claude-code"` entries, and falls back to its built-in four (`opus`, `sonnet`, `haiku`, `fable`) when there are none. A durable profile shows what the server sent, as before.

### `GET /api/panels/:name?profile=<id>[&chat=<chatId>]&tz=<zone>`, name `usage`

```json
{ "title": "Usage", "text": "Session (5 h): 37% · resets Thu 9:00\n...", "ui": { "type": "stack", "children": [ ... ] } }
```

- `tz` is the phone's time zone id (`TimeZone.getDefault().id`, e.g. `Europe/Lisbon`) so reset times read in local time; an older server ignores it.

- `text` is always present (plain fallback, at most 2000 characters). `ui` is a `ui` block tree built only from primitives the server's validator accepts (`section`, `stat`, `meter`, `pairs`, `notice`, ...); omitted when it does not validate.
- `usage`, Claude Code: plan limits from the latest rate-limit event (5-hour and 7-day utilization as 0..100 meters, reset times, status, overage), this chat's cost (`total_cost_usd`, labelled "est.") and tokens; with no data yet a notice "No usage data yet; it appears after the next reply". Durable: this chat's tokens and cost, no plan limits.
- `usage` ui, Claude Code: a `stack` of `section` "Plan limits" (a `notice` when close to or at a limit, a `meter` per window labelled "Session (5 h) · resets Thu 9:00" / "Weekly (7 d) · resets ...", `pairs` Status and Extra usage) and a `text` "As of 12 min ago" (how old the figures are: "just now", minutes, else the clock time), then `section` "This chat" (`pairs` Cost (est.), Context, Tokens). A window whose reset time has passed shows as `pairs` "Reset since the last reply" instead of a meter, and its warning is dropped. See `panel-usage.json`.
- Unknown name, profile or chat: 404 `not_found`.
- App: a bottom sheet drawing `ui` with the same renderer as reply `ui` blocks, else `text`. A 404 without an error code (an older server without the route) reads "This server has no usage panel"; a 404 `not_found` reads "Usage isn't available for this chat". An answer that arrives after its sheet was closed or replaced by another panel is dropped.

### New pi events (bridge to daemon)

Older apps ignore unknown event types. The daemon keeps a per-profile cache of them.

- `{"type":"claude_init","model":"claude-opus-5-5","version":"2.1.353","slashCommands":[...],"skills":[...],"mcpServers":[{"name":"x","status":"connected"}],"permissionMode":"..."}`
- `{"type":"claude_rate_limit","info":{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.37,"resetsAt":1793512800,"fiveHour":{"utilization":0.02,"resetsAt":1793007600},"sevenDay":{"utilization":0.37,"resetsAt":1793512800},"overageStatus":"rejected","isUsingOverage":false},"at":<ms>}`
- `{"type":"claude_run_end","modelAlias":"opus","resolvedModel":"claude-opus-5-5","ok":true,"errorKind":"model_not_found"?,"error":"..."?,"contextWindow":1000000?,"maxOutputTokens":64000?,"costUsd":0.12?,"at":<ms>}`

### `get_session_stats` on Claude Code

Existing fields kept; filled or added:

- `model: {provider:"claude-code", modelId:<alias>, name:<display>, resolvedModel?}`. The app names a chat's model from `resolvedModel` when it has the shape of a Claude id ("Opus 5.5"): the version that answered in this chat, which can be older than the one the picker lists.
- `contextUsage: {tokens, contextWindow, maxTokens, percent}` (`maxTokens` equals `contextWindow`; percent 0..100).
- `cost`: the last result's `total_cost_usd` (already cumulative across resumes).
- `rateLimit?`: the latest normalised info, same shape as `claude_rate_limit.info`, plus `at` (ms, when it was seen). `utilization` is 0..1, `resetsAt` epoch seconds.
- `thinkingLevel`: the current effort.

App: while `rateLimit.status` is `allowed_warning` or `rejected`, one caption line with the warning dot sits above the composer, e.g. "Weekly limit 92% · resets Thu 9:00 AM" or "5-hour limit reached · resets Mon 6:00 AM"; nothing otherwise. The line goes once its reset time has passed (checked each minute); with no reset time, once `at` is older than the window. A missing `at` (older server) is fine.

### Bridge commands (Claude Code)

- `compact`: the app waits up to 300 s on a Claude Code chat (120 s on a durable one). Runs `/compact[ <customInstructions>]` on the resumed Claude session and emits pi-compatible `compaction_start` / `compaction_end`; refuses with "Nothing to compact yet" before any Claude session exists. The app does not require a `summary` in a Claude Code compact answer.
- `get_commands`: the pass-through entries as pi `RpcSlashCommand` (`{name, description, source}`).
- `abort`: SIGINT, then SIGTERM after about 3 s.
- `set_model`: the extended catalogue above.
- `get_state.autoCompactionEnabled`: `true`.

### Thinking level

The app sends no `set_thinking_level` of its own before a prompt: the profile's thinking setting decides, on both engines. The level changes only when the person picks one (`/effort`, or the Effort row of the context sheet).

Profile settings: a Claude Code profile's Thinking choices are `low` .. `max` and "Server default" (no level, which is `auto`); the app never sends `thinking: "auto"` in a profile PATCH.

Profile `askRisky` (boolean; absent on an older server, and then the app shows no row): `true` (default) asks before risky shell commands (sudo, `rm -r`, systemctl, pipe to shell, disk tools) and writes outside the workspace; `false` runs them without asking. Hard blocks, the per-capability Ask level and every other approval (connectors, devices, live cards, links) still ask. Set with `PATCH /api/profiles/:id {"askRisky": false}`. The app's row: Profile › Permissions › "Ask before risky commands".

## A long chat that does not mislead

What the app relies on, all of it optional (an older server leaves it out and the app falls back as noted). Fixture: `docs/fixtures/events-claude-run.json`; tests: `ChatTruthLogicTest`, `ChatTruthControllerTest`.

- **`run_status`** (Claude Code, about every 15 s of a live run): `{type:"run_status", text, elapsedMs, tool?:{callId,name,ageMs}, subagents, backgroundTasks}`. The app sets its one run timer from `elapsedMs` and adds the tool (in plain words) and the counts to the line above the field: "Working · 6 min · Running a command · 1 subagent". It does not show `text`. Without the event the timer counts from `agent_start`, or from the person's last message when the chat was opened mid-run.
- **`agent_settled.subagentsRunning`**: more than 0 means the run paused while subagents work and starts again by itself. The app says "Waiting for 1 subagent to finish" and not "Ended without a reply".
- **`stopReason`** on assistant messages: `"stop"` = this text ended the turn, so it always stands in the chat, never only among the steps; `"toolUse"` = a note between steps; `"aborted"` = the person stopped the run ("Stopped"). Without one (or on older Claude Code turns that marked every text `"stop"`, told by tool results with no stored call) text of 300 characters or more stays in the chat too, and so does the last text of a turn.
- **`message_start`** for an assistant message may already carry text (Hearth's own engine sends what it has, then only what is added as `text_delta`). The app starts the live text from it.
- **Attach during a streaming answer**: the server does not replay the text sent so far, so the app shows "… " before what arrives until the finished message replaces it. Showing it from the beginning needs the server to send the partial with the attach answer.
- **Messages sent during a run**: the app shows each once, in the queue row, matching its own send against `queue_update` by text, until the message's `entry_appended` arrives; it is then drawn where it arrived. `clear_queue` answers with the cleared texts as the command's `data` (`{steering, followUp}`); the app puts them back in the field (with an older server: the texts of its own queue row).
- **Stop with messages waiting**: `abort` no longer drops the queue. The server stops the run, then sends the waiting messages on as the next turn, in order, each once, with its images, and answers `abort` with `data: {queueKept: n}` (how many it sends on). Claude Code keeps them listed in `queue_update` until the new run takes the first; the Hearth engine empties the queue first and the entries follow. `clear_queue` before or after Stop still removes them. The app keeps its own waiting messages in the queue row from Stop until the answer: with `queueKept` they stay there until their `entry_appended` arrives; with no `queueKept` (an older server, which dropped them) or a refused `abort` they show "Not sent" with Retry, never as sent. `abort` with `dropQueue: true` asks for the old drop (the server's agent-job API uses it; the app does not send it).
- **A prompt that got no answer in 20 s** is not echoed and its text stays in the field. If its `entry_appended` arrives after all, the app clears the field so it is not sent twice.
- **Saved copy**: until `sessions.attach` answers, the transcript on screen is the phone's copy and says so ("Saved copy from 1:51 PM · connecting…"). An attach error is shown there; `not_found` reads "This chat is no longer on the server". The copy is written on attach, when a run settles, when the chat closes, and during a run after 20 new entries or 30 s.

## Projects (1.29)

Everything here is additive and behind `features` in `GET /api/server-info` (`projects`, `perChatModel`, `profileAccess`, `ship`, `handoff`, `claudeOwnModels`): a server without a key gets the app as it was. Fake: `FakeProjects` (JVM tests); tests under `app/src/test/.../projects/`.

- **Projects**: `GET/POST /api/projects`, `PATCH /api/projects/:id` (name, archived), `GET/PUT …/agents` with `version`/`baseVersion` (409 `conflict` carries `current`; the app keeps the typed text and offers both), `…/clone/retry`, `…/agents-draft`, `GET /api/profiles/:id/repos`, `POST /api/chats/:id/project-draft`. Push `projects.changed` replaces one project; the app ignores one older than what it holds (`updatedAt`).
- **Changes and checks**: `GET …/changes`, `…/diff?path=`, `GET/POST …/checks`, `…/checks/accept`. A check that has not run, or ran on other files, is shown as not run, never as passed.
- **Ship**: `POST …/ship/plan` then `…/ship/run {planId}` and `…/ship/stop`; push `projects.ship`. The sheet lists the plan's steps and the exact command behind each; `tree_changed`, `plan_expired`, `checks_failed` and `no_plan` each have their own sentence. A plan is used once.
- **Auto ship** (`features.shipChat: 1`): shipping is agreed in the chat, in words, so the app draws no button for it there. A project adds `"autoShip"`, `"autoShipPaused"` and `"releaseFiles": {"version": "ab12", "changed": ["release.sh"]}`: the files that decide how it ships (AGENTS.md, the workflows, and the scripts and build files its steps name). `version` names their text as it is now; `changed` lists those that differ from the last yes, and is empty while auto ship is off.
  - `PATCH /api/projects/:id` with `{"autoShip": true, "releaseFiles": "<version>"}` switches it on, and goes on after a pause. The app always sends the version that was on screen. `{"autoShip": false}` switches it off and carries no `releaseFiles`.
  - `409 conflict` with `releaseFiles` in the answer: the files changed since. The app says which (when `changed` names any) and asks again; the next yes is to that version. A `409` without it is an ordinary refusal and its `message` is shown.
  - How a ship ended is an ordinary assistant message with `provider: "hearth"`, `model: "server"`. The app shows it without Retry and without a model's speed line. With the feature on, the chat's "Shipping failed" line is not drawn; a running ship keeps its line with Stop.
  - Without the feature none of this shows.
- **A model per chat**: `GET /api/models?profile=|chat=&allowed=1` (adds `engine`, `usable`, `reasonCode`, `reason`), `POST /api/chats/:id/model`. When the reply says `switched`, the chat goes on in `chat.sessionId` and the app attaches there; `GET /api/chats/:id/sessions` lists the parts it left (read by attaching to each, then detaching) and the handoffs. The handoff card shows the server's `carried` and `notCarried` labels and nothing of its own.
- **Own models in Claude chats** (`features.claudeOwnModels: 1`): a chat on the Claude Code engine can answer with a model of the person's own provider and go back to Claude, in one session. Without the feature nothing below applies.
  - In `GET /api/models?profile=|chat=&allowed=1` such a model carries `"inClaudeChat": true`; its `engine` stays `"durable"`. In a chat whose `engine` is `claude-code`, a model with `inClaudeChat` or with `engine: "claude-code"` changes only the model: `POST /api/chats/:id/model` answers `switched: false, handoff: null`, and `GET /api/chats/:id/sessions` stays one session. Any other model hands off as above. In a `durable` chat nothing changes.
  - The chat's `engine` says what runs it, never the model's `provider`. A new chat in a profile whose engine is Claude Code starts on `claude-code` with such a model too. A profile's *default* model there stays a Claude one, so the app does not offer "Make default" for an own model.
  - While an own model is chosen the app shows no effort and no plan limits, and "Connectors" in the + menu says "Off while this model answers".
  - Each stored assistant message has `provider` and `model`: who wrote it. Once an own model wrote one, the app names the model under the last text of each turn. The server's own words (`provider: "hearth"`) get no name.
  - A model that was switched off since is refused with an ordinary error ("This model cannot be used in a Claude chat right now. Pick another model."), shown as every other send error.
  - Fixture: `docs/fixtures/models-own-in-claude.json`. Fakes: `FakeProjects.inClaudeChats` (Android), `FakeHost::own_models` (desktop).
- **Models and logins**: `GET/PATCH /api/profiles/:id/access` (`?refresh=1`). A switch shows where it is going while the request is out and goes back if the server refuses. `chatsUsing` feeds the "n chats were using it" line.
- **Notifications and widget**: no new calls. A chat with `projectId` is titled after its project; the finished-run text uses the project's `changes` and `checks` as last pushed.

- **Back into chats** (`features.projectToChats: 1`): `POST /api/projects/:id/to-chats` with `{}` answers `{"project", "chats"}`: the project, now archived, and every chat it had, each with `projectId: null`. No file is moved or deleted. The app puts the chats in its list from the answer, without waiting for a push. Refused with `busy` (something in it is working or waiting for an answer) or `conflict` (its download never finished); `message` is shown as it is. Without the feature the menu item is not there.
- **`projectId: null` in an answer** takes the chat out of its project in the app, whatever the app believed. `POST /api/chats` with a `project` that was turned into chats a moment ago answers this way; the app then reads its projects again.
- **A chat's files** in `project-draft`: `files.complete: false` means there may be files the server cannot see, also when `count` is 0. `files.agentsMd` (only when there is one) is the path of an AGENTS.md the chat wrote: it is not copied and not counted, because the project has its own. The app says both before the project is made.

### One command id per message (1.29)

The server runs a `prompt` command id once and answers a repeat of the same id as success without running it again. The app
therefore gives each message one id for its whole life (`m-<uuid>`): a send that got no answer or was refused, the offline
queue going out again, and Retry on a queued message all reuse it, and the id is kept on disk beside the queue. Two cases get
a new id on purpose, because the server did take the first one: Retry on a message a Stop dropped ("Not sent"), and Retry
under a failed answer.

## Speech to text models

Present when `GET /api/server-info` has `features.voiceModels: 1`. Without it the app neither asks for the list nor names a
model, and dictation is as in "Hearth 1.6 additions". Fake: `FakePiHost` (`voiceModels`, `sttFor`); tests under `app/src/test/.../voice/`.

`GET /api/voice/models?profile=<id>`:

```json
{
  "models": [
    { "id": "house", "label": "House", "provider": "This server", "live": true },
    { "id": "gateway:some-asr", "label": "Some ASR", "provider": "Example Gateway", "live": false }
  ],
  "unreachable": []
}
```

- `id` is opaque and goes back unchanged. `live: true` listens while the person speaks. `transcribes: true` (with `features.voiceTranscribe: 1`)
  takes a finished recording, see below. A model with neither can't be used, and the app does not show it.
- `unknown`, in the same form: models whose provider does not say what they are for. The app shows them behind "Show all models".
- `&refresh=1`: every provider is asked again. Sent for a pull on the page, not when it opens. A provider that was just added is asked with the next plain call.
- `unreachable` names the providers that could not be asked. The app does not call a model of such a provider gone.
- The choice is kept on the phone, one for each profile: nothing chosen, the server default, the app's own speech address, or a model.
  The page shows a service (Hearth, each provider with models that can be used) and its models. The app's own address is offered as "Custom"
  to those who have one, and on a server without `voiceTranscribe`.
  Nothing chosen means the own address when there is one, else the server default. The own address answers once, after the person stops.

Dictation with a model: `{"type":"start","sample_rate":16000,"model":"house"}` on `WS /api/voice/stt`. Added to the messages of 1.6:

- `{"type":"ready","model"}`: the model listens. Audio may be sent before it; until it comes the app says that it is connecting.
- Errors carry a `code` and have `fallback: false`. No other model takes the place of a chosen one.

| `code` | Then | The app |
|---|---|---|
| `model_unavailable` | `done` (empty), close 1000 | shows `message` |
| `model_dropped` | `done` with the text so far, close 1000 | turns the mic off, keeps the words, shows `message` |
| `unknown_model`, `model_not_live` | close 1008, no `done` | goes back to the server default for this profile, says so once, and starts again without a model, with all the audio so far |
| `bad_request` | close 1008, no `done` | shows `message` |

A finished recording, with `features.voiceTranscribe: 1`: `POST /api/voice/transcriptions?profile=<id>`, `multipart/form-data` with `file` (WAV, 16 kHz,
one channel, PCM 16 bit), `model` (the whole `id`) and `response_format` `json`. `200 {"text"}`; empty = nothing was said. At most 10 minutes and 25 MB: the
app ends a recording just before that and says so. It waits 100 seconds. Errors are `{"error", "reason", "message"}` and `message` is shown;
after `unknown_model`, `model_is_live` and `model_not_allowed` the app reads the list again. The server keeps no recording, so the app has it on
disk (not in backups) until the text has come, and offers "Try again" and "Delete" in the chat, also after a restart.
A recording is filed under its chat: what was said in the new chat goes along when that chat gets its id. It goes with a chat that is deleted
(half a minute later, when Undo is over) or purged, also when that happened while the phone was away (`GET /api/chats/:id` after a connection),
and all go when the app is disconnected. Another address keeps them, except where the server there does not know the chat. A phone without room ends the recording and says so.

Without a `model` an error has no `code`, and `fallback: true` means what it always did.

After `stop` the app keeps the socket open until `done`, and shows a `partial` or `final` that still comes. A socket that closes without `done` or an
error ends the dictation with the words so far and a line that says the connection dropped. When the chat is left meanwhile, the
words so far are already in its box and the last ones follow.

## Inbox

One list per profile of the chats that want something from the person. Additive: an app that does not know it
ignores the `inbox` field on chats and the `inbox.changed` message, and everything it used is unchanged.
Present when `GET /api/server-info` has `features.inbox: 1`; without it none of the calls below exist (no fallback).

### The state of a chat

Every chat object (`GET /api/chats`, `GET /api/chats/:id`, `chats.changed`, and every call that returns `{"chat"}`)
carries:

```json
"inbox": { "state": "needs_you", "reason": "approval", "since": 1798003600000, "snoozedUntil": null }
```

All four keys are always present. `state: null` (with the other three `null`) means the chat is not in the Inbox.
Never in the Inbox: deleted chats, drafts, `kind: "live"`, hidden names (`e2e-`, `test-`, `watch-`), chats of an
archived project, and a session that is the other engine's half of a chat. Otherwise the first rule that matches:

| # | `state` | `reason` | Fact | `since` |
|---|---|---|---|---|
| 1 | `needs_you` | `approval` | A Hearth approval is pending in one of the chat's sessions | `createdAt` of the oldest one |
| 2 | `needs_you` | `failed` | The last run ended in an error that has not been settled, and no running snooze was made over it | when it failed |
| 3 | `snoozed` | `null` | The person snoozed it until a time that has not come | when it was snoozed |
| 4 | `working` | `null` | The chat's `running` is true | when the server first saw the run |
| 5 | `unseen` | `null` | The chat's `unread` is true | time of the newest reply |

- `snoozedUntil` is the time (ms) for `snoozed`, else `null`.
- **Failed.** A run that ends in an error (either engine) is remembered across server restarts; the next run in the
  chat clears it, settle puts it away. A person's Stop is not a failure. It is the same moment the session's status
  turns `error` (section 7).
- **Snooze.** A pending approval or a new failure wakes a snoozed chat for good (the server ends the snooze).
  A finished run does not: when the snooze ends the chat shows whatever is true then (the failure it hid, `working`,
  `unseen`), or leaves. A snoozed chat keeps `unread: true`, so an older app still shows it unread.
- `reason` is `approval` or `failed` today. There is no `question`: no engine asks the person anything that is not
  an approval. A client must treat a `reason` it does not know as "needs you": show the chat title, offer Open, and
  nothing else (no Allow, no swipe).

### Calls

Same bearer auth as every other call. Each names a profile: `profile` missing or empty is 400 `bad_request`; a chat
that does not exist or belongs to another profile is 404 `not_found`; a deleted chat is 409 `conflict`. None is under
`/api/agent`, so a run cannot reach them (the caller gate refuses the sandbox user with 403).

| Call | Does |
|---|---|
| `GET /api/inbox?profile=<id>` | The list, below. An unknown profile id gives an empty list. |
| `POST /api/chats/:id/settle?profile=<id>` | No body (or `{}`; any field is 400). Marks the chat read (`unread: false`, `lastReadAt` = now), puts a failure away, clears a snooze. 409 `busy` while the state is `working` or `needs_you`/`approval`. Returns `{"chat"}`. Sends `chats.changed` with `change: "read"`. |
| `POST /api/chats/:id/snooze?profile=<id>` | Body `{"until": <ms>}`: a whole number, 1 minute to 30 days after the server's clock; anything else, or any other field, is 400. 409 `busy` for `needs_you`/`approval`. `{"until": null}` wakes (also when it is not snoozed). Returns `{"chat"}`. Sends `chats.changed` with `change: "updated"`. |

Neither call changes `updatedAt`, so the order and paging of `GET /api/chats` do not move.

```json
{ "at": 1798003700000,
  "items": [
    { "id": "<chatId>:<approvalId>", "chat": Chat, "project": { "id": "prj_k3v9x2m4qa", "name": "Garden cam" },
      "approval": { "id": "apr_…", "sessionId": "…", "tool": "shell", "risk": "rm_recursive", "summary": "…", "detail": "…",
                    "truncated": false, "detailLength": 11, "createdAt": "<ISO>", "expiresAt": "<ISO>", "expiresInMs": 299000 },
      "approvalIndex": 1, "approvalCount": 2 },
    { "id": "<chatId>", "chat": Chat, "project": null, "approval": null, "approvalIndex": 0, "approvalCount": 0 } ],
  "counts": { "needs_you": 3, "working": 1, "unseen": 2, "snoozed": 1 },
  "more": false }
```

- `chat` is the chat object of `GET /api/chats` (project fields included). `approval` is exactly the object of
  `GET /api/brain/approvals` (same function), `truncated` and `detailLength` included; it is answered with the
  existing `POST /api/brain/approvals/:id`.
- One item per pending approval, in the order asked; the items of one chat are adjacent. Every other state: one
  item per chat. After an engine switch an approval of the second session is an item of the chat (`chat.id`), with
  the asking session in `approval.sessionId`.
- Order: needs you (oldest `since` first), working (newest first), unseen (newest first), snoozed (next to wake first).
- All of needs you, working and snoozed are returned. Unseen is capped at 50; `more: true` when there are others
  (`GET /api/chats?profile=` pages them).
- `counts` counts items (two approvals in one chat are 2), and `counts.unseen` counts all of them, not only the 50.
- A list never holds a chat, an approval, a title or a count of another profile.

### Events

- `chats.changed` (exists), with the full chat, is now also sent when an approval is added or resolved (any
  decision, a timeout too), a run starts or ends, a failure is recorded, on settle, snooze and wake, and when a snooze
  ends. For these the server sends it once per change of the chat's `running` or `inbox` (a status repeated while a
  run streams sends nothing). As before it goes to every connection and is not sent for hidden chats.
- New, to every connection: `{"type":"inbox.changed","profile":"<id>","counts":{…}}` (plus the envelope `v`, `seq`).
  At most once in 250 ms per profile, sent 250 ms after the first change of a burst, and only when that profile's
  list or counts differ from what was last sent. `counts` are of that profile alone.
- Nothing is replayed. A client that reconnects reads `GET /api/inbox` again. A snooze that ended while the server
  was down sends no event.
- When a snooze ends the server sends `chats.changed` for the chat and then `inbox.changed`; this also works across
  a server restart and for the longest snooze (30 days).

### What the app must not assume

- `until` is checked against the server's clock: a choice less than a minute ahead is refused with 400.
- `expiresInMs` in an item is as of the response (`at`); count down from `expiresAt`. An approval answered elsewhere
  or timed out answers 404 on `POST /api/brain/approvals/:id`.
- `chats.changed` and `inbox.changed` go to every connection whatever profile is shown; filter by `chat.profile` and
  `profile`. Use another profile's `inbox.changed` for its dot only, never for a number or a title.
- Settle and snooze are not undone by the server; hold the call back for Undo.
- An older app, new server: a snoozed chat still shows unread; a settled chat is read.

### In the app

`InboxRepository` (one list per profile, kept on the phone per server and profile), `feature/inbox/` (`InboxLogic`, `InboxScreen`).
Fake: `FakeInbox` (JVM tests); tests under `app/src/test/.../inbox/`.

- Without `features.inbox` the app asks none of this and shows nothing of it: no drawer row, no dot, Back and notifications as before.
- The drawer number is the count of this profile's needs-you items. Another profile is only ever a dot on its chip: at connect and on a
  profile switch the app reads the other profiles' lists once and keeps a yes or no, and from `inbox.changed` of another profile it keeps the same.
- An approval row shows `detail` through `ApprovalText.visible` and offers Allow only when the text is whole (`truncated` false, not
  possibly cut by an older server); otherwise Open and Deny. It draws six lines and says how many more there are. A swipe never answers one.
  A 404 on the answer shows "Expired" until the next list; it is not sent again.
- Settle and snooze are sent when the Undo bar has gone (4 s) or the screen is left; Undo sends nothing. Nothing is queued while offline.
- A run that ends in `error` notifies as "Failed" when the chat turns `needs_you`/`failed`; a chat that is `snoozed` does not notify for a finished run.

## Connectors

The connectors of the server's claude.ai account (mail, a calendar, ...) in Claude Code chats. There is one Claude account
per server, so every profile sees the same ones; each profile has its own switches and its own "always allow".
`GET /api/server-info` has `features.connectors: 1`. Absent: nothing of this shows anywhere in the app.
`features.connectorDefault: 1`: one connector can go back to the default, and each has `blocked`. Absent: the way back does
not show. The server's own answers to both apps' tests: `docs/fixtures/connector-default.json`.

### Calls

| Call | Meaning |
|---|---|
| `GET /api/profiles/:id/connectors` | The list, from what the server knows. The very first call and `?refresh=1` ask Claude and take 1 to 25 s. |
| `PATCH /api/profiles/:id/connectors` | `{"newConnectors": "on" or "off"}`, the profile's default. Answers the whole list, without asking Claude. |
| `GET /api/profiles/:id/connectors/:connector` | `{"connector": Connector}` with `tools`. |
| `PATCH /api/profiles/:id/connectors/:connector` | `{"on": bool}` answers `{"connector", "applies"}`. Off counts at once (`now`), on from the next message (`next_message`). |
| the same call | `{"followsDefault": true}` takes the person's choice away: the profile's default counts again, now and whenever it changes. The same answer; `next_message` only when that switched it on. |
| `POST .../:connector/sign-in` | `{}` answers `{"url", "message"}`. No link: 502 `no_link`. |
| `POST .../:connector/check` | `{}` tries it again and answers `{"connector", "message"}`; the message is shown. |
| `PUT .../:connector/always` | `{"tool", "allow"}` answers `{"connector"}`. 409 for a tool that only reads or that deletes. |
| `PATCH /api/profiles/:id/access` | `{"accountConnectors": bool}`: whether the profile's Claude chats use connectors at all. The switch of each connector, the default and every "always allow" are kept while it is off. |

```json
{ "profile": "work", "available": true, "reason": null, "message": null, "newConnectors": "off", "checkedAt": 1790000000000, "checking": false,
  "connectors": [
    { "id": "Example_Mail", "name": "Example Mail", "state": "ready", "message": null, "on": true, "followsDefault": false, "toolCount": 12, "canSignIn": false, "blocked": false,
      "tools": [ { "name": "send", "readOnly": false, "destructive": false, "asks": true, "alwaysAllowed": false, "canAlwaysAllow": true } ] } ] }
```

- `state`: `ready`, `needs_sign_in`, `connecting`, `not_answering`, `blocked` (by the organization), `off` (in this profile).
  An unknown one is never drawn as ready. `message` is a sentence to show as it is, or null.
- `blocked` is also true while a connector is off here, when `state` hides it. Such a one can be switched off, not on: the app
  shows "Blocked by your organization" and who can change that, and no sign-in, check or permissions.
- `newConnectors` is the profile's default and starts `off` everywhere. It counts for every connector that nobody switched
  by hand in this profile (`followsDefault: true`), also one that is in the list already. One switched by hand (`false`) stays as it is until it goes back to the default.
- The list is shown in the order it comes in: on first, then ready, needing a sign-in, the rest, then by name. The app folds
  those that need a sign-in under one line; for one that is off `canSignIn` says so, as its `state` is hidden.
- `available: false` comes with an empty list, a `reason` and a `message`. The app shows the message; for
  `account_connectors_off` it offers to turn them on, for `claude_off` and `not_signed_in` it opens the profile's Claude page.
  An unknown `reason` is like the others.
- With `available: true` a top-level `message` says that the list is from before.
- Names that differ only in signs can share an `id`; they then share the switch, and neither can be always allowed.
- Changes, sign-in and "always allow" need a person: from inside a run they answer 403 `forbidden`.

### The question

A tool marked as read-only runs. Every other one asks with the approvals of section 6, with an extra field on the
`confirm` request, on `GET /api/brain/approvals` and in the Inbox:

```json
{ "tool": "send", "risk": "connector", "connector": { "id": "Example_Mail", "name": "Example Mail", "tool": "send", "canAlwaysAllow": true } }
```

`detail` begins with `Connector: <name>` and `Tool: <tool>`, a line each, then everything the tool gets. `risk` is
`connector_destructive` for a tool marked as deleting or overwriting. A name over 80 characters is cut in `summary`, never in `detail`.
The question ends with an answer, with Stop, with the run, or after 5 minutes; without an answer the tool does not run.
"Always allow" belongs to that one connector and ends when the account no longer lists it.

### In the app

- Allow follows section 6. "Always allow" stands beside it under the same rule, only when `canAlwaysAllow` is true and the
  tool does not delete. It calls `PUT .../always` first and answers the approval only when that was taken.
- A notification names the connector and the tool and never offers Allow. An Inbox row offers Allow only when it has the
  whole `detail`, the detail names the connector and the tool, and the tool does not delete; "Always allow" too, under the
  card's rule. The row shows 12 lines then and says how many more there are.
- A row whose switch was set by hand says "Set here". Its page says "Set here" or "Follows the default", and for the first has
  "Follow the default", which acts at once.
- On the connector's page each tool with `canAlwaysAllow` is "Ask" or "Always allow". One that deletes says that it always asks.
- Only https links on exactly `claude.ai` or `claude.com` are opened. Back in the app the page calls `check` once.
- Offline the last list shows and nothing can be changed.

## Questions

The agent can ask the person something and end its turn; the answer starts the next one. `GET /api/server-info` has
`features.questions: 1`. Absent: nothing of this shows and nothing is asked.

`Question`: `{ "id": "qst_...", "chatId", "question", "answers": [2 to 4], "createdAt": ms, "status", "answer", "settledAt" }`,
`status` one of `pending`, `answered`, `replied`, `stopped`, `dismissed`, `gone`. Only `pending` waits.

| Call | Meaning |
|---|---|
| `GET /api/questions?profile=` | All that wait in this profile. |
| `GET /api/questions?profile=&chat=` | The last 50 of one chat, in any state. |
| `POST /api/questions/:id/answer?profile=` | `{"answer", "requestId"}`, one of the question's own answers exactly. Answers `{"question", "again"}`; the same `requestId` again gives `again: true` and does nothing. |

- 409 with `reason` `already_answered` or `already_settled`: over, with `message` and `question`. Any other 409: nothing
  happened, the question still waits, and `message` is shown.
- A message typed into the chat settles its question as `replied`.
- There is no push for the app. `chats.changed` comes with `chat.inbox` `state: "needs_you"`, `reason: "question"`; the app
  then reads the questions of that chat. When that chat changes again it reads once more. After every (re)connection it asks
  every profile.
- An Inbox item has `question` in place of `approval`. It can be snoozed, not marked as done.

### In the app

- `data/QuestionsRepository.kt` holds what waits, for the chat, the Inbox and the notifications. An answer to a question always
  has the same request id, so a repeat after a lost reply, or after the app was closed, counts once.
- `notify/QuestionWatcher.kt` says it once per question (kept on disk) and takes the notification back when it is settled
  anywhere or the chat is snoozed. It follows the "Approval needed" switch; in quiet hours it makes no sound. A run that ends
  with a question does not also say that it finished. When a snooze ends the question is said again, once.
- The notification has the answers as buttons, on an unlocked phone only. Android shows three: with four answers there are the
  first two and Open, and the text lists all four.
- "Something else" is the message box of the chat.

## Messages over REST

`POST /api/chats/:id/messages?profile=` with `{"text", "requestId"}` answers `{"sent", "again", "queued"}`. `features.chatMessages: 1`.
For a reply typed in a notification, where the app may have no connection of its own.

- The same `requestId` is the same message, over this call only: the WebSocket does not know these ids. A repeat goes the way
  the first try went.
- It never answers an approval. A question that waits in the chat is settled by it as `replied`.
- 409 with `message`: nothing was sent, and the id can be used again. 404: another profile's chat, or none.

### In the app

- Reply is on the notification of a finished run and of a question with two answers (three buttons are all Android shows). It
  needs an unlocked phone. No approval has it. Without the feature, or for a chat whose profile is not known, it is not offered.
- `data/ReplySender.kt` writes the message to the send ledger before the first try, marked `rest` and "not sent". The id comes
  from the notification and the text, so a second run of the receiver is the same message.
- When it did not go, the notification says why and shows the text, and the chat has it as "Not sent". Retry there repeats the
  same call with the same id. Nothing sends it without a tap.

## Files on a message

Any file, of any type, for the assistant to open with its tools. `features.attachments: 1`; `GET /api/server-info` also has
`"attachments": {"maxBytes", "perMessage"}`. A file goes up first, and the message names it.

| Call | What |
|---|---|
| `POST /api/attachments?profile=` | `{"uploadId", "name", "size"}` → `{"attachment"}`. The same `uploadId` is the same upload: it answers with `received`, and the app goes on from there. |
| `PUT /api/attachments/:id?profile=&offset=` | The raw bytes from `offset`. 409 with `received` when the server has more or less than that. |
| `DELETE /api/attachments/:id?profile=` | For a file that was taken out of the message box. |

`Attachment`: `{"id", "name", "size", "type", "received", "status": "uploading" | "ready" | "sent", "chatId"}`. The prompt (WebSocket or
REST) carries `"attachments": ["att_…"]`, and its text may be empty. A user message in the transcript has
`"attachments": [{"id", "name", "size", "type"}]`. `GET /api/chats/:id/can?profile=` says with `files.ok` and `files.reason` whether this chat takes files.

`clear_queue` gives waiting messages back whole (`features.queueMessages: 1`): `messages: [{"mode", "text", "images", "attachments", "mayBeRead"}]`,
beside the texts in `steering` and `followUp`. A given-back file goes by its id again, in the same chat only.

### In the app

- "Clear" puts the text, pictures and files of `messages` into the message box. The answer comes once: when the connection breaks before it,
  what is then neither in the queue nor in the chat shows as "Not sent" with Retry (`ChatController.clearQueue`).
- Undo stands where Clear was for 10 s, while the box still holds just what came back: the messages go again one by one, under new command
  ids (`TookBack`). It is not offered when one has `mayBeRead`.
- `data/Uploads.kt` copies the file into the app's own folder first (the right to read another app's file ends with its screen),
  counts the bytes itself, and sends 2 MB at a time. A broken connection goes on from what arrived. The copy goes with the
  message, with the X, or after a day.
- The upload starts when the file is added; nothing reaches the assistant before Send. A file belongs to one profile: a new chat whose
  profile changes sends it up again there.
- A message never goes without a file that is still in the box: it says which one is not there yet.
- Pictures go as before, inside the message. Offline, a message with files stays in the box.
- Share to Hearth (`feature/share/`): text, links, pictures and files from other apps. The person picks the profile and a chat; the box
  is filled and nothing is sent. Only `content://` addresses of other apps are read, never the app's own.

## Reminders

Things that happen once, at a time. Present when `GET /api/server-info` has `features.reminders: 1`.

A reminder that comes is written into a chat, and that chat is sent with `chats.changed`, once:
`"inbox": {"state": "needs_you", "reason": "reminder"}, "reminder": {"text", "at", "due", "late"}` (epoch ms). `reminder` is `null` when none
waits, and the newest one otherwise. It waits until the chat is read or settled; a snooze puts it away and brings it back.

Automations have `once` (local time, or `null`), `action` (`remind` or `task`) and `done`. `whenText` says when, or `Done · …`.

### In the app

- `RemindersRepository` holds what waits in every profile, from `chats.changed` and, after each connection, from `GET /api/inbox` of each profile.
- A reminder is told apart by chat and `at`, and is said once, also over a restart. When it was snoozed it is said again as it comes back.
- The notification has the whole text and a reply. It goes away when the reminder was read, settled or snoozed anywhere. It follows
  the switch for automations. It makes its sound in quiet hours too, because the person asked for that time; not when the
  profile's notifications are off.
- In the Inbox a reminder can be settled and snoozed. One that is late says when it was due.
- An automation with `once` shows `whenText`; its time is not edited here and not sent back.

## Ask on the side

Something asked about a chat that does not go into it. Present when `features.sideQuestions: 1`; `GET /api/chats/:id/can` says with
`sideQuestions.ok` whether a chat can. Every call has `?profile=`.

- `POST /api/chats/:id/side-questions` `{text, requestId}` → 202 `{sideQuestion}`. A `requestId` counts once.
- `GET /api/chats/:id/side-questions` → `{sideQuestions}`, newest first. `GET /api/side-questions/:id` → `{sideQuestion}`.
- `DELETE /api/side-questions/:id` discards it, and stops it while it is being answered.
- `POST /api/side-questions/:id/chat` → `{chat}`: a chat of its own. Asked again it is the same chat.

`{id, chatId, question, status: running|done|failed, answer, cut, error, at, becameChat}`. Refusals are 409 with a `message` to show.
The socket says `side.changed` `{profile, chatId, id, status}`, `status` also `discarded`, without any text; the app reads the question then, and
the list after every connection.

In the app: "Ask on the side" in the + menu, with what stands in the message box. While the sheet is closed a line above the box says that an
answer is coming or there. Choices and forms in an answer are only to read.

## Links to older chats

The agent links a chat it looked up as `[title](hearth://chat/<chatId>/<messageId>)`, both URL-encoded; the message may be missing. The app opens
the chat at that message (in a folded part or an older version too), only in the profile on the screen: for a chat of another profile, or one that
is gone, it says so. Any other `hearth:` address shows its title as plain words.

## Newer parts of the `ui` block (`ui2`)

An app that can draw version 2 of the `ui` block says so in `hello`: `capabilities.features` contains `"ui2"`. That is how the
server knows; an app that does not say it reads version 1. The fence, the JSON and every older part are unchanged, and an
older block draws exactly as before. Version 2 adds:

- **Values and formulas.** `slider` (`name`, `min`, `max`, optional `step`, `value`, `unit`, `label`), `pick` (`name`, 2 to 8
  `options`, `value`) and `toggle` (`name`, `label`) set a named value. Any shown text may carry `{formula}` over those names
  (`+ - * / %`, brackets, the functions of the `calc` block such as `round min max abs floor ceil sqrt pow`); a `stat` or `meter` with a `name` gives its own value a
  name. A formula that cannot be worked out is shown as a dash. A control whose name neither a formula nor a button uses is a broken part.
- **`draw`**: `width`, `height`, up to 60 `shapes` (`rect`, `circle`, `line`, `path`, `label`; `tone` instead of a colour;
  `fill`; `share` with `side` fills part of a rect or circle; `label` on a shape), `caption`, `alt`. The app places the
  labels: never under 11 px, never on each other; one without room is numbered and written out under the drawing. A shape
  that cannot be read is left out; a drawing with none left is its caption and labels as words.
- **`lanes`**: `labels` (the shared scale, 2 to 31) and `rows` of `items` with `from`, `to`, `label`, `tone`.
- **Marks beside words**: an item of `list` or `pairs`, or a table cell written as an object (`text`), may carry one of
  `bar`, `ring`, `dots` (with `of`) or `icon` (a name from `docs/fixtures/ui-icons.json`), and a `tone`.
- **`stat`** takes `big`; **`list`** takes `check` (ticked on the device, kept there) and `reveal` (the detail stays
  covered until asked for); **`timer`** takes `seconds` and a `label` and counts down on the device.
- **A small line**: a `stat`, an item of `list` or `pairs`, or a table cell may carry `spark`, 2 to 60 numbers, oldest first
  (`null` for a missing one). In a cell, pair or stat without words of its own the newest number is its words.
- **A figure that counts down**: a `stat` with `until` (`2026-12-31T23:59:00-05:00`; without an offset it is the time of the
  device, a day alone is counted in days) and no `value`. Once over it says how long ago that was. It is worked out only
  while it is on the screen, and shows no seconds where the device asks for less motion. A copy has the moment itself.

An app from before `spark` and `until` ignores both; the server writes the moment, or the newest number, into the reply as
the words it shows.

Rules both apps keep, tested against `ui-parity.json` (the same file as the server's), `docs/fixtures/ui-draw.json` and
`docs/fixtures/ui-icons.json`: a part that breaks a rule falls back to its words, never to an empty frame; a table wider
than its room writes its longest column under each row with the heading in front; a money unit is written in front
("$33.98"); a stacked bar with a single label is one full-width bar whose parts are each named once with value and share.

An app without `ui2` shows a newer part as its words (the version 1 fallback) and ignores marks; only a `{formula}` in a
text would be shown as written, so instructions that ask for formulas go live only once the updated apps are installed.

More rules both apps keep: a free label that names a small shape near it is drawn as that shape's label (not when another shape's outline lies between the two: words outside a shape do not name what is inside it); a drawing is never
taller than 1.25 times the width it has, and empty bands above and below what is drawn are cut away when they are a
tenth of its height or more (not beside controls, where it keeps its frame); a filled path is closed; money with one
decimal is written with two ($74.90); the value of a stat or of a pair never shows a formula as it was written (worked
out, or a dash); a `steps` block written as a JSON object with `items` is read as the same steps; a list whose rows carry a mark or a second line has no bullets; a unit that is
a note (more than six characters, or with a space) is written under its figure; short figures in a row share a line
where their words fit; lane labels that do not fit their bars are written under the lanes, one line a lane, and the same
word on every bar of a lane is said once.

Rules the server's reader and both apps keep alike: a formula also knows `sum(...)` and `avg(...)`, and they
and `min` and `max` take up to 31 values (a week or a month of given numbers, so that no sum is done in the head); a
named `stat` or `meter` whose value is one `round(x, n)` with n of 1 or more hands x on to the formulas that use its name,
not the rounded figure (a cost worked out from "21.4 gal" is the cost of the real amount), except an amount of money
(its unit is a money sign), which is handed on as shown because the rounded amount is what is paid; `compare` written
as a part of a layout is the table it means (names under `left` and `right`, `a` and `b` or `columns`, and rows of a
label with one value a name, or the lines of the `compare` block under `text`), and with other children it is those
children one under the other; the `steps` block written as JSON is read by the server as by the apps; a table cell
written as a list of one is that one; `compare` names or rows written as one line with bars between (`"A | B"`) are those cells; `steps` used as a part is a numbered list of its `lines` (`"1. Title | detail"`, or objects with a title and a detail) under its title; a cell written as a list of one is that one, and a cell that is the text of a mark object (`"{\"text\": ...}"`) is that object; a chart whose `kind` says "stacked" is a stacked bar chart; the children of a
`form` that have a `name` and no `type` are its fields, and `options` written as one line are split at the commas.

Rules both apps keep when drawing: a `{formula}` made of numbers only is worked out in any words, also in a block where nothing can be set (other braces there stay plain words); a money sign written behind a number in a figure, a table cell or a chart label
("2,078 $") is written in front ("$2,078"), and a unit that is a money sign with words ("$ per month") puts the sign in
front and the words behind; a heading row needs two names, so when columns of a table have gone under the rows and
fewer than two named columns are left in the grid, the others go under as well (each row is its first cell with the
other cells under it behind their headings; a column of marks stays); the ticks of a chart carry a number with a money
sign or a short unit, and the words of a unit are said once above the plot; bars of several series stand upright only
when every label fits under its group uncut, otherwise they lie down, one row a label, with the label written in full;
in a plain table a column's share of the width counts its padding, so a short first column keeps room for its word.

A `steps` block shows all of its steps: the one the person is at is marked and has Next and Back under it, the ones
behind it are ticked. A `notice` of level `info` without a title is only its words; the other levels keep their word as
the head. When one row of a `list` has an icon, every row keeps that place, with a dot where it has none. Columns of
words that are compared (more than one column with cells over 18 characters) stay side by side while each has room for
about 20 characters; on a phone, a table of three columns with cells of at most 44 characters does so whenever no word
would be broken. On a phone, a table of three to six columns that has no room for its grid (things with one long note
each still have it written under their row) keeps everything that is compared side by side: the first cell of each row
is a line of its own, and the others stand under it in columns over the whole width, below the headings, which still
sort; a mark stands beside its words or, where that would break one, under them. When a word would still be broken, or a
cell would run over about five lines, each row is written out as a small record. Nothing scrolls sideways. Figures in
one row are equally high, and a fourth one is not left alone under three. In `pairs` a short
value stays at the right edge and a long label wraps beside it.

### Answered in place

A reply can ask for more than a tap on an option. What the person does stays on the device until they press the button;
nothing is sent before that. The answer is their own next message: lines anybody can read, a blank line, and the same as one
line of JSON in a `json` fence, which the chat does not show. The reply reads its answer back from that message, so it shows
what was chosen after a restart and on every other device. What was changed and not sent is kept on the device.

- **`list`** takes `arrange` (the person puts the items in order: dragged by a grip, or with Move up and Move down) and `edit`
  (the words can be changed, items removed and added; at most 40). **`pairs`** takes `edit` (the values can be typed over).
  **`table`** takes `edit`: `true` for every column but the first, or the headings of the columns, `["Cost"]`. A cell with a
  mark or a formula is only read. A last row or `total` whose figures are the sum of those above is added up again while the
  person types; one that was no such sum becomes a dash. In a preview, and in an app from before this, they are plain lists and tables.
- **More than one `choices`** in a layout: a tap picks, and one button under the layout sends them all. A single one is sent by its tap, as before.
- **`button`** beside a `slider`, `pick` or `toggle`: `label` and `send` may name the values as `{name}` (a pick is the words of its
  option, a toggle is yes or no), and the values the words do not name follow as `- Label: value`. A value that only a button names is in use.

| What | Its lines | `id` | `values` |
| --- | --- | --- | --- |
| an order | `Order of Saturday:`, then `1. Market` ... | the block, `/`, the part's `id` or its type and place (`list0`) | `items`, and `was`: where each stood, from 1; 0 is a new one |
| a changed list | `Changes to Packing:`, `- Bag → Warm bag`, `- Removed: Lamp`, `- Added: Rope`; when some also moved, a blank line and `Order:` with all of them | the same | the same |
| a changed table or pairs | `Changes to Budget:`, `- Rent, Cost: $900 → $950`, and the new total | the same (`table0`, `pairs0`) | `changes`: `row`, `n`, `column`, `c`, `from`, `to`; `n` and `c` count from 1 |
| several choices | the title of the layout or `Answers:`, then `- When? June` | the block, `/choices` | the option, or a list of them for `multi`, by the `id` of the question |
| a button with values | its `send` | the block, `/set` | each value by its name: a number, the words of an option, `true` or `false` |

The fence holds `{"hearth":"form","id":...,"title":...,"values":{...}}`, so a server that reads the answer of a form reads these too.

What needs nothing from the reply: a series of a chart is hidden and shown again by its name in the legend (never the last one; the scale
follows), a chart tells the values where it is touched, a table is sorted by its headings, and one with 12 rows or more has
a field that filters its rows. Sliders, picks, toggles, ticks, uncovered answers and countdowns stay as they were left after a restart, on that device.

Both apps keep `ui-answers.json`: which part can be changed, what is sent, and that reading it back gives the same.

## Home layout

The assistant can lay out Home, the page of an empty new chat, arrange the side menu, and set the theme and the accent. One document per
profile. Present when `features.layout` is 1 or more (2 = it may have a `menu`, and may lack a `home`); without it nothing is asked and all is the standard one.

```json
{ "v": 1, "theme": "dark", "accent": "teal", "menu": { "order": ["files"], "hidden": ["brain"] }, "home": [
  { "type": "actions", "items": [ { "label": "Plan my day", "prompt": "Plan my day" } ] },
  { "type": "card", "id": "water", "title": "Water", "ui": { "type": "stat", "label": "Fern", "value": "41", "unit": "%" } },
  { "type": "inbox", "limit": 3 }, { "type": "projects", "limit": 4 }, { "type": "chats", "limit": 5 } ] }
```

- All but `v` may be absent. Without `home` it is the standard Home, without `menu` the standard side menu.
- `menu`: the parts `projects`, `chats`, `files`, `brain`, `controls`, in this order unless `order` names some to come first. `hidden` may name any but `controls`.
- `GET /api/profiles/:id/layout` → `{layout, rev, revs}`. `layout: null`, `rev: 0` is the standard Home.
- `POST /api/profiles/:id/layout/restore` `{rev}` → `{layout, rev, previous}`; 409 when that one is no longer kept.
- `POST /api/profiles/:id/layout/reset` `{}` → `{layout: null, rev: 0, previous}`.
- The socket says `layout.changed` `{profile, rev, layout}`. `rev` names a layout, it does not count up: an undo brings an older one back, and new
  content for a card keeps it. What happened without a connection is not sent again: the app reads the layout after every connection.
- A card with `live` keeps itself up to date: see "Live cards".
- The tool's result in a chat has `details` `{kind: "layout", action: "set", profile, rev, previous, note}`: the app draws a card with Undo
  (`restore` to `previous`), as long as `rev` is the one in use.

What the app holds itself to:

- Settings, the Inbox, New chat, approvals, the search and the profile switch are not in a layout and cannot be changed by one. Controls can be moved in the
  menu, never hidden: a `controls` in `hidden` is ignored. What is hidden opens from Settings, "Hidden in the menu".
- A part it does not know is left out (`apps`, and shortcuts to an app, are drawn by no version yet). When nothing is left, the last good layout
  stays and a line says so.
- A shortcut puts its text in the message box, under what is there, and never sends it. An approval on Home only opens its chat.
- A card says that Hearth wrote it. Its nodes are `text stat meter pairs list tags table chart timeline stack grid`, text with bold, italic and code; a link is only its words, and nothing in it can be tapped.
- Nothing moves while a finger is on Home or the menu, and a tap within 400 ms of a change does nothing.
- "Back to the standard layout" in Settings works without a connection; the server is told later, unless it has another `rev` by then.
- A theme or an accent the person picks in Settings wins on that phone until the next `rev`.
- A layout that stopped the app while it was drawn is not drawn again.

## Live cards

A card on Home that keeps itself up to date: the server reads a source again and again and puts the newest values into the card. No model is
asked for that. Present when `features.widgets: 1`; without it nothing below is asked or shown. Examples both apps are tested against:
`docs/fixtures/live-widgets.json`.

```json
{ "type": "card", "id": "disk", "title": "Disk",
  "ui": { "type": "stack", "children": [ { "type": "meter", "label": "Used", "value": 41, "unit": "%" }, { "type": "text", "text": "Updated 2:05 PM" } ] },
  "live": { "id": "wgt_0123456789abcdef", "state": "ok", "at": 1798052700000, "triedAt": 1798052700000, "error": null, "reason": null, "every": 300 } }
```

- `ui` is always a whole ordinary card. An app that knows `live` draws `children[0]` and its own line, as long as `ui` is a stack of exactly two.
- `state`: `ok`; `stale` (the newest try failed, or there was none for too long: the values are the last good ones); `off` (the person switched it
  off); `removed` (no longer kept: draw `ui` as it is). `at` is when the values were true, `triedAt` the newest try, both in ms. `error` is one sentence to show.
- `reason` is the same for a program: `waiting` (read again any moment) and `look` (read again when its chat is open), which are no failures; `failed`;
  `late` (not read for too long); `archived` (its project); `deleted` (its chat or project, or the card itself when `removed`); `unavailable` (switched off
  on this server); `off_person`; `off_server` (newer cards took its place); `replaced` (the
  assistant made it again in the same turn). Null while `ok`. The app goes by it, and by the sentence when a server does not
  send it or the word is new.
- New values keep the `rev` of the layout. `layout.changed` is sent for them only while somebody looks; otherwise a source is read at most
  every 15 minutes, without an event.
- When the server has them switched off, or is older, `live` is only the id and is ignored.

All calls are under `/api/profiles/:id/widgets`. A no is `{error, message, what}` with `what` = `feature`, `profile` or `widget`.

- `GET` → `{widgets: [{id, place, source, fields, every, span, approved, on, state, at, triedAt, error, reason, nextAt, createdAt}]}`. `place` is
  `{type: "home", card, title}`, `{type: "project", project, name, card, title}` (see "Cards on a project's page"),
  `{type: "chat", chat, name, card, title}` with the chat's title as `name` (see "Live cards in a chat"), or null for one that is kept only for Undo. `source` is `{type: "command", script}`, `{type: "device", entity}` or
  `{type: "hearth", fact, project?}` with `fact` one of `inbox reminder project_checks project_changes project_release`.
- `POST /look` `{}` → `{ok, forMs: 120000}`: somebody looks. Reading the layout counts as looking too.
- `POST /:wid/refresh` `{}` → `{widget}` after the reading, which may take 20 seconds. A reading that failed is a 200 with `stale`. 409 when it is off,
  429 with `retryAfterMs` within 10 seconds of the last try.
- `POST /:wid/on` `{on}` → `{widget}`. On again reads at once; the answer may come before the reading ends.
- `GET /:wid/history?hours=24` → `{fields, points: [{at, values}]}`, oldest first, 1 to 720 hours. No app asks for it yet.
- `DELETE /:wid` → `{ok: true}`, with its values and history. A card that had it says so.

The assistant makes one with `live` on a card in `hearth_layout`. A script is asked for first, with `risk: "live_card"`.

What the app holds itself to:

- The age is worked out from `at` on the device and goes on, for a kept copy too. Without a connection the line says so first.
- An event with the same `rev` changes the value in place: no Undo, no reset of a theme the person picked, nothing moves.
- `look` when Home comes on screen and once a minute while it is there, never from the background. After more than two minutes without
  one the app reads the layout again, since no event told it what changed.
- The line under the card is the only thing that can be tapped: "Refresh now", and the way to "Live cards" in the profile's settings. There each has
  its switch, its script on request, and Delete, which asks first.
- The question about a script shows all of it, and cannot be allowed from a notification.
- `null` in a chart is a gap. Nothing is drawn across it.
- Its line and "Written by Hearth" are one quiet line, which wraps between the two where it does not fit.
- Everything here is by the id of the live card and does not know where the card is shown.

## Cards on a project's page

The assistant puts cards on a project's page, as it does on Home: the same cards, live or not. Present when `features.projectCards: 1`; without it
nothing below is asked and the page looks as it always did. Examples both apps are tested against: `docs/fixtures/project-pages.json`.

```json
{ "v": 1, "cards": [ { "type": "card", "id": "plan", "title": "Plan", "ui": { "type": "text", "text": "Paint first, then the roof." } } ] }
```

A page has its own line of revisions (`rev`) and has nothing to do with the Home of its profile. `page` is null, with `rev` 0, for one nobody made.

- `GET /api/projects/:id/page` → `{profile, projectId, page, rev, revs}`. Reading it counts as looking.
- `POST /api/projects/:id/page/look` `{}` → `{ok, forMs: 120000}`: somebody looks.
- `POST /api/projects/:id/page/restore` `{rev}` → `{profile, projectId, page, rev, previous}`; 0 is the page without cards. 409 when that one is no longer
  kept, or the project is archived.
- `POST /api/projects/:id/page/reset` `{}` → the same, without cards. No app asks for it yet.
- A 404 has `what` = `project` or `feature`.
- Event `page.changed` `{profile, projectId, rev, page}`: another page, or new values under the same `rev`. New values come only while somebody looks.
- The tool's result has `details: {kind: "page", action: "set", profile, projectId, rev, previous, note}`. `action: "card_set"` is new values on a card.
- Refresh, the switch and Delete of a live card are those of "Live cards", under the profile of the project.
- Archived: nothing is read. Its live cards are `stale` with the error "This project is archived.", `nextAt` is null, and a refresh is a 409.

What the app holds itself to:

- The cards stand under New chat and over the chats, as many as arrive. The card, its line and its menu are those of Home.
- No tap counts on what moved because cards came or went.
- A page is read when it is opened, after a reconnect, and when its project is archived or restored. An event is only for a page that was read.
- `look` when the page comes on screen with a live card on it and once a minute while it is there, never from the background. After more than two
  minutes without one the page is read again.
- "Project page changed" in the chat has its own Undo, there as long as the page is still the one that chat made. It calls `page/restore`, never the layout.
- An archived project's cards say "Archived" and their age, without a warning, and nothing offers to read them. The desktop app has no page for an
  archived project; there only the list of live cards says it.
- A page without cards has one quiet line that tells how to ask for one.
- "Live cards" names the project of a card first.

## Live cards in a chat

A live card inside an answer, which shows the values of now whenever the chat is opened again. Present when `features.chatCards: 1`; without it
nothing below is asked and the block is drawn as it was written. Examples both apps are tested against: `docs/fixtures/chat-cards.json`.

The answer has an ordinary `ui` block whose root names the card. An app that does not know `live` draws the values of then, with their date:

```json
{ "type": "stack", "live": "wgt_0123456789abcdef", "children": [ { "type": "meter", "label": "Used", "value": 41, "unit": "%" },
  { "type": "text", "text": "As of Dec 25, 2026, 2:05 PM" } ] }
```

- `GET /api/chats/:id/cards` → `{profile, chatId, cards: [{id, title, createdAt, ui, live, keep: {home, page}}]}`. Reading it counts as looking. `ui` and
  `live` are those of "Live cards". `keep` says where the card may be kept.
- `POST /api/chats/:id/cards/look` `{}` → `{ok, forMs: 120000}`: somebody looks.
- `POST /api/chats/:id/cards/:wid/keep` `{place: "home" | "page"}` → `{place, projectId, card, rev, previous}`, or 202 `{asking: true, place, projectId}` when a person has to
  allow it first: the approval appears in the chat. A 409 has a sentence to show. `projectId` is the project whose page it is on, null for
  Home. What is kept is a copy; the card in the chat stays.
- Undo of a kept card is the `restore` of the layout or of the project's page, with `previous`.
- Event `chat.card` `{profile, chatId, card}`: one was made, switched or deleted (`live.state: "removed"`), or has new values. New values come only while
  somebody looks. It may arrive before the answer that has the block.
- Event `chat.kept` `{profile, chatId, card, place, projectId, ok, rev, previous, message}`: how it ended after a 202. It goes to every app of the person.
- The tool's result has `details: {kind: "live_card", profile, chatId, id, title}`.
- Refresh, the switch and Delete are those of "Live cards", under the profile of the chat.
- When there are too many, newer cards switch older ones off: `off_server`, with an `error`. `off_person`, or no `error`, is the person's own switch.
- `stale` with "It is being read again now." or "It is read again when its chat is open." is not a failure (`waiting`, `look`). With "This chat is deleted."
  or "This project is archived." nothing reads it (`deleted`, `archived`).

What the app holds itself to:

- A block is live only when its id is one of this chat's cards. Until they are known, offline, and for a deleted card, the block is drawn as it was
  written. A chat that shows no such block asks for nothing.
- Nothing scrolls. New values are drawn in place, and the room of a card never gets smaller while the chat is open. When it has to grow, what stands under
  it stays where it is at the end of the chat, and when its top is over the edge of the screen; else what stands over it does.
- `ui` can have another shape with every reading: the first has figures only, and the graph comes with a later one. All of it is drawn again. A `unit`
  is drawn as it is, with the space it begins with (" of 11.6 GiB").
- `look` when the chat comes on screen and once a minute while it is there, never from the background or for a chat that something covers. After more than
  two minutes without one the cards are read again.
- When no answer of the same turn has the block, the card of the tool's result is drawn under that step, once, after the turn has ended.
  It is left out when a later card of the turn has the same title (case and spaces aside), or its `reason` is `replaced`: it was made again.
- Copy takes the values that are shown, with "As of" and their time, and without the id. An older version of an answer keeps the values of then.
- Only the app that asked to keep a card says how that ended. After a 202 it says "Needs your approval in this chat", except at the end of the chat, where
  the approval comes in sight by itself.

## Change a message

A person changes one of their messages, or tries it again, and the chat goes on from there. Present when `features.again: 1`;
`GET /api/chats/:id/can` says with `again.ok` whether a chat can. Only the conversation goes back, files and commits stay as they are.

- `GET /api/chats/:id/again?profile=&message=<entry id>` → `{ok, reason, message, text, mayHaveChanged}`. Changes nothing.
- `POST /api/chats/:id/again?profile=` `{messageId, requestId, text?}`. Without `text`: the same message. A `requestId` counts once, so a call
  whose answer was lost is repeated with the same one. 409 has a `message` to show.

The transcript only grows. Before the new message stands `{"type": "custom", "customType": "hearth-rewind", "id": "M", "data": {"from", "version"}}`:
everything from message `from` to the end leaves the chat and is the version before; the next message of the person is version `version`.
A mark whose `from` is not known here is ignored, and so is one named by a `hearth-rewind-undone` entry (`data.of`).

### In the app

- Long press on one's own message: "Change message" and "Try again", only while nothing runs and where the server allows it.
- With `mayHaveChanged` the app says what stays before it sends. Without it, "Try again" goes at once.
- "2 of 2" under a message opens the older versions. They are only to read: nothing in them can be chosen or sent.
- An answered approval goes with the version it was asked in. One that waits is always shown.
