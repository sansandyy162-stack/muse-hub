# v1.0.15 — Perbaiki giliran Elio gagal + fitur @mention

Tanggal: 6 Des 2026. Perintah user ~13:41 WIB ("Elio gagal. PERBAIKI",
tambah fitur mention @all dan tiap agen).

## Bukti live (room baru "Muse Hub", v1.0.13/14, 6 Des 13:40 WIB)

- Siaran paralel BERHASIL: Myong (acc_dhy) + Dhy (acc_elio) streaming
  barengan dengan kartu live "Mengetik...".
- Giliran Elio (acc_myon) GAGAL: entri sistem "Giliran Elio gagal:
  Koneksi WebSocket Noise gagal (percobaan 2). Round lanjut ke anggota
  berikutnya."
- Aplikasi sempat crash (banner CrashLog di daftar Ruang Relay).
  Ringkasan crash belum dikirim user — penyebab crash TIDAK bisa
  dibuktikan dari crash log; perbaikan di bawah menutup jalur yang
  bisa diidentifikasi dari kode.

## Diagnosis kegagalan Elio (dari kode)

1. "percobaan 2" = percobaan fallback gateway lease (5 dtk). Pesan
   itu hanya nomor percobaan TERAKHIR — artinya percobaan 1 (URL
   default, 12 dtk) juga gagal, tapi alasannya tidak tercatat di
   pesan. Dua koneksi WS gagal beruntun di koneksi data seluler yang
   lemah (status bar HP: 128KB/d) bersifat transien — Myong + Dhy di
   siaran yang sama berhasil.
2. `MuseAuthClient.cache` adalah `HashMap` biasa yang dipakai
   BERSAMA oleh 3 thread giliran (satu `NativeRelayMemberSender` per
   engine, satu thread per anggota sejak round paralel v1.0.13).
   Baca/tulis konkuren di HashMap bisa merusak internal map /
   melempar `ConcurrentModificationException` — kandidat penyebab
   crash live. `cache.clear()` saat `size > 64` di tengah konkurensi
   memperburuknya (membuang entri yang baru ditulis thread lain).

## Perbaikan

- `MuseAuthClient`: cache jadi `ConcurrentHashMap`; batas ukuran
  membuang SATU entri sembarang, bukan `clear()` menyeluruh.
- `NativeRelayMemberSender`: SATU retry per giliran bila koneksi WS
  gagal (jeda 3 dtk, kredensial segar forceRefresh). Hanya kegagalan
  koneksi WS yang di-retry — NeedsAuth / approval / kegagalan kirim
  tidak. `NoiseReplyClient` diekstrak sebagai interface supaya retry
  bisa di-unit-test dengan klien palsu.
- `MuseNoiseClient.connectNoiseDetailed`: pesan gagal kini menyebut
  kelas kegagalan TIAP percobaan, mis. "Koneksi WebSocket Noise
  gagal (2 percobaan: SocketTimeoutException)" — tanpa URL/token.
- Bahasa mode berurutan yang bocor ke mode paralel diperbaiki:
  "Round lanjut ke anggota berikutnya." → "Anggota lain tetap
  berjalan."
- `RelayEngine.runTurn` sudah menangkap exception pengirim (jadi
  `Failed`) — ditambah test: pengirim yang melempar tidak membunuh
  round atau anggota lain.

## Fitur @mention

- `@all` (case-insensitive) → semua anggota, eksplisit. Dulu `@all`
  hanya "kebetulan" jadi broadcast karena tidak cocok dengan nama
  siapa pun; kini ditangani eksplisit supaya UI bisa membedakannya
  dari pesan tanpa mention.
- `@<nama>` → HANYA anggota yang dimention yang menjawab (resolusi
  ke slotId, seperti sebelumnya); beberapa mention → anggota-anggota
  itu; tanpa mention / mention tak dikenal → semua anggota (fallback,
  tidak pernah diam tanpa balasan).
- Composer: ketik `@` → popup saran berisi @all + nama-nama anggota;
  ketuk untuk menyisipkan mention di posisi kursor.
- Bubble admin menampilkan "Ditujukan ke: <nama>" / "Ditujukan ke:
  Semua anggota" bila pesan menyebut target eksplisit. Anggota yang
  tidak dituju tidak menampilkan kartu apa pun.
- Resolver mention diekstrak ke `RelayEngine.Companion`
  (`resolveMentionTargets` / `targetDescription`) supaya engine dan
  UI memakai logika yang sama.

## Test baru

- `RelayEngineTest`: @all (case-insensitive, "@allow" bukan @all),
  beberapa mention, dispatch tertarget, label "Ditujukan ke",
  pengirim yang melempar tidak membunuh round.
- `NativeRelayMemberSenderTest`: retry WS sekali lalu berhasil,
  gagal dua kali jadi Failed tanpa retry ketiga, NeedsAuth tidak
  di-retry, `isWsConnectFailure`.
- `MuseAuthClientTest.cache_concurrentAccessFromParallelTurns_isSafe`:
  10 thread x cookie berbeda, masing-masing 3x fetch — semua Ok,
  tanpa exception.

## Yang belum terverifikasi live

- Ringkasan crash user belum diterima — bila crash terulang, salin
  dari banner CrashLog; penyebab pasti baru bisa dipastikan dari
  jejak itu.
- Retry WS menutupi kegagalan transien, bukan membuktikan penyebab
  Elio kemarin (jaringan lemah vs sesi acc_myon). Bila Elio gagal
  lagi setelah retry, entri sistem kini menyebut kelas kegagalannya
  (timeout vs DNS vs TLS) — itu yang dilaporkan ke developer.
