#!/usr/bin/env node
/*
 * DROP·AIM — Licence issuing tool  (KEEP THIS PRIVATE)
 * ====================================================
 * This is the only thing that can create activation codes. It must live on YOUR
 * PC and nowhere else. The private key it generates never goes near the app.
 *
 *   node dropaim-licence.js init
 *       Creates a signing keypair. Writes:
 *         dropaim-private.pem   <- SECRET. Back it up. Never share, never commit.
 *         dropaim-public.txt    <- paste this into Licence.kt (PUBLIC_KEY_B64)
 *       Run ONCE. Re-running makes a NEW key that invalidates every code you
 *       have already issued, so it refuses to overwrite an existing key.
 *
 *   node dropaim-licence.js issue <DEVICE-ID> [--unit "51 Fd Regt"]
 *       Signs that device id and prints the activation code to send back.
 *       Also appends to issued-licences.csv so you keep a register.
 *
 *   node dropaim-licence.js verify <DEVICE-ID> <CODE>
 *       Checks a code locally — same maths the app performs.
 *
 *   node dropaim-licence.js fingerprint
 *       Derives the public key from your private key and compares it with the
 *       key compiled into Licence.kt. If those disagree, EVERY code this tool
 *       issues is rejected by that build, on every device — which looks exactly
 *       like "wrong code" to the operator. Run this first when activation fails
 *       across more than one device.
 *
 * Crypto: ECDSA over NIST P-256 with SHA-256. Chosen because Android has
 * supported it natively since API 23 (no extra library on the device), and it
 * is asymmetric: the app can only VERIFY, never MINT.
 */
'use strict';
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const DIR  = __dirname;
const PRIV = path.join(DIR, 'dropaim-private.pem');
const PUB  = path.join(DIR, 'dropaim-public.txt');
const REG  = path.join(DIR, 'issued-licences.csv');
// The app's copy of the public key. dropaim-public.txt is only a convenience
// file; what the device actually verifies against is the constant in here, and
// the two can drift apart without anything complaining.
const KT   = path.join(DIR, '..', 'android', 'app', 'src', 'main', 'java', 'com', 'dropaim', 'app', 'Licence.kt');

// The exact bytes that get signed. The app rebuilds this string and verifies
// against it, so the two MUST stay identical.
const payload = deviceId => `DROPAIM-V1:${deviceId.trim().toUpperCase()}`;

function init() {
  if (fs.existsSync(PRIV)) {
    console.error('REFUSING: ' + PRIV + ' already exists.');
    console.error('A new key would invalidate every code you have issued.');
    console.error('Delete it deliberately if you really want to start over.');
    process.exit(1);
  }
  const { privateKey, publicKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  fs.writeFileSync(PRIV, privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 });
  const spki = publicKey.export({ type: 'spki', format: 'der' }).toString('base64');
  fs.writeFileSync(PUB, spki + '\n');
  console.log('Keypair created.\n');
  console.log('  PRIVATE KEY : ' + PRIV);
  console.log('                *** back this up, never share it ***\n');
  console.log('  PUBLIC KEY  : ' + PUB);
  console.log('\nPaste this into Licence.kt as PUBLIC_KEY_B64:\n');
  console.log(spki + '\n');
}

function issue(deviceId, unit) {
  if (!fs.existsSync(PRIV)) { console.error('No private key. Run: node dropaim-licence.js init'); process.exit(1); }
  const id = deviceId.trim().toUpperCase();
  if (!/^[A-Z0-9-]{8,}$/.test(id)) { console.error('Device ID looks wrong: ' + deviceId); process.exit(1); }
  const key = crypto.createPrivateKey(fs.readFileSync(PRIV));
  const sig = crypto.sign('sha256', Buffer.from(payload(id), 'utf8'), key);
  const code = sig.toString('base64');

  const line = [new Date().toISOString(), id, (unit || '').replace(/,/g, ' '), code].join(',') + '\n';
  if (!fs.existsSync(REG)) fs.writeFileSync(REG, 'issued_utc,device_id,unit,code\n');
  fs.appendFileSync(REG, line);

  console.log('\n  Device ID : ' + id);
  if (unit) console.log('  Unit      : ' + unit);
  console.log('\n  ACTIVATION CODE (send this back):\n');
  console.log(code);
  console.log('\n  Registered in ' + path.basename(REG) + '\n');
}

