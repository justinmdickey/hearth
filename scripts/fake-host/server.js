#!/usr/bin/env node
// A small fake pi-host for emulator checks: speaks the Hearth protocol over /ws plus a few REST routes, with fake data only.
// Usage: node scripts/fake-host/server.js [port]    (the app connects to http://10.0.2.2:<port>, any token)
// Test hooks (GET): /_log (what the app sent), /_reset
// Projects (1.29): three invented projects to look at; see projectsApi for what is and is not answered.
const http = require('http'), crypto = require('crypto');
const PORT = +(process.argv[2] || 18787);
const log = [];
const now = () => new Date().toISOString();
const sessions = [];
function addSession(id, name, first, ageMin, count = 0) {
  const t = new Date(Date.now() - ageMin * 60000).toISOString();
  sessions.push({ id, name, cwd: '/workspace', created: t, modified: t, messageCount: count, firstMessage: first, running: false, status: 'idle', approvals: 'on', scope: 'user', engine: 'pi' });
}
addSession('sess-current', 'Dinner plans', 'what should we cook this week', 5);
addSession('sess-old-1', null, 'help me compare two electricity plans', 90);
addSession('sess-old-2', 'Trip to the coast', 'plan a weekend trip', 600);
addSession('sess-old-3', 'e2e-18-check', 'ignore me', 700);
addSession('sess-empty', null, '', 800);
const entries = { 'sess-current': [
  { type: 'message', id: 'e1', parentId: null, timestamp: now(), message: { role: 'user', content: [{ type: 'text', text: 'what should we cook this week' }], timestamp: Date.now() - 300000 } },
  { type: 'message', id: 'e2', parentId: 'e1', timestamp: now(), message: { role: 'assistant', stopReason: 'stop', timestamp: Date.now() - 299000, content: [{ type: 'text', text: 'Start with a **lentil stew** and a tray bake.' }] } } ] };
const artifacts = [{ id: 'a_0123456789abcdef', title: 'Weekly meal plan', created: now(), pinned: false, session: 'sess-current', message: 'e2', automation: null }];
const files = [{ path: 'notes/plan.txt', name: 'plan.txt', type: 'txt', mime: 'text/plain', size: 12, modified: now(), pinned: false, session: null, message: null, automation: null }];
let usage = { tokens: 42000, maxTokens: 200000, percent: 21 };
const conns = new Set();

// ---- 1.10 providers and models ----
const PROVIDERS = [{ id: 'llm-collective', name: 'LLM Collective', enabled: true, key: 'sk-local-a1b2', builtin: true, baseUrl: 'https://example.invalid/v1', fetchedAt: new Date(Date.now() - 12 * 60000).toISOString() }, { id: 'openrouter', name: 'OpenRouter', enabled: true, key: '', builtin: true, baseUrl: 'https://openrouter.ai/api/v1', fetchedAt: null }, { id: 'my-box', name: 'My box', enabled: true, key: '', builtin: false, baseUrl: 'http://my-box.local:8080/v1', fetchedAt: new Date(Date.now() - 3 * 3600000).toISOString() }];
const LEVELS = { 'qwen4-35b-a3b': ['off', 'low', 'medium', 'high'], 'small-8b': ['off'], 'anthropic/claude-sonnet-5-5': ['minimal', 'low', 'medium', 'high', 'xhigh'] };
const MODELS0 = [
  { id: 'qwen4-35b-a3b', name: 'Qwen4-35B-A3B', provider: 'llm-collective', input: ['text', 'image'], contextWindow: 262144, cost: { input: 0, output: 0 } },
  { id: 'small-8b', name: 'Small 8B', provider: 'llm-collective', input: ['text'], contextWindow: 32768, cost: { input: 0, output: 0 } },
  { id: 'anthropic/claude-sonnet-5-5', name: 'Anthropic: Claude Sonnet 5.5', provider: 'openrouter', input: ['text', 'image'], contextWindow: 1000000, cost: { input: 3, output: 15 } },
  { id: 'my-local-7b', name: 'my-local-7b', provider: 'my-box', input: ['text'], contextWindow: null, cost: { input: 0, output: 0 } },
  { id: 'meta/llama-4-70b', name: 'Llama 4 70B', provider: 'openrouter', input: ['text'], contextWindow: 131072, cost: { input: 0.35, output: 0.4 } },
  { id: 'google/gemini-3-flash', name: 'Gemini 3 Flash', provider: 'openrouter', input: ['text', 'image'], contextWindow: 1048576, cost: { input: 0.1, output: 0.4 } },
];
const MODELS = MODELS0.map(m => ({ ...m, reasoning: (LEVELS[m.id] || ['off']).length > 1, thinkingLevels: LEVELS[m.id] || ['off', 'minimal', 'low', 'medium', 'high'] }));
let curModel = MODELS[0];

