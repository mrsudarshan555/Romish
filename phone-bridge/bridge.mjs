#!/usr/bin/env node
// phone-bridge: runs the Roamies brain (sidecar/sidekick.mjs) in Termux and talks to the Android app over localhost.
//   brain stdout  -> app : Server-Sent Events on http://127.0.0.1:8787/events  ({to, msg} or {to:"native", cmd})
//   app -> brain stdin   : POST http://127.0.0.1:8787/send  (one JSON message per request)
// It does what the Tauri shell does on the desktop: it reads the brain's messages and decides which window each one is for.
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.ROAMIES_BRIDGE_PORT || 8787);
const SCRIPT = process.env.ROAMIES_SIDEKICK || path.join(HERE, 'sidecar', 'sidekick.mjs');
const NODE = process.env.ROAMIES_NODE || process.execPath;

const clients = new Set();
const handsWait = new Map(); // hands requests waiting for the app's answer, by id
let handsSeq = 0;
const backlog = []; // messages the app has not been there to hear yet (the brain starts before the app connects)
let child = null, crashes = [];

function emit(o) {
  const line = `data: ${JSON.stringify(o)}\n\n`;
  if (!clients.size) { backlog.push(line); if (backlog.length > 300) backlog.shift(); return; }
  for (const c of clients) c.write(line);
}

// Message types that the desktop shell handles itself. On the phone each goes to the right window, or is dropped.
function route(m) {
  switch (m.type) {
    case 'ui': return m.msg && emit({ to: 'overlay', msg: m.msg });
    case 'panel': return m.msg && emit({ to: 'panel', msg: m.msg });
    case 'onboard': return m.msg && emit({ to: 'onboard', msg: m.msg });
    case 'panel_show': return emit({ to: 'native', cmd: 'panel_show' });
    case 'onboarding': return emit({ to: 'native', cmd: 'onboarding', mode: m.mode });
    case 'listen': return emit({ to: 'native', cmd: 'listen', wait: m.wait });
    case 'quit': return emit({ to: 'native', cmd: 'quit' });
    case 'diagnostics': return send({ type: 'diagnostics', shell: 'android', platform: 'android' });
    // tray menu, global shortcuts, updates, login item, click watching, notch, pills, wake word hold: desktop-only
    default: return;
  }
}

function send(o) { if (child?.stdin?.writable) child.stdin.write(JSON.stringify(o) + '\n'); }

function startBrain() {
  child = spawn(NODE, ['--require', path.join(HERE, 'platform-shim.cjs'), SCRIPT], {
    cwd: path.dirname(SCRIPT),
    env: {
      ...process.env,
      ROAMIES_VERSION: process.env.ROAMIES_VERSION || '0.1.0-android',
      // The "hands" (read and act in other apps, screenshots) are hands-android.mjs, which asks the Android app's accessibility service.
      ROAMIES_HANDS: path.join(HERE, 'hands-android.mjs'),
      // The brain offers its hands tools on Linux only when it sees a supported desktop; this tells it the helper is there.
      HYPRLAND_INSTANCE_SIGNATURE: process.env.HYPRLAND_INSTANCE_SIGNATURE || 'android',
      ROAMIES_BRIDGE: `http://127.0.0.1:${PORT}`,
      PATH: `${path.join(HERE, 'bin')}${path.delimiter}${process.env.PATH ?? ''}`, // xdg-open -> termux-open
    },
    stdio: ['pipe', 'pipe', 'inherit'],
  });
  let buf = '';
  child.stdout.on('data', (d) => {
    buf += d;
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i); buf = buf.slice(i + 1);
      try { route(JSON.parse(line)); } catch { /* not a message */ }
    }
  });
  child.on('exit', (code) => {
    child = null;
    const now = Date.now();
    crashes = crashes.filter((t) => now - t < 300000); crashes.push(now);
    if (crashes.length > 4) { console.error('[bridge] the brain keeps stopping; giving up. See the lines above.'); return; }
    console.error(`[bridge] the brain exited (${code}); restarting`);
    setTimeout(startBrain, 1000 * crashes.length);
  });
}

createServer((req, res) => {
  if (req.method === 'GET' && req.url === '/events') {
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
    res.write(': hi\n\n');
    clients.add(res);
    for (const l of backlog.splice(0)) res.write(l);
    send({ type: 'voice_ready' });
    const ping = setInterval(() => res.write(': ping\n\n'), 20000);
    req.on('close', () => { clearInterval(ping); clients.delete(res); });
    return;
  }
  if (req.method === 'POST' && req.url === '/send') {
    let body = '';
    req.on('data', (d) => { body += d; if (body.length > 8e6) req.destroy(); });
    req.on('end', () => {
      try { send(JSON.parse(body)); res.writeHead(204).end(); } catch { res.writeHead(400).end(); }
    });
    return;
  }
  // hands-android.mjs -> app: one request, held until the app answers (or says nothing for 2 minutes)
  if (req.method === 'POST' && req.url === '/hands') {
    let body = '';
    req.on('data', (d) => { body += d; });
    req.on('end', () => {
      let o; try { o = JSON.parse(body); } catch { res.writeHead(400).end(); return; }
      const reply = (r) => { if (!res.writableEnded) res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(r)); };
      if (!clients.size) return reply({ ok: false, error: 'The Roamies app is not open, so I cannot reach other apps. Ask the user to open Roamies.' });
      const id = ++handsSeq;
      const t = setTimeout(() => { handsWait.delete(id); reply({ ok: false, error: 'The phone did not answer in time.' }); }, 120000);
      handsWait.set(id, (r) => { clearTimeout(t); reply(r); });
      emit({ to: 'hands', id, cmd: o.cmd, args: o.args ?? [] });
    });
    return;
  }
  // app -> hands-android.mjs: the answer
  if (req.method === 'POST' && req.url === '/hands_result') {
    let body = '';
    req.on('data', (d) => { body += d; });
    req.on('end', () => {
      try { const o = JSON.parse(body); handsWait.get(o.id)?.(o.result); handsWait.delete(o.id); res.writeHead(204).end(); } catch { res.writeHead(400).end(); }
    });
    return;
  }
  if (req.url === '/health') { res.writeHead(200).end('ok'); return; }
  res.writeHead(404).end();
}).listen(PORT, '127.0.0.1', () => {
  console.error(`[bridge] listening on 127.0.0.1:${PORT}`);
  startBrain();
});

process.on('SIGINT', () => { child?.kill(); process.exit(0); });
process.on('SIGTERM', () => { child?.kill(); process.exit(0); });
