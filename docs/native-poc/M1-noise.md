# M1 — Noise XX Handshake (PoC Protokol Native Muse)

Milestone 1 dari PoC relay native antar akun Muse Hub: implementasi
`Noise_XX_25519_AESGCM_SHA256` (handshake + transport stateless) dalam
Kotlin, diverifikasi melawan vektor resmi dan oracle referensi Node.js.

Status: **SELESAI — kode + test + CI hijau** (run 47521634708, lihat
"Bukti" di bawah). Tidak ada APK yang dirilis untuk M1.

> Riwayat status (jujur): implementasi pertama (commit `bab2a3d`)
> diklaim selesai padahal CI run 47520134232 MERAH — 4 dari 8 test
> gagal. Akar masalah ditemukan dan diperbaiki dalam dua commit
> (`9fe4cd9`, `c2b7ba8`); run 47521278087 masih merah (1 test gagal),
> run 47521634708 HIJAU. Detail di "Temuan saat perbaikan CI merah".

## Yang dibuat

### Referensi Node.js — `tools/noise-reference/`

Implementasi referensi independen (crypto bawaan Node: X25519,
AES-256-GCM, SHA-256, HKDF manual) + verifier, di luar `app/` (tidak
ikut ke APK):

- `noise.js` — Noise XX initiator + responder + transport stateless.
- `verify-vectors.js` — melawan vektor cacophony (AESGCM).
- `verify-flynn.js` — melawan vektor flynn/noise (AESGCM, prologue
  kosong) sebagai pembanding independen.
- `noise-chacha.js` + `verify-chacha.js` — varian ChaChaPoly/BLAKE2b
  (dipakai saat debugging; membuktikan logika handshake benar).
- `gen-interop-vectors.js` + `interop-vectors.json` — vektor
  deterministik kasus Muse (prologue kosong, payload kosong, kunci
  tetap) untuk unit test Kotlin.

### Implementasi Kotlin — `app/src/main/java/com/masdien/musehub/core/native/`

- `NoiseHandshake.kt` — pola XX lengkap (initiator + responder),
  prologue kosong, payload kosong; state machine menolak urutan
  salah; `split()` → (send, receive) `StatelessTransport`.
- `StatelessTransport.kt` — nonce manual mulai 0, naik 1 per pesan;
  gagal dekripsi = `NoiseException`, nonce terima tidak maju.
- `CipherState.kt` — AES-256-GCM (§5.1, nonce §10.4).
- `SymmetricState.kt` — MixKey/MixHash/EncryptAndHash/DecryptAndHash/Split.
- `HkdfSha256.kt`, `X25519.kt` — HKDF-SHA256 dan X25519 via
  BouncyCastle (`org.bouncycastle:bcprov-jdk18on:1.82`).
- `NoiseException.kt` — satu tipe error untuk semua kegagalan Noise.
- Tidak ada dependensi ke UI/WebView/TokenProvider. Cakupan M1 HANYA
  handshake + transport primitif — framing Chunk dan codec Protobuf
  adalah M3.

### Unit test — `app/src/test/java/com/masdien/musehub/core/native/NoiseHandshakeTest.kt`

- (a) Vektor resmi cacophony: msg1/msg2/msg3 + handshake_hash
  byte-per-byte, transport dekripsi + enkripsi ulang.
- (b) Vektor flynn: sama, prologue kosong + payload kosong.
- (c) Vektor interop Node: pesan handshake + hash + transport dua
  arah (nonce 0, 1, 2) — Kotlin mendekripsi ciphertext Node dan
  menghasilkan byte yang sama.
- (d) Round-trip kunci acak dua arah (termasuk payload kosong dan
  1000 byte) + progresi nonce.
- (e) Negatif: tag rusak, nonce salah, ciphertext terpotong, kunci
  salah → `NoiseException`, bukan plaintext palsu; nonce tidak maju
  setelah gagal.
- Sanity primitif: X25519 vektor RFC 7748 §5.2 (Alice).

### CI

`.github/workflows/build-apk.yml`: langkah `testDebugUnitTest`
ditambahkan sebelum `assembleRelease`; laporan test di-upload bila
ada yang gagal.

## Vektor yang dipakai (koreksi terhadap brief)

Brief M1 menunjuk
`raw.githubusercontent.com/noiseprotocol/noise-spec/master/output/vectors.txt`
— **URL itu tidak ada (404)**; repo `noise-spec` tidak berisi
`vectors.txt`. Vektor resmi yang dipakai:

1. **cacophony** (kanonis): `centromere/cacophony`, file
   `vectors/cacophony.txt` (JSON) — seksi
   `Noise_XX_25519_AESGCM_SHA256` (prologue "John Galt").
2. **flynn/noise** `vectors.txt` — sumber kedua, format lama
   (prologue kosong, payload kosong). Independen dari cacophony
   dan cocok dengan implementasi Python `noiseprotocol` 0.3.1.

## Temuan saat perbaikan CI merah (run 47520134232 → 47521634708)