// ---- 1.15 Claude Code integration: per-profile models, slash commands, panels (invented values, the server's shapes) ----
const CLAUDE_LEVELS = ['auto', 'low', 'medium', 'high', 'xhigh', 'max'];
const claudeModel = (id, name, description, contextWindow, available, extra = {}) => ({ id, name, api: 'claude-code', provider: 'claude-code', reasoning: true, input: ['text', 'image'],
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow, maxTokens: 64000, thinkingLevels: CLAUDE_LEVELS, available, ...extra, description });
// The profile-filtered list: opus, sonnet, haiku, fable, opusplan (best and the [1m] aliases are accepted but not listed).
const CLAUDE = [
  claudeModel('opus', 'Claude Opus', 'Most capable', 1000000, true, { resolvedModel: 'claude-opus-5-5' }),
  claudeModel('sonnet', 'Claude Sonnet', 'Fast and capable', 1000000, true, { resolvedModel: 'claude-sonnet-5-5' }),
  claudeModel('haiku', 'Claude Haiku', 'Fastest', 200000, null),
  claudeModel('fable', 'Claude Fable', 'Claude Fable', 1000000, false, { reason: 'Not available on this plan' }),
  claudeModel('opusplan', 'Claude Opus Plan', 'Opus plans, Sonnet does the work', 1000000, null),
];
let thinking = 'auto';
const hearthCmd = (name, description, run, target, argumentHint) => ({ name, aliases: [], description, ...(argumentHint === undefined ? {} : { argumentHint }), source: 'hearth', run, target });
const passCmd = (name, description, source, argumentHint) => ({ name, aliases: [], description, ...(argumentHint === undefined ? {} : { argumentHint }), source, run: 'prompt' });
// Hearth's own commands in the catalogue's order: model, usage, context, effort, compact, new (effort on Claude Code only).
const hearthCommands = claude => [
  hearthCmd('model', 'Switch model', 'picker', 'model', '[name]'),
  hearthCmd('usage', "Plan limits and this chat's cost", 'panel', 'usage'),
  hearthCmd('context', 'What fills the context window', 'panel', 'context'),
  ...(claude ? [hearthCmd('effort', 'Set the thinking effort', 'picker', 'effort', '[level]')] : []),
  hearthCmd('compact', 'Summarise the conversation to free up context', 'client', 'compact', '[instructions]'),
  hearthCmd('new', 'Start a new chat', 'client', 'new'),
];
const HEARTH_CMDS = hearthCommands(false);
const CLAUDE_CMDS = [...hearthCommands(true),
  passCmd('review', 'Review a pull request', 'claude'),
  passCmd('simplify', 'Simplify the changed code', 'claude'),
  passCmd('garden-plan', "Plan the week's garden jobs", 'skill', '[month]'),
  passCmd('tidy-notes', 'Claude Code command', 'command'),
  passCmd('notes:sync', 'Claude Code plugin command', 'plugin'),
];
const rateSeenAt = Date.now();
const RATE = () => { const s = Math.floor(Date.now() / 1000); return { status: 'allowed_warning', rateLimitType: 'seven_day', utilization: 0.82, resetsAt: s + 2 * 86400, fiveHour: { utilization: 0.37, resetsAt: s + 3 * 3600 }, sevenDay: { utilization: 0.82, resetsAt: s + 2 * 86400 }, overageStatus: 'rejected', isUsingOverage: false }; };
const WEEKDAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
// "Thu 9:00" in the asked time zone (?tz=), else the host's.
function resetLabel(epochSeconds, tz) {
  try {
    const f = new Intl.DateTimeFormat('en-US', { timeZone: tz || undefined, weekday: 'short', hour: 'numeric', minute: '2-digit', hourCycle: 'h23' }).formatToParts(new Date(epochSeconds * 1000));
    const g = t => (f.find(x => x.type === t) || {}).value; return `${g('weekday')} ${Number(g('hour'))}:${g('minute')}`;
  } catch { const d = new Date(epochSeconds * 1000); return `${WEEKDAYS[d.getDay()]} ${d.getHours()}:${String(d.getMinutes()).padStart(2, '0')}`; }
}
// "just now", "12 min ago", else the clock time: how old the plan-limit figures are.
const asOf = (at, tz) => { const age = Date.now() - at; return age < 60000 ? 'just now' : age < 3600000 ? `${Math.floor(age / 60000)} min ago` : resetLabel(Math.floor(at / 1000), tz); };
const pairs = rows => ({ type: 'pairs', items: rows.map(([label, value]) => ({ label, value })) });
function panelFor(name, claude, tz) {
  const ctx = `${(usage.tokens / 1000).toFixed(1)}k of ${usage.maxTokens >= 1000000 ? usage.maxTokens / 1000000 + 'M' : Math.round(usage.maxTokens / 1000) + 'k'} (${Math.round(usage.percent)}%)`;
  if (name === 'usage' && claude) {
    const r = RATE(); const fiveR = resetLabel(r.fiveHour.resetsAt, tz); const weekR = resetLabel(r.sevenDay.resetsAt, tz);
    const chat = [['Cost (est.)', '$0.42'], ['Context', ctx], ['Tokens', '52.3k in · 3.1k out']];
    return { title: 'Usage', text: [`Session (5 h): 37% · resets ${fiveR}`, `Weekly (7 d): 82% · resets ${weekR}`, 'Status: Close to the limit', 'Extra usage: Not available', `As of ${asOf(rateSeenAt, tz)}`, ...chat.map(([k, v]) => `This chat · ${k}: ${v}`)].join('\n'), ui: { type: 'stack', children: [
      { type: 'section', title: 'Plan limits', children: [
        { type: 'notice', level: 'warning', text: `Weekly limit nearly reached; resets ${resetLabel(r.resetsAt, tz)}` },
        { type: 'meter', label: `Session (5 h) · resets ${fiveR}`, value: 37, min: 0, max: 100, unit: '%' },
        { type: 'meter', label: `Weekly (7 d) · resets ${weekR}`, value: 82, min: 0, max: 100, unit: '%', level: 'warning' },
        pairs([['Status', 'Close to the limit'], ['Extra usage', 'Not available']]),
        { type: 'text', text: `As of ${asOf(rateSeenAt, tz)}` } ] },
      { type: 'section', title: 'This chat', children: [pairs(chat)] } ] } };
  }
  if (name === 'usage') { const rows = [['Context', ctx], ['Tokens', '42.0k in · 1.2k out']]; return { title: 'Usage', text: rows.map(([k, v]) => `This chat · ${k}: ${v}`).join('\n'), ui: { type: 'section', title: 'This chat', children: [pairs(rows)] } }; }
  return null;
}
const pv = p => ({ id: p.id, name: p.name, kind: 'openai', baseUrl: p.baseUrl, builtin: !!p.builtin, fetchedAt: p.fetchedAt, configured: !!p.key, enabled: p.enabled, modelCount: (p.key || !p.builtin) && p.enabled ? MODELS.filter(m => m.provider === p.id).length : 0, status: (p.key || !p.builtin) ? 'ok' : 'no_key', error: null, keyHint: p.key ? '…' + p.key.slice(-4) : null });
const hidden = new Set();   // ids left out of sessions.list (they still attach): the "saved session missing from the list" case

function frame(ws, o) { ws.seq = (ws.seq || 0) + 1; send(ws, JSON.stringify({ v: 1, seq: ws.seq, ...o })); }
function send(ws, text) {
  const b = Buffer.from(text); let h;
  if (b.length < 126) h = Buffer.from([0x81, b.length]);
  else if (b.length < 65536) { h = Buffer.alloc(4); h[0] = 0x81; h[1] = 126; h.writeUInt16BE(b.length, 2); }
  else { h = Buffer.alloc(10); h[0] = 0x81; h[1] = 127; h.writeBigUInt64BE(BigInt(b.length), 2); }
  ws.socket.write(Buffer.concat([h, b]));
}
const ok = (ws, id, data) => frame(ws, { type: 'result', id, ok: true, data });
const fail = (ws, id, code, message) => frame(ws, { type: 'result', id, ok: false, error: { code, message } });
const ev = (ws, sid, event) => frame(ws, { type: 'pi.event', sessionId: sid, event });
const sleep = ms => new Promise(r => setTimeout(r, ms));

