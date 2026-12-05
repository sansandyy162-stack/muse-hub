// Implementasi REFERENSI Noise_XX_25519_AESGCM_SHA256 (Node.js, crypto bawaan).
// Dipakai sebagai oracle untuk implementasi Kotlin M1 + generator vektor interop.
// BUKAN bagian dari APK — hanya tool verifikasi di tools/noise-reference/.
// Spesifikasi: Noise Protocol Framework rev.34, section 5 (CipherState /
// SymmetricState / HandshakeState) + section 12 (XX pattern).
// Vektor resmi: cacophony vectors (centromere/cacophony, vectors/cacophony.txt),
// protokol Noise_XX_25519_AESGCM_SHA256, prologue "John Galt".
'use strict';
const crypto = require('node:crypto');

const HASHLEN = 32;
const PROTOCOL_NAME = 'Noise_XX_25519_AESGCM_SHA256';

function sha256(data) {
  return crypto.createHash('sha256').update(data).digest();
}
function hmacSha256(key, data) {
  return crypto.createHmac('sha256', key).update(data).digest();
}

// HKDF RFC 5869, info kosong (sesuai pemakaian Noise MixKey/MixKeyAndHash/Split).
// Mengembalikan nOutputs * HASHLEN byte.
function hkdf(salt, ikm, nOutputs) {
  const prk = hmacSha256(salt, ikm);
  let t = Buffer.alloc(0);
  const parts = [];
  for (let i = 1; i <= nOutputs; i++) {
    t = hmacSha256(prk, Buffer.concat([t, Buffer.from([i])]));
    parts.push(t);
  }
  return Buffer.concat(parts);
}

// Nonce AESGCM Noise (spesifikasi §10.4): 4 byte nol + 8 byte BIG-endian
// counter. PERHATIAN: berbeda dengan ChaChaPoly (§10.3) yang memakai
// LITTLE-endian — asimetri ini yang membuat enkripsi nonce 0 lolos tapi
// nonce >= 1 gagal bila tertukar (lihat noise-chacha.js).
function nonceBytes(n) {
  const nonce = Buffer.alloc(12);
  nonce.writeBigUInt64BE(BigInt(n), 4);
  return nonce;
}

class CipherState {
  constructor() {
    this.k = null; // Buffer 32 byte, null = belum ada kunci
    this.n = 0;
  }
  hasKey() { return this.k !== null; }
  setKey(k) { this.k = Buffer.from(k); this.n = 0; }
  encryptWithAd(ad, plaintext) {
    if (!this.hasKey()) return Buffer.from(plaintext);
    const cipher = crypto.createCipheriv('aes-256-gcm', this.k, nonceBytes(this.n));
    cipher.setAAD(ad);
    const ct = Buffer.concat([cipher.update(plaintext), cipher.final()]);
    const out = Buffer.concat([ct, cipher.getAuthTag()]);
    this.n += 1;
    return out;
  }
  decryptWithAd(ad, ciphertext) {
    if (!this.hasKey()) return Buffer.from(ciphertext);
    if (ciphertext.length < 16) throw new Error('Noise: ciphertext terlalu pendek (< 16 byte tag)');
    const decipher = crypto.createDecipheriv('aes-256-gcm', this.k, nonceBytes(this.n));
    decipher.setAAD(ad);
    decipher.setAuthTag(ciphertext.subarray(ciphertext.length - 16));
    // final() melempar bila tag salah — n TIDAK naik bila dekripsi gagal.
    const pt = Buffer.concat([
      decipher.update(ciphertext.subarray(0, ciphertext.length - 16)),
      decipher.final(),
    ]);
    this.n += 1;
    return pt;
  }
  // Transport stateless (ala snow StatelessTransportState): nonce eksplisit,
  // AD kosong, counter internal tidak dipakai.
  encryptStateless(nonce, plaintext) {
    if (!this.hasKey()) throw new Error('Noise: transport belum punya kunci');
    const cipher = crypto.createCipheriv('aes-256-gcm', this.k, nonceBytes(nonce));
    cipher.setAAD(Buffer.alloc(0));
    return Buffer.concat([
      cipher.update(plaintext), cipher.final(), cipher.getAuthTag(),
    ]);
  }
  decryptStateless(nonce, ciphertext) {
    if (!this.hasKey()) throw new Error('Noise: transport belum punya kunci');
    if (ciphertext.length < 16) throw new Error('Noise: ciphertext terlalu pendek (< 16 byte tag)');
    const decipher = crypto.createDecipheriv('aes-256-gcm', this.k, nonceBytes(nonce));
    decipher.setAAD(Buffer.alloc(0));
    decipher.setAuthTag(ciphertext.subarray(ciphertext.length - 16));
    return Buffer.concat([
      decipher.update(ciphertext.subarray(0, ciphertext.length - 16)),
      decipher.final(),
    ]);
  }
}

