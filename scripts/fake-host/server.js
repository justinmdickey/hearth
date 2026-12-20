#!/usr/bin/env node
// A small fake pi-host for emulator checks: speaks the Hearth protocol over /ws plus a few REST routes, with fake data only.
// Usage: node scripts/fake-host/server.js [port]    (the app connects to http://10.0.2.2:<port>, any token)
// Test hooks (GET): /_log (what the app sent), /_reset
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
const MODELS = [
  { id: 'qwen4-35b-a3b', name: 'Qwen4-35B-A3B', provider: 'llm-collective', input: ['text', 'image'], contextWindow: 262144, cost: { input: 0, output: 0 } },
  { id: 'small-8b', name: 'Small 8B', provider: 'llm-collective', input: ['text'], contextWindow: 32768, cost: { input: 0, output: 0 } },
  { id: 'anthropic/claude-sonnet-5-5', name: 'Anthropic: Claude Sonnet 5.5', provider: 'openrouter', input: ['text', 'image'], contextWindow: 1000000, cost: { input: 3, output: 15 } },
  { id: 'my-local-7b', name: 'my-local-7b', provider: 'my-box', input: ['text'], contextWindow: null, cost: { input: 0, output: 0 } },
  { id: 'meta/llama-4-70b', name: 'Llama 4 70B', provider: 'openrouter', input: ['text'], contextWindow: 131072, cost: { input: 0.35, output: 0.4 } },
  { id: 'google/gemini-3-flash', name: 'Gemini 3 Flash', provider: 'openrouter', input: ['text', 'image'], contextWindow: 1048576, cost: { input: 0.1, output: 0.4 } },
];
let curModel = MODELS[0];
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
        list.push(user); const s = sessions.find(x => x.id === sid); if (s && !s.firstMessage) s.firstMessage = c.message;
        ok(ws, id, { response: { id: c.id, type: 'response', command: 'prompt', success: true } });
        ev(ws, sid, { type: 'entry_appended', entry: user });
        reply(ws, sid, textFor(c.message)); return;
      }
      if (c.type === 'get_session_stats') return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { contextUsage: usage, model: { provider: curModel.provider, modelId: curModel.id, name: curModel.name } } } });
      if (c.type === 'compact') {
        ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { summary: 'Earlier turns summarized.' } } }); return;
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
const profiles = [prof('personal', 'Personal', 'home', 'personal'), prof('homelab', 'Homelab', 'server', 'homelab'), prof('work', 'Work', 'briefcase', 'work', { autocompactPercent: 75, permissions: { shell: 'workspace', files: true, devices: false, weather: false, web: true } })];
const topicsOf = { personal: [['sess-old1', 'Trip planning', '2026-12-10T10:00:00.000Z'], ['sess-old2', 'Taxes 2026', '2026-12-12T10:00:00.000Z'], ['sess-current', null, '2026-12-18T10:00:00.000Z']], homelab: [], work: [['sess-work1', 'Quarterly plan', '2026-12-15T10:00:00.000Z']] };
let activeProfile = 'personal';
const profView = p => ({ ...p, active: p.id === activeProfile, topicCount: topicsOf[p.id].length, activeTopic: (topicsOf[p.id].slice(-1)[0] || [])[0] || null });
const topicObj = ([sessionId, title, startedAt]) => ({ sessionId, startedAt, title, gone: false });
function profilesApi(req, res, u, body, json) {
  const parts = u.pathname.split('/').filter(Boolean);                                  // api profiles ...
  const b = (() => { try { return JSON.parse(body || '{}'); } catch { return {}; } })();
  const act = () => { const t = topicsOf[activeProfile].slice(-1)[0]; return t ? t[0] : null; };
  if (u.pathname === '/api/profiles' && req.method === 'GET') return json({ profiles: profiles.map(profView), active: activeProfile, activeTopic: act() });
  if (u.pathname === '/api/profiles/active' && req.method === 'PUT') { if (!profiles.some(p => p.id === b.id)) return json({ error: 'not_found', message: 'no such profile' }, 404); activeProfile = b.id; return json({ profile: profView(profiles.find(p => p.id === b.id)), activeTopic: act() }); }
  if (u.pathname === '/api/profiles/engines') return json({ engines: [{ id: 'durable', name: 'Hearth', available: true }, { id: 'claude-code', name: 'Claude Code', available: false, installed: false, loggedIn: false, reason: 'the Claude Code engine is disabled in the server config' }] });
  const p = profiles.find(x => x.id === parts[2]); if (!p) return json({ error: 'not_found', message: 'no such profile' }, 404);
  if (parts.length === 3 && req.method === 'GET') return json(profView(p));
  if (parts.length === 3 && req.method === 'PATCH') {
    if (b.engine === 'claude-code') return json({ error: 'engine_unavailable', message: 'Claude Code is not set up on the server' }, 409);
    for (const [k, v] of Object.entries(b)) { if (k === 'permissions' || k === 'notifications') Object.assign(p[k] ||= {}, v); else p[k] = v; }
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

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'); const json = (o, c = 200) => { res.writeHead(c, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(o)); };
  if (u.pathname === '/_log') return json(log);
  if (u.pathname === '/_hide') { hidden.add(u.searchParams.get('id')); return json({ hidden: [...hidden] }); }
  if (u.pathname === '/_unhide') { hidden.clear(); return json({}); }
  if (u.pathname === '/api/models') return json({ models: MODELS.filter(m => PROVIDERS.find(p => p.id === m.provider && p.enabled && (p.key || !p.builtin))), cachedAt: now() });
  if (u.pathname === '/api/providers' && req.method === 'GET') return json({ providers: PROVIDERS.map(pv) });
  if (u.pathname === '/api/models/refresh') { PROVIDERS.forEach(p => { if (p.key || !p.builtin) p.fetchedAt = new Date().toISOString(); }); return json({ models: MODELS.filter(m => PROVIDERS.find(p => p.id === m.provider && p.enabled && (p.key || !p.builtin))), cachedAt: now() }); }
  if (u.pathname === '/api/providers' && req.method === 'POST') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const o = JSON.parse(b || '{}'); if (!o.name || !/^https?:\/\//.test(o.baseUrl || '')) return json({ error: 'bad_request', message: 'name and an http(s) baseUrl are required' }, 400); let id = String(o.name).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, ''); const base = id; let n = 2; while (PROVIDERS.some(p => p.id === id)) id = base + '-' + n++; const p = { id, name: o.name, enabled: o.enabled !== false, key: o.apiKey || '', builtin: false, baseUrl: o.baseUrl, fetchedAt: new Date().toISOString() }; PROVIDERS.push(p); res.writeHead(201, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(pv(p))); }); return; }
  { const m = /^\/api\/providers\/([\w-]+)$/.exec(u.pathname); if (m && req.method === 'DELETE') { const p = PROVIDERS.find(x => x.id === m[1]); if (!p) return json({ error: 'not_found', message: 'no such provider' }, 404); if (p.builtin) return json({ error: 'builtin', message: 'built-in providers cannot be deleted' }, 409); PROVIDERS.splice(PROVIDERS.indexOf(p), 1); res.writeHead(204); return res.end(); } if (m && req.method === 'PUT') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const p = PROVIDERS.find(x => x.id === m[1]); if (!p) return json({ error: 'not_found', message: 'no such provider' }, 404); const o = JSON.parse(b || '{}'); if (o.apiKey !== undefined) p.key = o.apiKey; if (!p.builtin) { if (o.name) p.name = o.name; if (o.baseUrl) p.baseUrl = o.baseUrl; } if (o.enabled !== undefined) p.enabled = o.enabled; json(pv(p)); }); return; } }
  { const m = /^\/api\/sessions\/([\w-]+)\/model$/.exec(u.pathname); if (m && req.method === 'POST') { let b = ''; req.on('data', d => b += d); req.on('end', () => { const o = JSON.parse(b || '{}'); const mm = MODELS.find(x => x.provider === o.provider && x.id === o.modelId); if (!mm) return json({ error: 'not_found', message: 'no such model' }, 404); curModel = mm; usage.maxTokens = mm.contextWindow; json({ provider: mm.provider, modelId: mm.id }); }); return; } }
  if (u.pathname === '/api/server-info') return json({ version: '0.26.0', piVersion: '1.5.0', profiles: { count: profiles.length, active: activeProfile }, engines: [{ id: 'durable', name: 'Hearth', available: true }], uptimeSeconds: 7260, errors: ['12:01 provider timeout (retrying)', '12:03 tool web_fetch failed: 502'] });
  if (u.pathname.startsWith('/api/profiles')) { let b = ''; req.on('data', d => b += d); req.on('end', () => profilesApi(req, res, u, b, json)); return; }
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