const fence = (n, b) => '```' + n + '\n' + b + '\n```';
const SAMPLES_EXTRA = {
  uicrash: '```ui\n' + require('fs').readFileSync(__dirname + '/../../app/src/test/resources/fixtures/ui-crash-1219.json', 'utf8').trim() + '\n```',
  uibroken: '```ui\n{"type":"stack","children":[{"type":"text","text":"Page ready"},{"type":"sources","items":[{"title":"Notes","file:"files/x.html"}]},{"type":"stat","label":"Items","value":"3"}]}\n```',
  uipartial: '```ui\n{"type":"stack","children":[{"type":"text","text":"This part works"},{"type":"stat","label":"No value"}]}\n```',
  uifail: '```ui\n{"type":"stat","label":"x"}\n```',
};
const SAMPLES = {
  choices: fence('choices', 'Which day suits you?\n- Tuesday 3 PM\n- Wednesday 10 AM\n- Friday 9 AM'),
  form: fence('form Trip details', 'city | text | City | required | placeholder=Where to?\nnights | number | Nights | min=1 | max=30 | default=3\nstart | date | Start date | default=2026-12-24\nseat | choice | Seat | options=Window, Aisle | default=Window\nextras | multi | Extras | options=Bags, Meal, Lounge | default=Bags\nflex | toggle | Flexible | default=off\nsubmit: Book it'),
  map: fence('map', 'Place: Cafe Central\nAddress: Herrengasse 14\nNote: Closed Mondays') + '\n\n' + fence('map', 'From: Vienna\nTo: Salzburg\nDistance: 295 km\nDuration: 2 h 50 min\nMode: drive'),
  weather: fence('weather', 'Place: Vienna\nUnits: C, km/h, mm\nNow: 3 | cloudy | feels 0 | wind 12 | humidity 78\n' + [10,11,12,13,14,15,16].map((h,i)=>`Hour: 2026-12-19T${h}:00 | ${3+i} | ${i>3?'rain':'cloudy'} | ${i*10}`).join('\n') + '\nDay: 2026-12-19 | 0 | 5 | rain | 1.2\nDay: 2026-12-20 | -2 | 3 | snow | 3'),
  audio: fence('audio', 'Title: Morning briefing\nSrc: files/briefing.wav\nDuration: 0:03') + '\n\n' + fence('audio', 'Title: Missing\nSrc: files/missing.mp3') + '\n\n' + fence('audio', 'Title: Deleted\nSrc: files/gone.mp3'),
  device: fence('device', 'Entity: light.kitchen\nName: Kitchen light') + '\n\n' + fence('device', 'Entity: lock.front_door') + '\n\n' + fence('device', 'Entity: light.offline') + '\n\n' + fence('device', 'Entity: switch.nope'),
  details: '````details More about the warranty\nCovers parts and labour for **2 years**.\n````',
  diff: fence('diff src/app.py', '@@ -1,3 +1,3 @@\n def total(xs):\n-    return sum(xs)\n+    return sum(x for x in xs if x is not None and x > 0 and x < 1000000 and x != 13)'),
  timeline: fence('timeline Project plan', 'Dec 20 | Kickoff | Everyone in the room\nJan 8 | Design review\nFeb 1 | Beta | Invite 20 testers'),
  compare: fence('compare Two laptops', 'Aria | Brisa\nPrice | $199 | $299\nBattery | 40 min | 70 min\nPick: Brisa'),
  steps: fence('steps Change a tire', '1. Loosen the lug nuts | Turn counter-clockwise.\n2. Jack up the car | Under the frame.\n3. Swap the tire'),
  sources: fence('sources', 'Tyre safety guide | https://example.org/tyres | Updated 2026\nTrip notes | files/notes.txt'),
  chart: fence('chart bar stacked', 'unit: $ thousand\n| Month | Food | Rent | Fun |\n|---|---|---|---|\n| Oct | 1.2 | 2.0 | 0.4 |\n| Nov | 1.4 | 2.0 | 0.9 |'),
  table: '| Item | Qty | Price | Where | Notes |\n|---|---:|---:|---|---|\n| Tent | 1 | 120 | Shop A | Light |\n| Stove | 2 | 45 | Shop B | Gas |',
};
const textFor = msg => { if (/^work/i.test(msg || '')) return 'WORKDEMO Done: the bins go out on Thursday.'; const m = /^show (\w+)/i.exec(msg || ''); if (m && (SAMPLES_EXTRA[m[1].toLowerCase()] ? SAMPLES_EXTRA : SAMPLES)[m[1].toLowerCase()]) return 'Here it is.\n\n' + (SAMPLES_EXTRA[m[1].toLowerCase()] ? SAMPLES_EXTRA : SAMPLES)[m[1].toLowerCase()]; return 'Here is a **fake reply** to: ' + msg + '. It streams in a few words at a time so the pacing can be seen.'; };

// Devices: an allowlist, one read-only (safety), one the home system cannot reach.
const devices = {
  'light.kitchen': { entity_id: 'light.kitchen', domain: 'light', name: 'Kitchen light', state: 'on', brightness: 60 },
  'lock.front_door': { entity_id: 'lock.front_door', domain: 'lock', name: 'Front door', state: 'locked' },
  'light.offline': { entity_id: 'light.offline', domain: 'light', name: 'Hall light', state: 'on', down: true },
};
const view = d => d.domain === 'lock'
  ? { entity_id: d.entity_id, domain: 'lock', name: d.name, state: d.state, display: 'Locked', available: true, readonly: true, readonly_reason: 'safety', updated: now(), controls: [], details: [{ label: 'Battery', value: '88%' }] }
  : { entity_id: d.entity_id, domain: 'light', name: d.name, state: d.state, display: d.state === 'on' ? `On · ${d.brightness}%` : 'Off', available: true, readonly: false, updated: now(),
      controls: [{ type: 'toggle', on: d.state === 'on' }, { type: 'slider', key: 'brightness', label: 'Brightness', min: 1, max: 100, step: 1, unit: '%', value: d.brightness, action: 'turn_on', field: 'brightness_pct' }], details: [] };