class SymmetricState {
  constructor() {
    this.cs = new CipherState();
    this.ck = Buffer.alloc(0);
    this.h = Buffer.alloc(0);
  }
  initializeSymmetric(protocolName) {
    const name = Buffer.from(protocolName, 'ascii');
    this.h = name.length <= HASHLEN
      ? Buffer.concat([name, Buffer.alloc(HASHLEN - name.length)])
      : sha256(name);
    this.ck = Buffer.from(this.h);
  }
  mixKey(inputKeyMaterial) {
    const out = hkdf(this.ck, inputKeyMaterial, 2);
    this.ck = out.subarray(0, HASHLEN);
    this.cs.setKey(out.subarray(HASHLEN, 2 * HASHLEN));
  }
  mixHash(data) {
    this.h = sha256(Buffer.concat([this.h, data]));
  }
  encryptAndHash(plaintext) {
    const ct = this.cs.encryptWithAd(this.h, plaintext);
    this.mixHash(ct);
    return ct;
  }
  decryptAndHash(ciphertext) {
    const pt = this.cs.decryptWithAd(this.h, ciphertext);
    this.mixHash(ciphertext);
    return pt;
  }
  split() {
    const out = hkdf(this.ck, Buffer.alloc(0), 2);
    const c1 = new CipherState(); c1.setKey(out.subarray(0, HASHLEN));
    const c2 = new CipherState(); c2.setKey(out.subarray(HASHLEN, 2 * HASHLEN));
    return [c1, c2];
  }
}

// Kunci X25519 mentah <-> DER (PKCS#8 privat, SPKI publik).
// PKCS#8: 302e020100300506032b656e04220420 || priv(32)
// SPKI:    302a300506032b656e032100 || pub(32)
const PKCS8_PREFIX = Buffer.from('302e020100300506032b656e04220420', 'hex');
const SPKI_PREFIX = Buffer.from('302a300506032b656e032100', 'hex');
function privKeyObject(priv) {
  return crypto.createPrivateKey({
    key: Buffer.concat([PKCS8_PREFIX, Buffer.from(priv)]),
    format: 'der', type: 'pkcs8',
  });
}
function pubKeyObject(pub) {
  return crypto.createPublicKey({
    key: Buffer.concat([SPKI_PREFIX, Buffer.from(pub)]),
    format: 'der', type: 'spki',
  });
}
function x25519Public(priv) {
  const pubDer = crypto.createPublicKey(privKeyObject(priv))
    .export({ format: 'der', type: 'spki' });
  return Buffer.from(pubDer.subarray(pubDer.length - 32));
}
function x25519Dh(priv, pub) {
  return crypto.diffieHellman({
    privateKey: privKeyObject(priv),
    publicKey: pubKeyObject(pub),
  });
}
function x25519Keypair(priv) {
  if (priv) return { priv: Buffer.from(priv), pub: x25519Public(priv) };
  const { publicKey, privateKey } = crypto.generateKeyPairSync('x25519');
  const privDer = privateKey.export({ format: 'der', type: 'pkcs8' });
  const pubDer = publicKey.export({ format: 'der', type: 'spki' });
  return {
    priv: Buffer.from(privDer.subarray(privDer.length - 32)),
    pub: Buffer.from(pubDer.subarray(pubDer.length - 32)),
  };
}