CI pertama M1 merah: 8 test, 4 gagal (`cacophonyVector`,
`flynnVector`, `nodeInteropVectors`, `tamperedCiphertext`). Empat
test lain lolos (round-trip, urutan salah, HKDF, X25519) — artinya
implementasi konsisten dengan dirinya sendiri tapi menyimpang dari
spesifikasi pada byte absolut. Tiga akar masalah, semuanya sudah
diperbaiki:

1. **Init SymmetricState salah (bug implementasi, commit `9fe4cd9`).**
   `SymmetricState` memakai `h = ck = SHA-256(nama protokol)`.
   Spesifikasi §5.2: bila nama ≤ HASHLEN (32 byte), `h = nama +
   byte nol sampai 32` — hash hanya bila nama LEBIH PANJANG dari
   HASHLEN. `"Noise_XX_25519_AESGCM_SHA256"` = 29 byte, jadi harus
   di-padding nol. Kedua sisi memakai kesalahan yang sama → round-trip
   lolos, semua byte mutlak (msg1/2/3, handshake_hash, transport)
   menyimpang → ketiga test vektor gagal. Perbandingan token demi
   token dengan `tools/noise-reference/noise.js` memastikan ini
   satu-satunya penyimpangan implementasi: pemetaan DH `es`/`se`,
   penugasan Split c1/c2, nonce AESGCM big-endian, dan MixHash prologue
   semuanya sudah benar.
2. **Destruktur `split()` salah di test (bug test, commit `9fe4cd9`).**
   `tamperedCiphertext` memakai `val (_, respSend) = resp.split()` —
   elemen kedua split responder adalah *receive* (c1), kunci yang sama
   dengan `initSend`, sehingga dekripsi "kunci salah" tidak melempar.
   Yang benar `val (respSend, _) = resp.split()` (send responder =
   c2). Baris 338.
3. **Payload cacophony "Böhm" Latin-1, bukan UTF-8 (bug data test,
   commit `c2b7ba8`).** Vektor `messages[5]` = 21 byte: ö = `0xF6`
   Latin-1. Test memakai `utf8("Eugen Böhm von Bawerk")` = 22 byte
   (`0xC3 0xB6`). Dekripsi transport msg [5] sudah benar, tapi
   `assertArrayEquals` gagal karena ekspektasi 1 byte lebih panjang.
   Diperbaiki dengan memakai byte mentah dari `vectors-xx.json`
   (`457567656e2042f6686d20766f6e2042617765726b`).
   Catatan: klaim "prologue cacophony = Julio_Caesar" yang sempat
   beredar SALAH — `vectors-xx.json` membuktikan `init_prologue` =
   `"John Galt"` (`4a6f686e2047616c74`); test sudah benar sejak awal.

## Dua temuan penting (sudah diperbaiki, dicatat supaya tidak terulang)

1. **Nonce AESGCM adalah BIG-endian** (spesifikasi §10.4: 4 byte nol +
   8 byte big-endian counter). ChaChaPoly (§10.3) memakai
   little-endian — asimetri ini membuat semua enkripsi nonce 0 lolos
   (kedua encoding identik untuk nol) tapi pesan pertama dengan
   nonce 1 (msg3) gagal. Ditemukan dengan menginstrumentasi pustaka
   Python `noise` (yang lolos semua vektor) dan membandingkan
   (kunci, nonce, AD, plaintext) per enkripsi.
2. **Urutan transport cacophony dimulai dari responder** ([3]
   resp→init nonce 0, [4] init→resp nonce 0, [5] resp→init nonce 1).
   Ini konvensi harness, bukan protokol — flynn memulai dari
   initiator. Keduanya konsisten dengan spesifikasi.

## Bukti

- Referensi Node (lokal, sebelum Kotlin ditulis):
  `node verify-vectors.js`, `node verify-flynn.js`,
  `node verify-chacha.js` — **semua cek PASS** (14/14 cacophony
  AESGCM; flynn lengkap incl. transport; ChaCha lengkap).
- Pustaka Python `noiseprotocol` 0.3.1 (independen): semua cek
  flynn PASS — dipakai sebagai oracle ketiga saat debugging.
- CI GitHub Actions:
  - Run 47520134232 (commit `bab2a3d`): **MERAH** —
    `testDebugUnitTest`, 8 test, 4 gagal (lihat "Temuan saat
    perbaikan CI merah" di atas).
  - Run 47521278087 (commit `9fe4cd9`): **MERAH** — 8 test, 1 gagal
    (cacophony transport msg [5], bug data Latin-1).
  - Run 47521634708 (commit `c2b7ba8`, main): **HIJAU** —
    `testDebugUnitTest` (8/8 test) + `assembleRelease`.

## Yang masih butuh verifikasi live

**Tidak ada.** M1 murni komputasi lokal (handshake + enkripsi) tanpa
jaringan, akun, atau perangkat — semua sudah terbukti oleh vektor
resmi + CI. Verifikasi live baru relevan di M3/M4 (kirim pesan nyata
antar akun di HP).

## Langkah berikutnya (M2)

Auth flow: cookie → wake → lease-vm → token, memakai handshake M1
sebagai transport terenkripsi. Framing Chunk dan Protobuf tetap M3.