function verify(deviceId, code) {
  if (!fs.existsSync(PUB)) { console.error('No public key file.'); process.exit(1); }
  const spki = fs.readFileSync(PUB, 'utf8').trim();
  const key = crypto.createPublicKey({ key: Buffer.from(spki, 'base64'), format: 'der', type: 'spki' });
  const ok = crypto.verify('sha256', Buffer.from(payload(deviceId), 'utf8'), key, Buffer.from(code.trim(), 'base64'));
  console.log(ok ? 'VALID — this code activates ' + deviceId.toUpperCase()
                 : 'INVALID — wrong code, or not for this device');
  process.exit(ok ? 0 : 2);
}

// Pull PUBLIC_KEY_B64 out of Licence.kt. Deliberately a dumb string match on
// the quoted value rather than anything clever: this has to keep working if the
// surrounding Kotlin is reformatted, and it has to fail loudly, not silently
// return something plausible, if the constant is gone.
function appKey() {
  if (!fs.existsSync(KT)) return { err: 'Licence.kt not found at ' + KT };
  const m = /PUBLIC_KEY_B64\s*(?::\s*String\s*)?=\s*"([^"]*)"/.exec(fs.readFileSync(KT, 'utf8'));
  if (!m) return { err: 'could not find PUBLIC_KEY_B64 in ' + KT };
  return { key: m[1].trim() };
}

function fingerprint() {
  if (!fs.existsSync(PRIV)) {
    console.error('No private key at ' + PRIV);
    console.error('Either you are on the wrong machine, or init was never run here.');
    process.exit(1);
  }
  const priv = crypto.createPrivateKey(fs.readFileSync(PRIV));
  const mine = crypto.createPublicKey(priv).export({ type: 'spki', format: 'der' }).toString('base64');

  console.log('\n  Public key derived from ' + path.basename(PRIV) + ':\n');
  console.log('    ' + mine + '\n');

  // The convenience file, if it is there. A mismatch here is harmless but means
  // one of the two was written by a different init run.
  if (fs.existsSync(PUB)) {
    const onDisk = fs.readFileSync(PUB, 'utf8').trim();
    console.log('  ' + path.basename(PUB) + ': ' + (onDisk === mine ? 'matches' : 'DIFFERENT — stale file'));
  } else {
    console.log('  ' + path.basename(PUB) + ': not present (fine, it is only a convenience copy)');
  }

  // This is the comparison that decides whether codes can ever work.
  const app = appKey();
  if (app.err) {
    console.log('  Licence.kt: ' + app.err);
    console.log('\n  Could not check the app. Compare the key above against');
    console.log('  PUBLIC_KEY_B64 in Licence.kt by eye.\n');
    process.exit(1);
  }
  if (app.key === mine) {
    console.log('  Licence.kt PUBLIC_KEY_B64: MATCHES\n');
    console.log('  Keys agree. A rejected code is therefore NOT a key problem —');
    console.log('  it is the wrong Device ID, or the code was damaged in transit.');
    console.log('  Remember the Device ID changes if the APK signing key changes,');
    console.log('  so an ID read from a debug build will not match a release build.\n');
    process.exit(0);
  }
  console.log('  Licence.kt PUBLIC_KEY_B64: DOES NOT MATCH\n');
  console.log('    app has : ' + app.key + '\n');
  console.log('  THIS IS THE FAULT. Every code signed by this private key is');
  console.log('  rejected by that build, on every device, with the same message');
  console.log('  the operator would see for a wrong code.\n');
  console.log('  Fix it one of two ways:');
  console.log('    - paste the key above into Licence.kt as PUBLIC_KEY_B64 and');
  console.log('      rebuild, if this private key is the one you intend to keep; or');
  console.log('    - issue codes with the private key that matches the build');
  console.log('      already in the field.\n');
  process.exit(2);
}

const [cmd, a, b] = process.argv.slice(2);
const unitIdx = process.argv.indexOf('--unit');
const unit = unitIdx > -1 ? process.argv[unitIdx + 1] : '';
if (cmd === 'init') init();
else if (cmd === 'issue' && a) issue(a, unit);
else if (cmd === 'verify' && a && b) verify(a, b);
else if (cmd === 'fingerprint') fingerprint();
else {
  console.log('Usage:');
  console.log('  node dropaim-licence.js init');
  console.log('  node dropaim-licence.js issue <DEVICE-ID> [--unit "name"]');
  console.log('  node dropaim-licence.js verify <DEVICE-ID> <CODE>');
  console.log('  node dropaim-licence.js fingerprint     <- run this when activation fails');
}