// Handshake XX, pola:
//   -> e
//   <- e, ee, s, es
//   -> s, se
class NoiseXX {
  // opts: { initiator, prologue, staticPriv?, ephemeralPriv? }
  // staticPriv/ephemeralPriv: Buffer 32 byte bila kunci tetap (untuk test);
  // bila null, kunci dibuat acak.
  constructor(opts) {
    this.initiator = !!opts.initiator;
    this.ss = new SymmetricState();
    this.ss.initializeSymmetric(PROTOCOL_NAME);
    this.ss.mixHash(Buffer.from(opts.prologue || []));
    this.s = x25519Keypair(opts.staticPriv);
    this.e = x25519Keypair(opts.ephemeralPriv);
    this.rs = null; // static public key lawan
    this.re = null; // ephemeral public key lawan
    this.step = 0; // pesan handshake berikutnya (0, 1, 2)
    this.handshakeHash = null;
    this.sendCipher = null;
    this.recvCipher = null;
  }

  // ---- Initiator ----
  writeMessage1(payload) {
    if (!this.initiator || this.step !== 0) throw new Error('Noise: writeMessage1 di luar urutan');
    // Token "e": tulis e.pub, MixHash(e.pub), lalu EncryptAndHash(payload).
    this.ss.mixHash(this.e.pub);
    const out = Buffer.concat([this.e.pub, this.ss.encryptAndHash(payload)]);
    this.step = 1;
    return out;
  }
  readMessage2(msg) {
    if (!this.initiator || this.step !== 1) throw new Error('Noise: readMessage2 di luar urutan');
    this.re = msg.subarray(0, 32);
    this.ss.mixHash(this.re);
    this.ss.mixKey(x25519Dh(this.e.priv, this.re));
    const encS = msg.subarray(32, 80);
    this.rs = this.ss.decryptAndHash(encS);
    // Token "es": DH(kunci EPHEMERAL initiator, kunci STATIK responder).
    this.ss.mixKey(x25519Dh(this.e.priv, this.rs));
    const payload = this.ss.decryptAndHash(msg.subarray(80));
    this.step = 2;
    return payload;
  }
  writeMessage3(payload) {
    if (!this.initiator || this.step !== 2) throw new Error('Noise: writeMessage3 di luar urutan');
    const encS = this.ss.encryptAndHash(this.s.pub);
    // Token "se": DH(kunci STATIK initiator, kunci EPHEMERAL responder).
    this.ss.mixKey(x25519Dh(this.s.priv, this.re));
    const out = Buffer.concat([encS, this.ss.encryptAndHash(payload)]);
    this._finish();
    return out;
  }

  // ---- Responder ----
  readMessage1(msg) {
    if (this.initiator || this.step !== 0) throw new Error('Noise: readMessage1 di luar urutan');
    this.re = msg.subarray(0, 32);
    this.ss.mixHash(this.re);
    const payload = this.ss.decryptAndHash(msg.subarray(32));
    this.step = 1;
    return payload;
  }
  writeMessage2(payload) {
    if (this.initiator || this.step !== 1) throw new Error('Noise: writeMessage2 di luar urutan');
    const parts = [this.e.pub];
    this.ss.mixHash(this.e.pub);
    this.ss.mixKey(x25519Dh(this.e.priv, this.re));
    parts.push(this.ss.encryptAndHash(this.s.pub));
    this.ss.mixKey(x25519Dh(this.s.priv, this.re));
    parts.push(this.ss.encryptAndHash(payload));
    this.step = 2;
    return Buffer.concat(parts);
  }
  readMessage3(msg) {
    if (this.initiator || this.step !== 2) throw new Error('Noise: readMessage3 di luar urutan');
    const encS = msg.subarray(0, 48);
    this.rs = this.ss.decryptAndHash(encS);
    // Token "se" dari sisi responder: DH(kunci EPHEMERAL responder,
    // kunci STATIK initiator).
    this.ss.mixKey(x25519Dh(this.e.priv, this.rs));
    const payload = this.ss.decryptAndHash(msg.subarray(48));
    this._finish();
    return payload;
  }

  _finish() {
    this.handshakeHash = Buffer.from(this.ss.h);
    const [c1, c2] = this.ss.split();
    if (this.initiator) { this.sendCipher = c1; this.recvCipher = c2; }
    else { this.sendCipher = c2; this.recvCipher = c1; }
    this.step = 3;
  }
}

module.exports = {
  PROTOCOL_NAME, HASHLEN, sha256, hkdf, CipherState, SymmetricState,
  NoiseXX, x25519Public, x25519Dh, x25519Keypair,
};