function devApi(req, res, u, body) {
  const j = (o, c = 200) => { res.writeHead(c, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(o)); };
  const parts = u.pathname.split('/').filter(Boolean); const id = parts[2]; const d = devices[id];
  if (!d) return j({ error: 'not_found', message: 'Not an allowed device' }, 404);
  if (d.down) return j({ error: 'ha_unavailable', message: 'The home system is not reachable' }, 502);
  if (req.method === 'POST' && parts[3] === 'action') {
    const b = JSON.parse(body || '{}'); log.push({ device: id, ...b });
    if (d.domain === 'lock') return j({ error: 'forbidden', message: 'Read only for safety' }, 403);
    if (b.action === 'turn_off') d.state = 'off'; else if (b.action === 'turn_on') { d.state = 'on'; if (b.data && b.data.brightness_pct) d.brightness = b.data.brightness_pct; }
    return j({ ok: true, state: view(d) });
  }
  return j(view(d));
}
// A 3 second 440 Hz tone, built once.
const wav = (() => { const sr = 8000, n = sr * 3, b = Buffer.alloc(44 + n * 2); b.write('RIFF', 0); b.writeUInt32LE(36 + n * 2, 4); b.write('WAVEfmt ', 8); b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22); b.writeUInt32LE(sr, 24); b.writeUInt32LE(sr * 2, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34); b.write('data', 36); b.writeUInt32LE(n * 2, 40); for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(8000 * Math.sin(2 * Math.PI * 440 * i / sr)), 44 + i * 2); return b; })();
function audioApi(req, res, name) {
  if (name === 'gone.mp3') { res.writeHead(410); return res.end('deleted'); }
  if (name !== 'briefing.wav') { res.writeHead(404); return res.end('file not found'); }
  const r = /bytes=(\d+)-(\d*)/.exec(req.headers.range || '');
  if (r) { const a = +r[1], z = r[2] ? +r[2] : wav.length - 1; res.writeHead(206, { 'Content-Type': 'audio/wav', 'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${a}-${z}/${wav.length}` }); return res.end(wav.subarray(a, z + 1)); }
  res.writeHead(200, { 'Content-Type': 'audio/wav', 'Accept-Ranges': 'bytes', 'Content-Length': wav.length }); res.end(wav);
}

async function reply(ws, sid, text) {
  frame(ws, { type: 'sessions.status', sessionId: sid, status: 'streaming', running: true });
  ev(ws, sid, { type: 'agent_start' });
  if (text.startsWith('WORKDEMO')) { text = text.slice(9); for (const [n, a] of [['web_search', { query: 'bin collection day' }], ['web_fetch', { url: 'https://example.com/bins' }], ['calendar_add', {}]]) { ev(ws, sid, { type: 'tool_execution_start', toolCallId: 't' + n, toolName: n, args: a }); await sleep(9000); ev(ws, sid, { type: 'tool_execution_end', toolCallId: 't' + n, toolName: n, result: {} }); } }
  ev(ws, sid, { type: 'message_update', assistantMessageEvent: { type: 'text_start', contentIndex: 0 } });
  const words = text.split(/(?<= )/);
  for (let i = 0; i < words.length; i += 3) { ev(ws, sid, { type: 'message_update', assistantMessageEvent: { type: 'text_delta', contentIndex: 0, delta: words.slice(i, i + 3).join('') } }); await sleep(120); }
  const id = 'r' + Date.now(); const list = (entries[sid] ||= []);
  const last = list.length ? list[list.length - 1].id : null;
  const entry = { type: 'message', id, parentId: last, timestamp: now(), message: { role: 'assistant', stopReason: 'stop', timestamp: Date.now(), content: [{ type: 'text', text }] } };
  list.push(entry); ev(ws, sid, { type: 'entry_appended', entry });
  ev(ws, sid, { type: 'agent_settled' });
  frame(ws, { type: 'sessions.status', sessionId: sid, status: 'idle', running: true });
  usage = { tokens: usage.tokens + 1500, maxTokens: usage.maxTokens, percent: Math.min(99, usage.percent + 0.8) };
}

async function onFrame(ws, m) {
  log.push({ type: m.type, sessionId: m.sessionId, cmd: m.command && m.command.type });
  const id = m.id, sid = m.sessionId;
  switch (m.type) {
    case 'hello': return frame(ws, { type: 'hello.ok', id, daemonVersion: '0.26.0', features: { durableSessions: true, images: true }, workspaces: ['/workspace'] });
    case 'sessions.list': return ok(ws, id, { sessions: sessions.filter(s => !hidden.has(s.id)) });
    case 'sessions.create': { const s = `sess-new-${sessions.length + 1}`; addSession(s, null, '', 0); sessions.unshift(sessions.pop()); return ok(ws, id, { session: sessions[0] }); }
    case 'sessions.attach': {
      if (!sessions.some(s => s.id === sid)) return fail(ws, id, 'not_found', 'no such session');
      ws.attached.add(sid); const all = entries[sid] || [];
      return ok(ws, id, { sessionId: sid, entries: all, leafId: all.length ? all[all.length - 1].id : null, status: 'idle', replacedHistory: false, pendingUi: [], queue: { steering: [], followUp: [] } });
    }
    case 'sessions.detach': ws.attached.delete(sid); return ok(ws, id, { sessionId: sid });
    case 'pi.command': {
      if (!ws.attached.has(sid)) return fail(ws, id, 'bad_request', 'sessions.attach first');
      const c = m.command || {};
      if (c.type === 'prompt') {
        const list = (entries[sid] ||= []); const user = { type: 'message', id: 'u' + Date.now(), parentId: list.length ? list[list.length - 1].id : null, timestamp: now(), message: { role: 'user', content: [{ type: 'text', text: c.message }], timestamp: Date.now() } };
        list.push(user); const s = sessions.find(x => x.id === sid); if (s && !s.firstMessage) s.firstMessage = c.message; onUserMessage(sid, c.message);
        ok(ws, id, { response: { id: c.id, type: 'response', command: 'prompt', success: true } });
        ev(ws, sid, { type: 'entry_appended', entry: user });
        reply(ws, sid, textFor(c.message)).then(() => onReplyDone(sid)); return;
      }
      if (c.type === 'get_session_stats') { const cc = curModel.provider === 'claude-code'; return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { contextUsage: usage, model: { provider: curModel.provider, modelId: curModel.id, name: curModel.name, ...(cc ? { resolvedModel: curModel.resolvedModel } : {}) }, ...(cc ? { rateLimit: { ...RATE(), at: rateSeenAt }, thinkingLevel: thinking, cost: 0.42 } : {}) } } }); }
      if (c.type === 'set_thinking_level') { thinking = c.level; return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true } }); }
      if (c.type === 'compact') {
        ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { summary: 'Earlier turns summarized.' + (c.customInstructions ? ' Kept: ' + c.customInstructions : '') } } }); return;
      }
      return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true } });
    }
    default: return fail(ws, id, 'unsupported', 'unknown type');
  }
}


