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

async function reply(ws, sid, text) {
  frame(ws, { type: 'sessions.status', sessionId: sid, status: 'streaming', running: true });
  ev(ws, sid, { type: 'agent_start' });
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
        reply(ws, sid, 'Here is a **fake reply** to: ' + c.message + '. It streams in a few words at a time so the pacing can be seen.'); return;
      }
      if (c.type === 'get_session_stats') return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { contextUsage: usage } } });
      if (c.type === 'compact') {
        ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true, data: { summary: 'Earlier turns summarized.' } } }); return;
      }
      return ok(ws, id, { response: { id: c.id, type: 'response', command: c.type, success: true } });
    }
    default: return fail(ws, id, 'unsupported', 'unknown type');
  }
}

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'); const json = (o, c = 200) => { res.writeHead(c, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(o)); };
  if (u.pathname === '/_log') return json(log);
  if (u.pathname === '/_hide') { hidden.add(u.searchParams.get('id')); return json({ hidden: [...hidden] }); }
  if (u.pathname === '/_unhide') { hidden.clear(); return json({}); }
  if (u.pathname === '/api/sessions') return json({ sessions });
  if (u.pathname === '/api/artifacts') return json({ items: artifacts, next: null });
  if (u.pathname === '/api/files') return json({ items: files, next: null });
  if (u.pathname.startsWith('/api/artifacts/')) { res.writeHead(200, { 'Content-Type': 'text/html' }); return res.end('<!doctype html><html><head><title>Meal plan</title></head><body><h1>Weekly meal plan</h1><p>Mon lentil stew</p><input type=range style="width:600px"></body></html>'); }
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
