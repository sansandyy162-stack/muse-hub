// Verifikasi implementasi referensi Node melawan vektor resmi cacophony
// Noise_XX_25519_AESGCM_SHA256 (vectors-xx.json).
// Cek: pesan handshake 1-3 byte-per-byte, handshake_hash, dan pesan
// transport 1-3 (dekripsi dua arah dengan kunci hasil Split).
// Keluar 0 bila semua cocok, 1 bila ada yang gagal.
'use strict';
const { NoiseXX } = require('./noise.js');
const vector = require('./vectors-xx.json');

const hex = (s) => Buffer.from(s, 'hex');
const failures = [];
function check(name, actual, expectedHex) {
  const expected = hex(expectedHex);
  const ok = Buffer.isBuffer(actual) && actual.equals(expected);
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} (panjang ${actual.length} vs ${expected.length})`);
  if (!ok) {
    failures.push(name);
    console.log(`  actual   = ${actual.toString('hex')}`);
    console.log(`  expected = ${expectedHex}`);
  }
}

const init = new NoiseXX({
  initiator: true,
  prologue: hex(vector.init_prologue),
  staticPriv: hex(vector.init_static),
  ephemeralPriv: hex(vector.init_ephemeral),
});
const resp = new NoiseXX({
  initiator: false,
  prologue: hex(vector.resp_prologue),
  staticPriv: hex(vector.resp_static),
  ephemeralPriv: hex(vector.resp_ephemeral),
});
const msgs = vector.messages;

// Pesan 1: initiator -> responder
const m1 = init.writeMessage1(hex(msgs[0].payload));
check('msg1 ciphertext', m1, msgs[0].ciphertext);
const p1 = resp.readMessage1(m1);
check('msg1 payload (responder)', p1, msgs[0].payload);

// Pesan 2: responder -> initiator
const m2 = resp.writeMessage2(hex(msgs[1].payload));
check('msg2 ciphertext', m2, msgs[1].ciphertext);
const p2 = init.readMessage2(m2);
check('msg2 payload (initiator)', p2, msgs[1].payload);

// Pesan 3: initiator -> responder
const m3 = init.writeMessage3(hex(msgs[2].payload));
check('msg3 ciphertext', m3, msgs[2].ciphertext);
const p3 = resp.readMessage3(m3);
check('msg3 payload (responder)', p3, msgs[2].payload);

// Handshake hash kedua sisi harus sama + sama dengan vektor.
check('handshake_hash (initiator)', init.handshakeHash, vector.handshake_hash);
check('handshake_hash (responder)', resp.handshakeHash, vector.handshake_hash);

// Pesan transport (stateless, AD kosong, nonce mulai 0 per arah).
// KONVENSI CACOPHONY: fase transport dimulai dari RESPONDER (bukan initiator
// seperti di flynn): [3] resp->init nonce 0; [4] init->resp nonce 0;
// [5] resp->init nonce 1. Urutan ini pilihan harness, bukan protokol.
const t3 = resp.sendCipher.decryptStateless(0, hex(msgs[3].ciphertext));
check('transport msg3 payload (resp->init, nonce 0)', t3, msgs[3].payload);
const t4 = init.sendCipher.decryptStateless(0, hex(msgs[4].ciphertext));
check('transport msg4 payload (init->resp, nonce 0)', t4, msgs[4].payload);
const t5 = resp.sendCipher.decryptStateless(1, hex(msgs[5].ciphertext));
check('transport msg5 payload (resp->init, nonce 1)', t5, msgs[5].payload);

// Enkripsi ulang transport dari sisi pengirim harus menghasilkan byte yang sama.
check('transport msg3 re-encrypt', resp.sendCipher.encryptStateless(0, hex(msgs[3].payload)), msgs[3].ciphertext);
check('transport msg4 re-encrypt', init.sendCipher.encryptStateless(0, hex(msgs[4].payload)), msgs[4].ciphertext);
check('transport msg5 re-encrypt', resp.sendCipher.encryptStateless(1, hex(msgs[5].payload)), msgs[5].ciphertext);

if (failures.length > 0) {
  console.log(`\nGAGAL: ${failures.length} cek tidak cocok: ${failures.join(', ')}`);
  process.exit(1);
}
console.log('\nSEMUA CEK LOLOS — referensi Node cocok dengan vektor resmi Noise_XX_25519_AESGCM_SHA256.');