// ---- 1.9 profiles (shaped like the live server's REST routes) ----
const mkEntries = (t, a) => [{ type: 'message', id: 'u' + t, timestamp: '2026-12-1' + (t % 9) + 'T10:00:00.000Z', message: { role: 'user', timestamp: 1000 + t, content: t % 2 ? 'Plan the trip' : 'Taxes' } }, { type: 'message', id: 'a' + t, timestamp: '2026-12-1' + (t % 9) + 'T10:00:05.000Z', message: { role: 'assistant', timestamp: 2000 + t, content: [{ type: 'text', text: a }] } }];
entries['sess-old1'] = mkEntries(1, 'Here is a trip outline.'); entries['sess-old2'] = mkEntries(2, 'Your taxes are due in April.'); entries['sess-work1'] = mkEntries(3, 'Work notes.');
for (const [sid, t] of [['sess-old1', 'Trip planning'], ['sess-old2', 'Taxes 2026'], ['sess-work1', 'Quarterly plan']]) { addSession(sid, t, 'x', 2); hidden.add(sid); }
const prof = (id, name, icon, template, extra = {}) => ({ id, name, icon, template, archived: false, active: false, engine: 'durable', model: null, thinking: null, autocompactPercent: null, permissions: { shell: 'full', files: true, devices: true, weather: true, web: true }, knowledgeDirs: [], notifications: { enabled: true }, customInstructions: false, topicCount: 0, createdAt: now(), ...extra });
const profiles = [prof('personal', 'Personal', 'home', 'personal'), prof('homelab', 'Homelab', 'server', 'homelab'), prof('work', 'Work', 'briefcase', 'work', { engine: 'claude-code', model: { provider: 'claude-code', modelId: 'opus' }, autocompactPercent: 75, permissions: { shell: 'workspace', files: true, devices: false, weather: false, web: true } })];
const topicsOf = { personal: [['sess-old1', 'Trip planning', '2026-12-10T10:00:00.000Z'], ['sess-old2', 'Taxes 2026', '2026-12-12T10:00:00.000Z'], ['sess-current', null, '2026-12-18T10:00:00.000Z']], homelab: [], work: [['sess-work1', 'Quarterly plan', '2026-12-15T10:00:00.000Z']] };
let activeProfile = 'personal';
const levelsOf = p => { const o = {}; for (const cap of ['shell', 'files', 'devices', 'weather', 'web']) { const v = (p.permissions || {})[cap]; o[cap] = (cap === 'shell' ? v === 'off' : v === false) ? 'off' : ((p.permissionLevels || {})[cap] === 'ask' ? 'ask' : 'allow'); } return o; };
const profView = p => ({ ...p, permissionLevels: levelsOf(p), ask: Object.entries(levelsOf(p)).filter(([, v]) => v === 'ask').map(([k]) => k), active: p.id === activeProfile, topicCount: topicsOf[p.id].length, activeTopic: (topicsOf[p.id].slice(-1)[0] || [])[0] || null });
const topicObj = ([sessionId, title, startedAt]) => ({ sessionId, startedAt, title, gone: false });
function profilesApi(req, res, u, body, json) {
  const parts = u.pathname.split('/').filter(Boolean);                                  // api profiles ...
  const b = (() => { try { return JSON.parse(body || '{}'); } catch { return {}; } })();
  const act = () => { const t = topicsOf[activeProfile].slice(-1)[0]; return t ? t[0] : null; };
  if (u.pathname === '/api/profiles' && req.method === 'GET') return json({ profiles: profiles.map(profView), active: activeProfile, activeTopic: act() });
  if (u.pathname === '/api/profiles/active' && req.method === 'PUT') { if (!profiles.some(p => p.id === b.id)) return json({ error: 'not_found', message: 'no such profile' }, 404); activeProfile = b.id; return json({ profile: profView(profiles.find(p => p.id === b.id)), activeTopic: act() }); }
  if (u.pathname === '/api/profiles/engines') return json({ engines: [{ id: 'durable', name: 'Hearth', available: true }, { id: 'claude-code', name: 'Claude Code', available: true, installed: true, loggedIn: true }] });
  const p = profiles.find(x => x.id === parts[2]); if (!p) return json({ error: 'not_found', message: 'no such profile' }, 404);
  if (parts.length === 3 && req.method === 'GET') return json(profView(p));
  if (parts.length === 3 && req.method === 'PATCH') {
    if (b.engine === 'claude-code') return json({ error: 'engine_unavailable', message: 'Claude Code is not set up on the server' }, 409);
    for (const [k, v] of Object.entries(b)) {
      if (k === 'permissionLevels') { p.permissionLevels = { ...levelsOf(p), ...v }; for (const [cap, lv] of Object.entries(v)) { if (lv === 'off') (p.permissions ||= {})[cap] = cap === 'shell' ? 'off' : false; else if (cap === 'shell') p.permissions.shell = p.permissions.shell === 'off' ? 'full' : p.permissions.shell; else (p.permissions ||= {})[cap] = true; } }
      else if (k === 'permissions' || k === 'notifications') Object.assign(p[k] ||= {}, v); else p[k] = v;
    }
    return json(profView(p));
  }
  if (parts.length === 3 && req.method === 'DELETE') { if (p.id === 'personal') return json({ error: 'conflict', message: 'Personal cannot be archived' }, 409); p.archived = true; return json({ ok: true }); }
  if (parts[3] === 'topics' && req.method === 'GET') return json({ topics: topicsOf[p.id].map(topicObj) });
  if (parts[3] === 'topics' && req.method === 'POST') {
    const sid = `sess-new-${sessions.length + 1}`; addSession(sid, null, '', 0); sessions.unshift(sessions.pop());
    topicsOf[p.id].push([sid, b.title || null, now()]); activeProfile = p.id;
    return json({ profile: profView(p), topic: topicObj(topicsOf[p.id].slice(-1)[0]), session: sessions[0] });
  }
  if (parts[3] === 'timeline') {
    const all = topicsOf[p.id], before = u.searchParams.get('before'), limit = +(u.searchParams.get('limit') || 3);
    const end = before ? all.findIndex(t => t[0] === before) : all.length; const older = (end < 0 ? all : all.slice(0, end));
    const page = older.slice(-limit); const rest = older.length - page.length;
    return json({ profile: profView(p), topics: page.reverse().map(t => ({ ...topicObj(t), entries: entries[t[0]] || [] })), nextBefore: rest > 0 ? page[page.length - 1][0] : null });
  }
  return json({ error: 'not_found', message: 'no such route' }, 404);
}


