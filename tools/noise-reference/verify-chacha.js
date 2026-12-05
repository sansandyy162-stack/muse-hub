// Verifikasi varian ChaChaPoly/BLAKE2b melawan vektor cacophony
// Noise_XX_25519_ChaChaPoly_BLAKE2b (kunci sama dengan vektor AESGCM).
'use strict';
const { NoiseXX } = require('./noise-chacha.js');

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
  prologue: '4a6f686e2047616c74',
  initStatic: 'e61ef9919cde45dd5f82166404bd08e38bceb5dfdfded0a34c8df7ed542214d1',
  initEphemeral: '893e28b9dc6ca8d611ab664754b8ceb7bac5117349a4439a6b0569da977c464a',
  respStatic: '4a3acbfdb163dec651dfa3194dece676d437029c62a408b4c5ea9114246e4893',
  respEphemeral: 'bbdb4cdbd309f1a1f2e1456967fe288cadd6f712d65dc7b7793d5e63da6b375b',
  handshakeHash: '8cf47d7b3cb5804c0109d48e8bcdbee2cbb65687d8ea2c92994ca361fb86151ad93627b98936cbb32de56e8abb21def3925011ac3e35db9cbeea73ab9a4392c2',
  msgs: [
    { payload: '4c756477696720766f6e204d69736573', ciphertext: 'ca35def5ae56cec33dc2036731ab14896bc4c75dbb07a61f879f8e3afa4c79444c756477696720766f6e204d69736573' },
    { payload: '4d757272617920526f746862617264', ciphertext: '95ebc60d2b1fa672c1f46a8aa265ef51bfe38e7ccb39ec5be34069f1448088430505b6745ce64a5f33f0e8e3b83f11ce8802bca507f4f2d8b564dbe277e1966116e132faa2dfd70b8b077b9f94b913df5056ae1319469b824a98d54bbaa82c325595587064f978c4b6d104f7596e6f' },
    { payload: '462e20412e20486179656b', ciphertext: '99579e1c1ee15e422a57ddd6b16d37087b17558e8369c18991b4b2ca3a824abf904cdcf5458b5431a75af034ca9e9b982de039eaaf156775e2d580cd4e5ebae89c3f8cb2594b556d8a8169' },
    { payload: '4361726c204d656e676572', ciphertext: 'fc56eea290b3f3a21aac0c70cd5787b5ee99be37d2f4d751329b55' },
    { payload: '4a65616e2d426170746973746520536179', ciphertext: 'bb31c9da10d5639a4cdb88a12f5c61de41bbc7df09bf75d94f8184fe4157f5c68f' },
    { payload: '457567656e2042f6686d20766f6e2042617765726b', ciphertext: 'f6199cadb152fb27f82be0a0891ec76a33598ae92a46cab2fb5a8ed5bf48b7f267f8370af7' },
  ],
};

const init = new NoiseXX({
  initiator: true, prologue: hex(V.prologue),
  staticPriv: hex(V.initStatic), ephemeralPriv: hex(V.initEphemeral),
});
const resp = new NoiseXX({
  initiator: false, prologue: hex(V.prologue),
  staticPriv: hex(V.respStatic), ephemeralPriv: hex(V.respEphemeral),
});

const m1 = init.writeMessage1(hex(V.msgs[0].payload));
check('msg1 ciphertext', m1, V.msgs[0].ciphertext);
resp.readMessage1(m1);

const m2 = resp.writeMessage2(hex(V.msgs[1].payload));
check('msg2 ciphertext', m2, V.msgs[1].ciphertext);
init.readMessage2(m2);

const m3 = init.writeMessage3(hex(V.msgs[2].payload));
check('msg3 ciphertext', m3, V.msgs[2].ciphertext);
resp.readMessage3(m3);

check('handshake_hash (initiator)', init.handshakeHash, V.handshakeHash);
check('handshake_hash (responder)', resp.handshakeHash, V.handshakeHash);

check('transport msg3 re-encrypt', resp.sendCipher.encryptStateless(0, hex(V.msgs[3].payload)), V.msgs[3].ciphertext);
check('transport msg4 re-encrypt', init.sendCipher.encryptStateless(0, hex(V.msgs[4].payload)), V.msgs[4].ciphertext);
check('transport msg5 re-encrypt', resp.sendCipher.encryptStateless(1, hex(V.msgs[5].payload)), V.msgs[5].ciphertext);

if (failures.length > 0) {
  console.log(`\nGAGAL: ${failures.join(', ')}`);
  process.exit(1);
}
console.log('\nSEMUA CEK LOLOS — varian ChaChaPoly/BLAKE2b cocok dengan vektor cacophony.');
