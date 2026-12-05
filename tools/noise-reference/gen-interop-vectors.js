// Generator vektor interop deterministik untuk unit test Kotlin (M1).
// Kasus Muse: prologue KOSONG, payload handshake KOSONG (seperti
// snow write_message(&[]) di ldjx7), kunci tetap supaya byte-nya stabil.
// Output: JSON ke stdout — nilainya ditempel sebagai konstanta hex di
// NoiseHandshakeTest.kt (tanpa parser JSON di test).
// Kunci di sini HANYA untuk test, bukan secret apa pun.
'use strict';
const { NoiseXX } = require('./noise.js');

const hex = (s) => Buffer.from(s, 'hex');
const V = {
  initStatic: '202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f',
  initEphemeral: '404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f',
  respStatic: '606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f',
  respEphemeral: '808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f',
};

const init = new NoiseXX({
  initiator: true, prologue: Buffer.alloc(0),
  staticPriv: hex(V.initStatic), ephemeralPriv: hex(V.initEphemeral),
});
const resp = new NoiseXX({
  initiator: false, prologue: Buffer.alloc(0),
  staticPriv: hex(V.respStatic), ephemeralPriv: hex(V.respEphemeral),
});

const empty = Buffer.alloc(0);
const m1 = init.writeMessage1(empty);
resp.readMessage1(m1);
const m2 = resp.writeMessage2(empty);
init.readMessage2(m2);
const m3 = init.writeMessage3(empty);
resp.readMessage3(m3);

// Transport dua arah, beberapa pesan per arah (uji progresi nonce).
const t = [];
function tx(sender, receiver, nonce, text) {
  const pt = Buffer.from(text, 'utf8');
  const ct = sender.sendCipher.encryptStateless(nonce, pt);
  const back = receiver.recvCipher.decryptStateless(nonce, ct);
  if (!back.equals(pt)) throw new Error('round-trip Node gagal untuk ' + text);
  t.push({ from: sender === init ? 'init' : 'resp', nonce, plaintext: pt.toString('hex'), ciphertext: ct.toString('hex') });
}
tx(init, resp, 0, 'halo dari initiator 0');
tx(resp, init, 0, 'halo dari responder 0');
tx(init, resp, 1, 'halo dari initiator 1');
tx(resp, init, 1, 'halo dari responder 1');
tx(init, resp, 2, 'pesan ketiga initiator');

const out = {
  protocol: 'Noise_XX_25519_AESGCM_SHA256',
  prologue: '',
  init_static: V.initStatic,
  init_ephemeral: V.initEphemeral,
  resp_static: V.respStatic,
  resp_ephemeral: V.respEphemeral,
  msg1: m1.toString('hex'),
  msg2: m2.toString('hex'),
  msg3: m3.toString('hex'),
  handshake_hash: init.handshakeHash.toString('hex'),
  transport: t,
};
console.log(JSON.stringify(out, null, 2));