// ---- 1.13 chats (hearth-113-contract.md) ----
const chatsById = new Map();
const DAY = 86400000;
function chatOf(id) { return chatsById.get(id); }
function chatView(c) {
  const list = entries[c.id] || [];
  const texts = list.filter(e => e.type === 'message').map(e => ({ role: e.message.role, text: (Array.isArray(e.message.content) ? e.message.content.map(x => x.text || '').join('') : String(e.message.content || '')), ts: e.message.timestamp || 0 }));
  const last = texts[texts.length - 1];
  return { id: c.id, title: c.title, titleSource: c.titleSource, profile: c.profile, kind: c.kind, pinned: c.pinned, unread: c.unread, lastReadAt: c.lastReadAt || null,
    createdAt: c.createdAt, updatedAt: c.updatedAt, preview: last ? last.text.replace(/\s+/g, ' ').slice(0, 140) : '', previewRole: last ? last.role : null, model: { provider: 'llm-collective', modelId: 'qwen4-35b-a3b' },
    automationId: c.automationId || null, messageCount: texts.length || c.messageCount || 0, deletedAt: c.deletedAt || null };
}
function seedChat(id, title, profile, ageMin, extra = {}) {
  const t = Date.now() - ageMin * 60000;
  chatsById.set(id, { id, title, titleSource: 'user', profile, kind: 'chat', pinned: false, unread: false, createdAt: t - 60000, updatedAt: t, deletedAt: null, messageCount: 2, ...extra });
  if (!entries[id]) entries[id] = [
    { type: 'message', id: id + '-u', parentId: null, timestamp: new Date(t - 60000).toISOString(), message: { role: 'user', timestamp: t - 60000, content: [{ type: 'text', text: title }] } },
    { type: 'message', id: id + '-a', parentId: id + '-u', timestamp: new Date(t).toISOString(), message: { role: 'assistant', stopReason: 'stop', timestamp: t, content: [{ type: 'text', text: 'Here is a short answer about ' + title.toLowerCase() + '.' }] } }];
  if (!sessions.some(x => x.id === id)) { addSession(id, title, title, ageMin, 2); }
}
seedChat('sess-current', 'Dinner plans', 'personal', 5, { unread: false });
seedChat('sess-old-1', 'Compare electricity plans', 'personal', 90, { titleSource: 'model' });
seedChat('sess-old-2', 'Trip to the coast', 'personal', 600, { pinned: true });
seedChat('sess-w1', 'Quarterly plan', 'work', 60 * 26, { unread: true });
seedChat('sess-w2', 'Weekly review notes', 'work', 60 * 24 * 3);
seedChat('sess-a1', 'Morning briefing', 'personal', 60 * 7, { kind: 'auto', automationId: 'auto-1', unread: true, titleSource: 'automation' });
seedChat('sess-h1', 'Fix the garden gate', 'personal', 60 * 24 * 12);
seedChat('sess-h2', 'Taxes 2026', 'personal', 60 * 24 * 40);
seedChat('sess-h3', 'Recipe ideas', 'personal', 60 * 24 * 400);
const approvalsLog = [
  { id: 'ap1', chatId: 'sess-w1', chatTitle: 'Quarterly plan', messageId: null, tool: 'bash', what: 'Hearth wants to run a command', where: 'ls /workspace/reports', risk: 'shell', result: 'allow', by: 'app', askedAt: Date.now() - 3600000, decidedAt: Date.now() - 3590000 },
  { id: 'ap2', chatId: 'sess-current', chatTitle: 'Dinner plans', messageId: null, tool: 'web_search', what: 'Hearth wants to use web_search (Personal profile): recipes', where: 'web_search', risk: 'ask', result: 'deny', by: 'app', askedAt: Date.now() - 7200000, decidedAt: Date.now() - 7190000 },
];
function pushChat(change, c) { const m = JSON.stringify({ type: 'chats.changed', change, chatId: c.id, ...(change === 'purged' ? {} : { chat: chatView(c) }) }); for (const w of conns) frame(w, JSON.parse(m)); }
// First user message promotes a draft; the provisional title is the first words, a model title follows the first reply.
function onUserMessage(sid, text) {
  let c = chatOf(sid);
  if (!c) { c = { id: sid, title: '', titleSource: 'first-words', profile: 'personal', kind: 'chat', pinned: false, unread: false, createdAt: Date.now(), updatedAt: Date.now(), deletedAt: null, messageCount: 0, draft: true }; chatsById.set(sid, c); }
  c.updatedAt = Date.now();
  if (c.draft) { c.draft = false; c.title = (text || 'New chat').split(/\s+/).slice(0, 8).join(' ').slice(0, 48); c.titleSource = 'first-words'; pushChat('created', c); } else pushChat('updated', c);
}
function onReplyDone(sid) {
  const c = chatOf(sid); if (!c) return; c.updatedAt = Date.now();
  if (c.titleSource === 'first-words') { c.title = c.title.split(' ').slice(0, 3).join(' '); c.titleSource = 'model'; pushChat('title', c); } else pushChat('updated', c);
}
const searchable = c => (entries[c.id] || []).filter(e => e.type === 'message').map(e => ({ id: e.id, role: e.message.role, ts: e.message.timestamp || 0, text: Array.isArray(e.message.content) ? e.message.content.map(x => x.text || '').join('') : String(e.message.content || '') }));
// 1.29 projects: a few invented projects to look at (list, page, AGENTS.md, changes, checks, rename, archive, a new empty one).
// Not here: adding a repo, shipping, per-chat models, profile access. Those answer 404, which the app shows as "not on this server".
const T0 = Date.now();
function fakeProject(id, name, over = {}) {
  const slug = name.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');
  return { id, profile: 'personal', name, slug, folder: '/workspace/projects/' + slug, folderLabel: 'Personal / ' + slug, archived: false, createdAt: T0 - 9 * 864e5, updatedAt: T0 - 36e5,
    state: 'idle', stateSince: T0 - 36e5, stateDetail: null, lastWorkedAt: T0 - 36e5, chatCount: 0, model: null, repo: null, clone: null,
    changes: { files: 0, additions: 0, deletions: 0, untracked: 0, at: T0 - 36e5 }, checks: { status: 'unknown', source: 'none', summary: null, at: T0 - 36e5 },
    lastShipped: null, ship: null, agents: { exists: true, version: 'v1', lines: 3 }, ...over };
}
const projectsById = new Map([
  fakeProject('proj-soda', 'Soda tracker', { state: 'ready_to_ship', changes: { files: 2, additions: 14, deletions: 3, untracked: 0, at: T0 - 6e5 }, checks: { status: 'passed', source: 'command', summary: '12 tests · 20 s', at: T0 - 6e5 }, lastShipped: { version: '1.3.2', at: T0 - 5 * 864e5 }, repo: { source: 'github', fullName: 'sam/soda-tracker', private: true, url: 'https://example.com/sam/soda-tracker', defaultBranch: 'main' } }),
  fakeProject('proj-tide', 'Tide clock'),
  fakeProject('proj-old', 'Week planner (old)', { archived: true }),
].map(p => [p.id, p]));
const agentsById = new Map([...projectsById.keys()].map(id => [id, { text: '# ' + projectsById.get(id).name + '\n\n## Checks\n', version: 'v1' }]));
const FAKE_FILES = [{ path: 'index.html', status: 'modified', additions: 9, deletions: 3, binary: false, oldPath: null }, { path: 'notes.md', status: 'added', additions: 5, deletions: 0, binary: false, oldPath: null }];
function projectsApi(req, res, u, body, json) {
  const parts = u.pathname.split('/').filter(Boolean);   // api projects [id [what …]]
  const b = (() => { try { return JSON.parse(body || '{}'); } catch { return {}; } })();
  const none = () => json({ error: 'not_found', message: 'That project is no longer on the server.' }, 404);
  if (parts.length === 2 && req.method === 'GET') { const arch = u.searchParams.get('archived') === '1'; return json({ projects: [...projectsById.values()].filter(p => arch || !p.archived) }); }
  if (parts.length === 2 && req.method === 'POST') {
    if (b.repo || b.fromChatId) return json({ error: 'not_found', message: 'The fake server only makes empty projects.' }, 404);
    const name = String(b.name || '').trim(); if (!name) return json({ error: 'bad_request', message: 'A project needs a name.' }, 400);
    if ([...projectsById.values()].some(p => p.name.toLowerCase() === name.toLowerCase())) return json({ error: 'conflict', message: 'There is already a project called ' + name + '.' }, 409);
    const p = fakeProject('proj-' + crypto.randomBytes(3).toString('hex'), name, { agents: { exists: !!b.agentsMd, version: b.agentsMd ? 'v1' : 'none', lines: b.agentsMd ? String(b.agentsMd).split('\n').length : 0 } });
    projectsById.set(p.id, p); agentsById.set(p.id, { text: b.agentsMd || '', version: b.agentsMd ? 'v1' : 'none' });
    return json({ project: p }, 201);
  }
  const p = projectsById.get(parts[2]); if (!p) return none();
  const what = parts.slice(3).join('/');
  if (what === '' && req.method === 'GET') return json({ project: p, chats: [], git: { isRepo: true, branch: 'main', detached: false, head: '1a2b3c4', worktrees: [] } });
  if (what === '' && req.method === 'PATCH') {
    if (typeof b.name === 'string' && b.name.trim()) p.name = b.name.trim();
    if (typeof b.archived === 'boolean') p.archived = b.archived;
    p.updatedAt = Date.now(); return json({ project: p });
  }
  if (what === 'agents' && req.method === 'GET') { const a = agentsById.get(p.id); return json({ text: a.text, version: a.version, exists: a.version !== 'none' }); }
  if (what === 'agents' && req.method === 'PUT') {
    const a = agentsById.get(p.id);
    if (b.baseVersion !== a.version) return json({ error: 'conflict', message: 'AGENTS.md was changed somewhere else.', details: { text: a.text, version: a.version } }, 409);
    a.text = String(b.text || ''); a.version = 'v' + (parseInt(a.version.slice(1) || '0', 10) + 1);
    p.agents = { exists: true, version: a.version, lines: a.text.split('\n').length };
    return json({ text: a.text, version: a.version, exists: true });
  }
  const files = p.changes.files ? FAKE_FILES : [];
  if (what === 'changes') return json({ isRepo: true, branch: 'main', detached: false, head: '1a2b3c4', base: { kind: 'default-branch', ref: 'main', commit: '1a2b3c4' }, files, totals: { files: files.length, additions: p.changes.additions, deletions: p.changes.deletions, untracked: 0 }, truncated: false, worktrees: [], fingerprint: 'fp1', at: p.changes.at });
  if (what === 'diff') { const f = files.find(x => x.path === u.searchParams.get('path')); if (!f) return none(); return json({ path: f.path, status: f.status, binary: false, truncated: false, additions: f.additions, deletions: f.deletions, diff: '@@ -1,2 +1,3 @@\n one line\n-an old line\n+a new line\n+another new line\n' }); }
  if (what === 'checks' && req.method === 'GET') return json({ status: p.checks.status, source: p.checks.source, stale: false, summary: p.checks.summary, command: p.checks.source === 'command' ? 'npm test' : null, failures: [], output: '', startedAt: p.checks.at - 2e4, finishedAt: p.checks.at, fingerprint: 'fp1', url: null, reason: null, accepted: p.checks.source === 'command' ? true : null, testBuild: { status: 'unknown', source: 'none' } });
  return json({ error: 'not_found', message: 'The fake server does not do that.' }, 404);
}

