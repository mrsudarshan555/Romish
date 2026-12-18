#!/usr/bin/env node
// The "hands" helper for Android. The Roamies brain runs it as `node hands-android.mjs <command> <args...>` (the same
// commands the desktop helpers take) and reads the last line of stdout as JSON. It forwards the command to the Android
// app (through bridge.mjs), whose accessibility service reads and acts in other apps, and prints the answer.
// Coordinates are in dp (what the overlay page uses), so a point from a screenshot goes back to the screen unchanged.
import { writeFileSync } from 'node:fs';

const BRIDGE = process.env.ROAMIES_BRIDGE || 'http://127.0.0.1:8787';
const [cmd, ...args] = process.argv.slice(2);
const done = (o) => { process.stdout.write(JSON.stringify(o) + '\n'); process.exit(0); };

if (!cmd) done({ ok: false, error: 'no command' });
if (['trusted', 'guide', 'screencheck'].includes(cmd)) done({ ok: true, supported: true });

let res;
try {
  const r = await fetch(`${BRIDGE}/hands`, { method: 'POST', body: JSON.stringify({ cmd, args }) });
  res = await r.json();
} catch (e) {
  done({ ok: false, error: 'The Roamies bridge is not reachable: ' + (e?.message ?? e) });
}

// Progress for the cursor: the Sidekick hops to each spot the app touched.
for (const ev of res.events ?? []) process.stdout.write('@' + JSON.stringify(ev) + '\n');
delete res.events;

// A screenshot comes back as base64; the file the brain asked for is written here, in Termux.
if (cmd === 'capture' && res.ok !== false) {
  try {
    if (res.image) writeFileSync(args[0], Buffer.from(res.image, 'base64'));
    if (res.thumb && args[3]) writeFileSync(args[3], Buffer.from(res.thumb, 'base64'));
  } catch (e) { res = { ok: false, error: 'Could not save the screenshot: ' + e.message }; }
  delete res.image; delete res.thumb;
}
done(res);
