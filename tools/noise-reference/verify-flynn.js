// Verifikasi referensi Node melawan vektor flynn/noise (vectors.txt,
// format lama) untuk Noise_XX_25519_AESGCM_SHA256, prologue kosong,
// payload handshake kosong. Seksi pertama (baris ~4888).
// Dipakai sebagai pembanding independen untuk vektor cacophony.
'use strict';
const { NoiseXX } = require('./noise.js');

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

const V = {
  initStatic: '000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f',
  respStatic: '0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20',
  initEphemeral: '202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f',
  respEphemeral: '4142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60',
  msg0: '358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd166254',
  msg1: '64b101b1d0be5a8704bd078f9895001fc03e8e9f9522f188dd128d9846d484665393019dbd6f438795da206db0886610b26108e424142c2e9b5fd1f7ea70cde8767ce62d7e3c0e9bcefe4ab872c0505b9e824df091b74ffe10a2b32809cab21f',
  msg2: 'e610eadc4b00c17708bf223f29a66f02342fbedf6c0044736544b9271821ae40e70144cecd9d265dffdc5bb8e051c3f83db32a425e04d8f510c58a43325fbc56',
  msg3: '9ea1da1ec3bfecfffab213e537ed1791bfa887dd9c631351b3f63d6315ab9a',
  msg4: '217c5111fad7afde33bd28abaff3def88a57ab50515115d23a10f28621f842',
  msg3Payload: '79656c6c6f777375626d6172696e65', // hellosubmarine
  msg4Payload: '7375626d6172696e6579656c6c6f77', // submarineyellow
};

const init = new NoiseXX({
  initiator: true, prologue: Buffer.alloc(0),
  staticPriv: hex(V.initStatic), ephemeralPriv: hex(V.initEphemeral),
});
const resp = new NoiseXX({
  initiator: false, prologue: Buffer.alloc(0),
  staticPriv: hex(V.respStatic), ephemeralPriv: hex(V.respEphemeral),
});

const m0 = init.writeMessage1(Buffer.alloc(0));
check('msg0 ciphertext', m0, V.msg0);
const p0 = resp.readMessage1(m0);
check('msg0 payload kosong', p0, '');

const m1 = resp.writeMessage2(Buffer.alloc(0));
check('msg1 ciphertext', m1, V.msg1);
const p1 = init.readMessage2(m1);
check('msg1 payload kosong', p1, '');

const m2 = init.writeMessage3(Buffer.alloc(0));
check('msg2 ciphertext', m2, V.msg2);
const p2 = resp.readMessage3(m2);
check('msg2 payload kosong', p2, '');

console.log('handshake_hash init =', init.handshakeHash.toString('hex'));
console.log('handshake_hash resp =', resp.handshakeHash.toString('hex'));

// Transport: msg3 init->resp nonce 0, msg4 resp->init nonce 0.
check('transport msg3 re-encrypt', init.sendCipher.encryptStateless(0, hex(V.msg3Payload)), V.msg3);
check('transport msg4 re-encrypt', resp.sendCipher.encryptStateless(0, hex(V.msg4Payload)), V.msg4);
check('transport msg3 decrypt', init.sendCipher.decryptStateless(0, hex(V.msg3)), V.msg3Payload);
check('transport msg4 decrypt', resp.sendCipher.decryptStateless(0, hex(V.msg4)), V.msg4Payload);

if (failures.length > 0) {
  console.log(`\nGAGAL: ${failures.length} cek tidak cocok: ${failures.join(', ')}`);
  process.exit(1);
}
console.log('\nSEMUA CEK LOLOS — referensi Node cocok dengan vektor flynn Noise_XX_25519_AESGCM_SHA256.');