function chatsApi(req, res, u, body, json) {
  const parts = u.pathname.split('/').filter(Boolean);   // api chats ...
  const b = (() => { try { return JSON.parse(body || '{}'); } catch { return {}; } })();
  const q = k => u.searchParams.get(k);
  if (parts.length === 2 && req.method === 'GET') {
    const dels = q('deleted') === '1';
    let l = [...chatsById.values()].filter(c => !c.draft && (dels ? c.deletedAt : !c.deletedAt) && !/^e2e-|^test-/.test(c.title));
    l.sort((a, c) => c.updatedAt - a.updatedAt || (a.id < c.id ? -1 : 1));
    if (q('profile')) l = l.filter(c => c.profile === q('profile')); if (q('kind')) l = l.filter(c => c.kind === q('kind')); if (q('pinned') === '1') l = l.filter(c => c.pinned);
    const lim = Math.min(+(q('limit') || 50), 200); const start = q('before') ? +q('before') : 0;
    return json({ chats: l.slice(start, start + lim).map(chatView), nextBefore: start + lim < l.length ? String(start + lim) : null, unreadCount: [...chatsById.values()].filter(c => !c.draft && !c.deletedAt && c.unread).length });
  }
  if (parts[2] === 'search' && req.method === 'GET') {
    const words = (q('q') || '').trim().toLowerCase().split(/\s+/).filter(Boolean);
    if ((q('q') || '').trim().length < 2) return json({ error: 'bad_request', message: 'q is too short' }, 400);
    const out = [];
    for (const c of chatsById.values()) {
      if (c.draft || c.deletedAt || /^e2e-|^test-/.test(c.title)) continue;
      if (words.every(w => c.title.toLowerCase().includes(w))) out.push({ chatId: c.id, chatTitle: c.title, profile: c.profile, kind: c.kind, messageId: null, role: null, ts: c.updatedAt, snippet: c.title, ranges: [[Math.max(0, c.title.toLowerCase().indexOf(words[0])), Math.max(0, c.title.toLowerCase().indexOf(words[0])) + words[0].length]], match: 'title' });
      for (const m of searchable(c)) { const low = m.text.toLowerCase(); if (words.every(w => low.includes(w))) { const i = low.indexOf(words[0]); const a = Math.max(0, i - 40); out.push({ chatId: c.id, chatTitle: c.title, profile: c.profile, kind: c.kind, messageId: m.id, role: m.role, ts: m.ts, snippet: (a > 0 ? '…' : '') + m.text.slice(a, a + 160), ranges: [[i - a + (a > 0 ? 1 : 0), i - a + (a > 0 ? 1 : 0) + words[0].length]], match: 'message' }); } }
    }
    out.sort((a, c) => c.ts - a.ts);
    return json({ results: out.slice(0, +(q('limit') || 30)), nextBefore: null });
  }
  if (parts.length === 2 && req.method === 'POST') {
    const id = 'sess-new-' + (sessions.length + 1); addSession(id, null, '', 0); sessions.unshift(sessions.pop());
    const c = { id, title: '', titleSource: 'first-words', profile: b.profile || 'personal', kind: b.kind || 'chat', pinned: false, unread: false, createdAt: Date.now(), updatedAt: Date.now(), deletedAt: null, messageCount: 0, draft: true };
    chatsById.set(id, c); entries[id] = [];
    if (b.text) {
      const user = { type: 'message', id: 'u' + Date.now(), parentId: null, timestamp: now(), message: { role: 'user', content: [{ type: 'text', text: b.text }], timestamp: Date.now() } }; entries[id].push(user);
      onUserMessage(id, b.text);
      // The reply runs once a socket attaches; the fake simply answers into whoever is attached.
      setTimeout(() => { const w = [...conns].find(x => x.attached.has(id)); if (w) reply(w, id, textFor(b.text)).then(() => onReplyDone(id)); }, 400);
      return json({ chat: chatView(c), session: sessions[0] }, 201);
    }
    return json({ chat: chatView(c), session: sessions[0], draft: true }, 201);
  }
  const id = parts[2]; const c = chatOf(id);
  if (!c) return json({ error: 'not_found', message: 'no such chat' }, 404);
  if (parts.length === 3 && req.method === 'GET') return json({ chat: chatView(c), draft: !!c.draft });
  if (parts.length === 3 && req.method === 'PATCH') {
    if (c.deletedAt) return json({ error: 'conflict', message: 'restore it first' }, 409);
    for (const k of Object.keys(b)) if (!['title', 'pinned', 'lastRead'].includes(k)) return json({ error: 'bad_request', message: 'unknown field ' + k }, 400);
    if (typeof b.title === 'string') { const t = b.title.trim().slice(0, 80); if (t) { c.title = t; c.titleSource = 'user'; } }
    if (b.title === null) { c.title = (entries[id] && entries[id][0] ? 'New chat' : 'New chat'); c.titleSource = 'first-words'; }
    if (typeof b.pinned === 'boolean') c.pinned = b.pinned;
    if (b.lastRead) { c.unread = false; c.lastReadAt = Date.now(); }
    pushChat(b.lastRead ? 'read' : (b.title !== undefined ? 'title' : 'updated'), c);
    return json({ chat: chatView(c) });
  }
  if (parts.length === 3 && req.method === 'DELETE') {
    if (u.searchParams.get('purge') === '1') { chatsById.delete(id); pushChat('purged', c); return json({ ok: true }); }
    c.deletedAt = Date.now(); pushChat('deleted', c); return json({ chat: chatView(c) });
  }
  if (parts[3] === 'restore' && req.method === 'POST') { c.deletedAt = null; pushChat('restored', c); return json({ chat: chatView(c) }); }
  return json({ error: 'not_found', message: 'no such route' }, 404);
}

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'); const json = (o, c = 200) => { res.writeHead(c, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(o)); };
  if (u.pathname === '/_log') return json(log);
  if (u.pathname === '/_hide') { hidden.add(u.searchParams.get('id')); return json({ hidden: [...hidden] }); }
  if (u.pathname === '/_unhide') { hidden.clear(); return json({}); }
  // ?profile wins when it is the only one; with ?chat the chat's own profile wins (the server resolves it); neither: the active one.
  const profileOf = () => {
    const chat = u.searchParams.get('chat'); const c = chat ? chatsById.get(chat) : undefined;
    if (chat && !c) return undefined;
    const id = (c && c.profile) || u.searchParams.get('profile') || activeProfile; return profiles.find(p => p.id === id);
  };
  const scoped = u.searchParams.get('profile') || u.searchParams.get('chat');
  if (u.pathname === '/api/models' && scoped) { const p = profileOf(); if (!p) return json({ error: 'not_found', message: 'no such profile' }, 404); return json({ models: p.engine === 'claude-code' ? CLAUDE : MODELS.filter(m => PROVIDERS.find(q => q.id === m.provider && q.enabled && (q.key || !q.builtin))), cachedAt: now() }); }
  if (u.pathname === '/api/models') return json({ models: MODELS.filter(m => PROVIDERS.find(p => p.id === m.provider && p.enabled && (p.key || !p.builtin))), cachedAt: now() });
  if (u.pathname === '/api/commands') { const p = profileOf(); if (!p) return json({ error: 'not_found', message: 'no such profile' }, 404); return json({ engine: p.engine, commands: p.engine === 'claude-code' ? CLAUDE_CMDS : HEARTH_CMDS }); }
  { const m = /^\/api\/panels\/([\w-]+)$/.exec(u.pathname); if (m) {
    if (m[1] !== 'usage') return json({ error: 'not_found', message: 'unknown panel (use usage)' }, 404);
    const p = profileOf(); if (!p) return json({ error: 'not_found', message: 'unknown chat' }, 404);
    return json(panelFor(m[1], p.engine === 'claude-code', u.searchParams.get('tz')));
  } }
  if (u.pathname === '/api/models/refresh') { PROVIDERS.forEach(p => { if (p.key || !p.builtin) p.fetchedAt = new Date().toISOString(); }); return json({ models: MODELS.filter(m => PROVIDERS.find(p => p.id === m.provider && p.enabled && (p.key || !p.builtin))), cachedAt: now() }); }
  if (u.pathname === '/api/providers' && req.method === 'POST') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const o = JSON.parse(b || '{}'); if (!o.name || !/^https?:\/\//.test(o.baseUrl || '')) return json({ error: 'bad_request', message: 'name and an http(s) baseUrl are required' }, 400); let id = String(o.name).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, ''); const base = id; let n = 2; while (PROVIDERS.some(p => p.id === id)) id = base + '-' + n++; const p = { id, name: o.name, enabled: o.enabled !== false, key: o.apiKey || '', builtin: false, baseUrl: o.baseUrl, fetchedAt: new Date().toISOString() }; PROVIDERS.push(p); res.writeHead(201, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(pv(p))); }); return; }
  { const m = /^\/api\/providers\/([\w-]+)$/.exec(u.pathname); if (m && req.method === 'DELETE') { const p = PROVIDERS.find(x => x.id === m[1]); if (!p) return json({ error: 'not_found', message: 'no such provider' }, 404); if (p.builtin) return json({ error: 'builtin', message: 'built-in providers cannot be deleted' }, 409); PROVIDERS.splice(PROVIDERS.indexOf(p), 1); res.writeHead(204); return res.end(); } if (m && req.method === 'PUT') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const p = PROVIDERS.find(x => x.id === m[1]); if (!p) return json({ error: 'not_found', message: 'no such provider' }, 404); const o = JSON.parse(b || '{}'); if (o.apiKey !== undefined) p.key = o.apiKey; if (!p.builtin) { if (o.name) p.name = o.name; if (o.baseUrl) p.baseUrl = o.baseUrl; } if (o.enabled !== undefined) p.enabled = o.enabled; json(pv(p)); }); return; } }
  { const m = /^\/api\/sessions\/([\w-]+)\/model$/.exec(u.pathname); if (m && req.method === 'POST') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const o = JSON.parse(b || '{}'); const mm = [...MODELS, ...CLAUDE].find(x => x.provider === o.provider && x.id === o.modelId); if (!mm) return json({ error: 'not_found', message: 'no such model' }, 404); curModel = mm; usage.maxTokens = mm.contextWindow; json({ provider: mm.provider, modelId: mm.id }); }); return; } }
  if (u.pathname === '/api/server-info') return json({ version: '0.26.0', piVersion: '1.5.0', profiles: { count: profiles.length, active: activeProfile }, engines: [{ id: 'durable', name: 'Hearth', available: true }], features: { projects: 1, projectsReady: true }, uptimeSeconds: 7260, errors: ['12:01 provider timeout (retrying)', '12:03 tool web_fetch failed: 502'] });
  if (u.pathname.startsWith('/api/projects')) { let b = ''; req.on('data', d => b += d); req.on('end', () => projectsApi(req, res, u, b, json)); return; }
  if (u.pathname.startsWith('/api/profiles')) { let b = ''; req.on('data', d => b += d); req.on('end', () => profilesApi(req, res, u, b, json)); return; }
  if (u.pathname.startsWith('/api/chats')) { let b = ''; req.on('data', d => b += d); req.on('end', () => chatsApi(req, res, u, b, json)); return; }
  if (u.pathname === '/api/approvals/log') return json({ entries: approvalsLog, nextBefore: null });
  if (u.pathname === '/api/sessions') return json({ sessions });
  if (u.pathname === '/api/artifacts') return json({ items: artifacts, next: null });
  if (u.pathname === '/api/files') return json({ items: files, next: null });
  if (u.pathname.startsWith('/api/artifacts/')) { res.writeHead(200, { 'Content-Type': 'text/html' }); return res.end('<!doctype html><html><head><title>Meal plan</title></head><body><h1>Weekly meal plan</h1><p>Mon lentil stew</p><input type=range style="width:600px"></body></html>'); }
  if (u.pathname.startsWith('/api/devices/')) { let b = ''; req.on('data', d => b += d); req.on('end', () => devApi(req, res, u, b)); return; }
  if (u.pathname.startsWith('/api/files/') && /^\/api\/files\/(briefing\.wav|gone\.mp3|missing\.mp3)$/.test(u.pathname)) return audioApi(req, res, u.pathname.split('/').pop());
  if (u.pathname.startsWith('/api/files/')) { res.writeHead(200, { 'Content-Type': 'text/plain' }); return res.end('buy lentils\n'); }
  json({ error: 'not_found' }, 404);
});
server.on('upgrade', (req, socket) => {
  const key = req.headers['sec-websocket-key'];
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ' + crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64') + '\r\n\r\n');
  const ws = { socket, attached: new Set(), seq: 0 }; conns.add(ws); let buf = Buffer.alloc(0);
  socket.on('data', d => {
    buf = Buffer.concat([buf, d]);
    for (;;) {
      if (buf.length < 2) return; let len = buf[1] & 127, off = 2;
      if (len === 126) { if (buf.length < 4) return; len = buf.readUInt16BE(2); off = 4; } else if (len === 127) { if (buf.length < 10) return; len = Number(buf.readBigUInt64BE(2)); off = 10; }
      const masked = buf[1] & 128; if (buf.length < off + (masked ? 4 : 0) + len) return;
      const mask = masked ? buf.subarray(off, off + 4) : null; off += masked ? 4 : 0;
      const p = Buffer.from(buf.subarray(off, off + len)); if (mask) for (let i = 0; i < p.length; i++) p[i] ^= mask[i % 4];
      const op = buf[0] & 15; buf = buf.subarray(off + len);
      if (op === 8) { socket.end(); return; } if (op === 9) { socket.write(Buffer.from([0x8a, 0])); continue; } if (op !== 1) continue;
      try { onFrame(ws, JSON.parse(p.toString())); } catch (e) { console.error(e); }
    }
  });
  socket.on('close', () => conns.delete(ws)); socket.on('error', () => conns.delete(ws));
});
server.listen(PORT, '0.0.0.0', () => console.log('fake host on ' + PORT));
