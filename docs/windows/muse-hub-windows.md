# Muse Hub Windows

- **Status:** v1.0.29 (Jalur Turbopack in-page untuk pembacaan token — pemicu v1.0.28 terpenuhi; POST langsung terbukti mati)
- **Framework:** Tauri 2 (Rust + WebView2 + frontend Vite + TypeScript vanilla)
- **Repo:** `sansandyy162-stack/muse-hub` (PUBLIK — tetap publik)
- **Rilis:** https://github.com/sansandyy162-stack/muse-hub/releases
- **Satu repo, satu rilis, dua installer:** setiap rilis membawa
  `app-release.apk` (Android) DAN `MuseHub-<versi>-setup.exe` (Windows),
  nomor versi SAMA di kedua platform.

## Kenapa Tauri 2

- Referensi desktop yang sudah dipelajari tim adalah ldjx7
  (`multi-agent-account-manager`, Tauri 2) — pola yang sama dipakai di
  sini: WebView sebagai tempat login + fallback permanen, protokol
  Noise native sebagai mode ringan, `data_directory` per akun.
- Alternatif yang dipertimbangkan: Electron (ukuran installer jauh
  lebih besar — Chromium dibundel; Tauri memakai WebView2 sistem) dan
  .NET WPF/WinUI (protokol Noise harus ditulis dari nol tanpa crate
  `snow`; tim sudah punya port Kotlin + referensi Rust ldjx7).
- Versi dependensi dipin sama dengan ldjx7 yang terverifikasi:
  `tauri =2.12.6`, `tauri-build =2.7.5`, `snow 0.9`,
  `tokio-tungstenite 0.26`, `reqwest 0.13`, `@tauri-apps/api/cli 2.12.5`,
  `vite ^6.2.0`, `typescript ^5.7.3`.
- **Keputusan installer: NSIS `.exe`, bukan MSI.** Alasan: NSIS adalah
  target yang dipakai ldjx7; satu file `.exe` yang familiar bagi user
  (klik-dua-kali, wizard biasa); MSI butuh WiX di CI dan memberi
  sedikit keuntungan untuk aplikasi single-user ini. Nama aset
  distabilkan di CI menjadi `MuseHub-<versi>-setup.exe` (nama bawaan
  Tauri mengandung spasi).

## Arsitektur

```
windows/
├── package.json / vite.config.ts / tsconfig.json / index.html
├── src/
│   ├── main.ts        # UI: Dashboard, Agent Hub rooms, chat, File Download, Setting
│   └── styles.css     # dark neon (palet Android) + tema terang
└── src-tauri/
    ├── Cargo.toml / tauri.conf.json / build.rs
    ├── capabilities/default.json
    ├── icons/         # ikon neon "M" (dibuat lokal dengan PIL)
    └── src/
        ├── main.rs / lib.rs      # AppState + semua Tauri command + round runner
        ├── protocol.rs           # Protobuf + Noise XX + REST + WS + event parser + kuota
        ├── store.rs              # akun / room / setting (JSON atomik di app data dir)
        ├── relay.rs              # prompt giliran + @mention + antrean FIFO (logika murni)
        ├── cookies.rs            # profil WebView2 per akun + baca cookie
        └── update.rs             # cek update (filter .exe) + unduh + buka installer
```

### Protokol native (port dari ldjx7 + Kotlin Android yang TERBUKTI live)

`protocol.rs` adalah port Rust dari `protocol_muse.rs` ldjx7 dan
`core/native/` Kotlin (Muse Hub Android v1.0.8+):

- Header peniru browser dibekukan sama seperti ldjx7 (Chrome 136,
  platform `"macOS"`) — sengaja TIDAK diubah ke `"Windows"` tanpa
  bukti live.
- `auth_check` → `vm/wake` (fire-and-forget) → `lease-vm`
  (`standard` lalu `hatch_vm`) → `token` → `noise-notary-token`
  (cadangan). Cache kredensial 240 detik, kunci SHA-256 cookie.
  CVM (`notary_token` diawali `delegation.`) → fallback WebView.
- Noise: crate `snow 0.9`, pola `Noise_XX_25519_AESGCM_SHA256`,
  `StatelessTransportState`, nonce manual mulai 0/0, chunk maks
  65.489 byte (`Chunk{chunk_id, index, total, bytes}`).
- Amplop Protobuf tulisan tangan (tanpa `.proto`, tanpa protoc):
  `ServiceRequest {1: service, 2: frame}`,
  `ServiceFrame {1: stream_id, 2: AppRequest, 3: Response,
  4: BodyChunk, 5: Reset}`, `AppRequest {1: verb, 2: path,
  3: headers, 4: body, 5: stream}`. Divergensi ldjx7 yang
  didokumentasikan di Kotlin (writer field 2 vs reader field 1)
  dipertahankan: decoder menerima keduanya, field 2 didahulukan.
- Urutan percobaan konek R4 (bukti live Android v1.0.8): URL default
  dulu (timeout 12 dtk), gateway lease sebagai fallback terakhir
  (timeout pendek 5 dtk). Bila gagal karena 401/403, kredensial
  di-refresh sekali.
- Kirim: `POST /chat/subscribe` (stream 1, `{"delta_stream": true}`)
  → `POST /chat/stream` (`items`, `node_id` UUID,
  `capabilities: ["delta_stream"]`). Terima: `delta.text_append`
  (streaming, emit tiap ≥8 karakter / 40 ms) → `delta.message_done`
  + settle 2 detik → selesai; `agent.status` idle + message_done =
  selesai. Approval dicek berkala tiap 2,5 detik saat teks diam ≥2
  detik, lewat `GET /approvals` (Sentinel); keputusan user
  diteruskan apa adanya via `POST /approvals/{id}/decide`
  (`allow` → `allow_once`, `allow_always_scoped` → `allow_always`).
  **Keputusan approval TIDAK PERNAH auto-decide.**
- Batas waktu streaming: hard 240 dtk, idle 90 dtk (diperpanjang 75
  dtk tiap ada event).
- Kuota jalur TERPISAH (Server Action `fetchSubscriptionAction`,
  `next-action` + parse RSC, discovery ID dari `/_next/static/*.js`
  bila ID hardcode gagal) — sama seperti Android.
- Unit test Rust (`cargo test`): round-trip Protobuf + pola Noise +
  resolusi URL WS + parse RSC kuota + rakit chunk (port test ldjx7).

### Relay Agent Hub (port RelayEngine Android)

- TIDAK ADA chatId native. Relay STATELESS: tiap giliran = koneksi
  Noise baru → subscribe → kirim prompt (brief + ringkasan +
  transkrip terakhir + pesan baru) → terima balasan → tutup.
- 1 round = SATU siaran paralel ke semua anggota sekaligus (satu
  task Tokio per anggota). Tanpa leader, tanpa memori room.
- Prompt giliran: konteks anggota + peran (ditentukan admin, teks
  bebas, boleh kosong) + riwayat (30 entri terakhir; rollover bila
  transkrip > 12.000 karakter: ringkasan + 5 entri terakhir).
- @mention: `@all` → semua; `@Nama` / `@id-akun` → hanya yang
  disebut (batas kata: `@Budi` ≠ `@Budiman`); tanpa mention yang
  cocok → semua (broadcast).
- Balasan: klik tombol "Balas" di pesan anggota (hover) — di desktop
  TIDAK ADA swipe-kiri (itu gestur sentuh Android); konteks balasan
  masuk prompt ("kamu satu-satunya anggota yang dituju kali ini")
  dan hanya anggota itu yang mendapat giliran.
- Antrean FIFO: pesan admin masuk antrean per room; round memproses
  antrean satu pesan dalam satu waktu per room.
- Lampiran: jalur native TIDAK punya input gambar/file — prompt hanya
  membawa catatan metadata lampiran (ikut Android v1.0.20).

### Akun & isolasi — VERDIK

- **SATU main window, tab per akun (v1.0.23).** Tiap akun punya SATU
  child webview yang menempel di main window (`Window::add_child` +
  `Webview::set_bounds`), masing-masing dengan `data_directory`
  SENDIRI (`<app-data>/profiles/<account-id>`). Hanya satu child
  webview yang terlihat dalam satu waktu; ganti tab = sembunyikan
  webview lama, tampilkan webview akun itu (show/hide). Login
  dilakukan DI DALAM webview tab itu. TIDAK ADA lagi WebviewWindow
  terpisah per akun (model v1.0.22 dihapus). Bar tab akun selalu
  terlihat di bawah topbar (seperti Android); area konten di bawah
  tab bar ditempeli webview akun yang aktif — posisi/ukuran webview
  dihitung ulang dari rect area DOM (`getBoundingClientRect`) tiap
  ganti tab dan tiap window di-resize (logis × scale factor →
  piksel fisik untuk `set_bounds`).
- Baca cookie memakai pola ldjx7: webview tab akun dipakai dulu;
  bila belum dibuka, dibuat child webview TERSEMBUNYI sementara
  dengan `data_directory` yang sama (`about:blank`), lalu
  `cookies_for_url` untuk `https://muse.ai/`, lalu ditutup lagi.
- **Verdik isolasi: TERIMPLEMENTASI mengikuti pola ldjx7 yang
  terbukti di kodenya, dan `data_directory` adalah API resmi Tauri 2
  untuk UserDataFolder WebView2 per webview. Isolasi penuh di Windows
  sungguhan BELUM teruji live dari build ini** (belum ada yang login
  2 akun bersamaan di PC Windows dan membuktikan sesi tidak bocor).
  Itu uji pertama yang harus dilakukan user (lihat "Cara mengetes").
  Jangan klaim isolasi terbukti sampai uji itu lolos.
- Maks 10 akun (sama seperti Android). Hapus akun = tutup child
  webview-nya + hapus folder profilnya (cookie ikut terhapus).
- Nama akun: manual (boleh diubah di Dashboard). Email tidak dibaca
  otomatis dari `accountscenter.meta.com` di MVP ini (ldjx7 bisa;
  di sini ditunda — nama manual sudah cukup).

### Cek update Windows

- Baca API rilis publik yang sama dengan Android. Pilih aset
  installer WINDOWS secara eksplisit berdasarkan ekstensi `.exe`
  (cerminkan filter `.apk` Android — aset `.apk` di rilis yang sama
  sengaja dilewati). Bila tidak ada `.exe` → fallback `html_url`.
- Cara MANUAL (unduh → buka installer) adalah default. Plugin
  updater Tauri TIDAK dipakai — update otomatis yang aman butuh
  signing; tanpa sertifikat, unduh + buka manual adalah cara yang
  jujur.
- Perbandingan versi per segmen angka (port `UpdateChecker` Android),
  cache hasil cek terakhir tidak dipakai di Windows MVP (cek manual
  selalu ke jaringan; cek otomatis saat buka aplikasi max 1x/24 jam
  belum diimplementasikan — lihat "Tidak masuk MVP").

## Build + rilis

Build lokal di VM ini TIDAK MUNGKIN (tidak ada Rust/cargo) — semua
build Windows HANYA di GitHub Actions runner `windows-latest`.

```bash
# Validasi lokal yang BISA dilakukan (tanpa Rust):
cd windows
npm ci
npm run build        # tsc + vite build — frontend saja
```

CI (`.github/workflows/build-windows.yml`): trigger push main
(`windows/**` + workflow itu sendiri) atau manual.
`npm ci` → `cargo test` (unit test protokol) → `npm run tauri build`
(NSIS) → installer dinamai ulang menjadi `MuseHub-<versi>-setup.exe`
→ upload artifact `MuseHub-windows-installer`.

Rilis gabungan (pola yang sama dengan Android — CI hanya mengunggah
artifact; rilis dibuat agen):

```bash
gh run download <run-id-android> -n MuseHub-apk -D /tmp/rel
gh run download <run-id-windows> -n MuseHub-windows-installer -D /tmp/rel
# verifikasi SHA-256 kedua file, lalu:
gh release create v1.0.23 /tmp/rel/app-release.apk /tmp/rel/MuseHub-1.0.23-setup.exe \
  --title "v1.0.23" --notes "..."
```

Nomor versi: `windows/src-tauri/tauri.conf.json` (`version`) +
`windows/package.json` (`version`) + `app/build.gradle.kts`
(`versionCode`/`versionName`) harus SAMA di setiap rilis.

## Batas yang jujur

1. **SmartScreen:** installer TIDAK ditandatangani (tanpa
   code-signing berbayar). Windows akan menampilkan peringatan
   SmartScreen saat pertama install ("Windows melindungi PC Anda" →
   klik "Info selengkapnya" → "Jalankan saja"). Ini batas yang
   diketahui dan dilaporkan apa adanya; jangan disembunyikan dari user.
2. **Isolasi akun:** terimplementasi mengikuti pola ldjx7, BELUM
   teruji live di Windows sungguhan (lihat "Verdik isolasi" di atas).
3. **Protokol native belum teruji live dari build Windows ini.**
   Kode adalah port dari implementasi Kotlin yang TERBUKTI live di
   Android (PoC 5 Des 23:12 WIB, siaran paralel 6 Des), tapi jalur
   Rust (`snow` + `tokio-tungstenite`) belum pernah kirim satu pesan
   pun sampai rilis ini. Uji live pertama (kirim "OK" dari 1 akun)
   adalah penentu — bila gagal, aplikasi tetap berguna lewat WebView
   (fallback permanen).
4. **API privat tanpa kontrak:** semua endpoint Muse (`/api/hatch/*`,
   `/v1/noise`, `/chat/*`, Server Action kuota) tidak berdokumen dan
   bisa berubah kapan saja; CVM bisa menutup jalur Noise sepenuhnya.
   Setiap kegagalan protokol bermuara ke WebView — WebView tidak
   pernah dihapus.
5. **Tanpa input gambar/file di jalur native** (metadata lampiran
   saja) — berlaku juga di Windows.
6. **Rate-limit:** tidak ada proxy per akun di MVP ini (Android juga
   tidak punya); pola trafik 10 akun dari satu IP bisa memicu
   pembatasan Meta. Mitigasi ldjx7 (proxy per akun, jeda antar akun)
   belum diimplementasikan.

## Tidak masuk MVP

- Plugin updater Tauri (butuh signing).
- Cek update otomatis 1x/24 jam + cache (baru cek manual di Setting).
- Deteksi nama/email otomatis dari `accountscenter.meta.com`.
- Notifikasi desktop (Windows toast) saat agen selesai menjawab.
- Upload lampiran (`/fs/write` chunked) + unduh media balasan
  (`fetch_media_as_data_url`) — balasan teks saja di MVP.
- Proxy per akun + jeda antar akun (anti-rate-limit ldjx7).
- Monitor RAM/CPU (ada di Android) — belum ada di Windows.
- Mode terang/gelap: ada toggle tema (tersimpan di setting).
- Diagnostik token / layar diagnostik native (ada di Android v1.0.5+).
- Auto-sleep sesi nganggur (ada di Android, default 30 mnt).
- Swipe-kiri untuk balas (gestur sentuh; di desktop diganti tombol
  "Balas" saat hover).

## Cara mengetes (di PC Windows)

1. Unduh `MuseHub-1.0.23-setup.exe` dari
   https://github.com/sansandyy162-stack/muse-hub/releases —
   bila SmartScreen muncul, klik "Info selengkapnya" → "Jalankan saja".
2. Install (current user, tanpa admin) → buka Muse Hub.
3. Dashboard → "+ Tambah akun" → login di TAB akun yang terbuka
   (muse.ai tampil di dalam main window, di bawah bar tab) → tekan
   "Cek login" (harus jadi badge hijau "Login").
4. **Uji isolasi + tab:** tambah akun ke-2, login dengan akun berbeda
   di tab-nya, lalu ganti-ganti tab akun 1 dan akun 2 — pastikan
   masing-masing tab menampilkan sesi akunnya sendiri (tidak
   tertukar) DAN tidak ada window baru yang muncul (hanya satu
   window Muse Hub). Resize window — webview tab harus mengikuti
   ukuran area (tidak menutupi bar tab).
5. Agent Hub → "+ Buat room" → pilih 2 anggota + peran → kirim pesan
   (coba `@all` dan `@Nama`) → tiap anggota menjawab paralel dengan
   jawaban streaming + "mengetik…".
6. Coba approval: minta agen melakukan sesuatu yang butuh izin —
   dialog approval harus muncul dan keputusan user diteruskan.
7. Setting → "Periksa sekarang" — harus menemukan rilis v1.0.23
   sebagai versi terbaru (atau update bila ada rilis lebih baru).
8. Bila jalur native gagal: pesan gagal tercatat di transkrip dan
   tab akun itu tetap bisa dipakai manual.

## v1.0.23 — satu window, tab per akun

- Model v1.0.22 (satu WebviewWindow terpisah per akun) DIHAPUS.
  Kini: satu main window; bar tab akun di bawah topbar; tiap akun
  satu child webview menempel di main window (`add_child` +
  `set_bounds`, `data_directory` sendiri per akun — isolasi
  dipertahankan); ganti tab = show/hide; login di dalam tab.
- Perintah baru: `open_account_tab` / `hide_account_webviews` /
  `layout_account_webview` (menggantikan `open_login` /
  `open_session` / `close_login`). Unit test Rust baru: folder
  profil + label terpisah per akun, konversi rect logis → fisik
  (scale factor, jepit aman).
- **Belum teruji live:** perilaku tab (show/hide, posisi webview
  saat resize, tidak ada window terpisah) hanya terbukti di CI
  (kompilasi + unit test logika) — aplikasi Windows belum pernah
  jalan di Windows sungguhan. Uji live di PC nyata adalah penentu.

## v1.0.24 — perbaikan bug updater + audit command

- Bug laporan user 9 Des 11:54 WIB (Settings v1.0.22): "Cek update gagal:
  invalid args `assetName`". Penyebab: Tauri 2 menerapkan camelCase pada
  argumen command top-level; command Rust `download_update(url, asset_name)`
  mengharapkan key `assetName`, tetapi `main.ts` mengirim `asset_name`
  (snake_case). Cek update-nya sendiri jalan (respons memakai field
  snake_case sesuai struct Rust) — gagal tepat di langkah unduh.
- Perbaikan: `main.ts` mengirim `{ url, assetName }`.
- Audit sistematis SEMUA 22 command vs 23 invoke di `main.ts`: hanya
  `download_update` yang salah. Argumen top-level multi-kata lain sudah
  camelCase (`displayName`); sisanya kata tunggal; field struct bersarang
  (SendMessageInput, DecideApprovalInput, MemberInput, Settings,
  WebviewRect) snake_case di kedua sisi, tanpa rename_all.
- Regression guard baru (CI, `.github/workflows/build-windows.yml`):
  `windows/scripts/check-tauri-args.py` (statis: bandingkan key invoke TS
  dengan parameter command Rust) + test Rust `arg_compat_tests` di
  `lib.rs` (deserialisasi JSON persis seperti frontend; JSON lama
  snake_case HARUS gagal — test negatif membuktikan guard menangkap bug
  lama). Guard dibuktikan gagal pada kode lama dan lolos pada kode baru.
- Catatan: updater di v1.0.22/v1.0.23 rusak — user HARUS unduh v1.0.24
  manual dari halaman rilis. Setelah install v1.0.24, Setting →
  "Periksa sekarang" jalan normal saat ada rilis lebih baru.

## v1.0.25 — Diagnostik Token di dashboard Windows

- Laporan user 9 Des 12:15 WIB (Windows): "token nya belum terbaca".
  Masalah yang SAMA belum pernah terpecahkan sejak Android v1.0.5
  (5 Des) — pembacaan token live tidak pernah berhasil, dan diagnostik
  Android tidak pernah dilaporkan user. Penyebab diduga bentuk respons
  `fetchSubscriptionAction` tidak cocok dengan parser, tapi TANPA BUKTI:
  kegagalan sebelumnya diam total (tidak ada logging Rust, tidak ada
  UI diagnostik di Windows).
- Yang ditambahkan (HANYA diagnostik — parser TIDAK diubah):
  `TokenDiagnostic { stage, reason, shape }` di `AccountStatus`
  (`protocol.rs`); `fetch_account_status` kini mengembalikan
  `Outcome::ok` berisi diagnostik untuk SEMUA kegagalan, dengan tahap
  yang dibedakan: `cookie` (cookie gagal dibaca, dari `refresh_quota`
  di `lib.rs`) | `auth` (auth_check gagal / sesi kedaluwarsa) |
  `post` (POST Server Action gagal: jaringan / HTTP) | `discovery`
  (ID action tidak ditemukan di bundle JS) | `parse` (respons diterima
  tapi `map_subscription_value` tidak mengenalinya). `post_sub_action`
  diganti `post_sub_action_raw` (kembalikan body mentah) supaya tahap
  `post` vs `parse` bisa dibedakan.
- `shape` = NAMA KEY JSON saja (top-level + key di dalam `usage` bila
  ada, maks 10 key per tingkat, maks 300 karakter) — nilai TIDAK PERNAH
  disalin, jadi cookie / auth_token / notary / isi body tidak mungkin
  bocor lewat diagnostik. Unit test membuktikan nilai (string, angka,
  epoch) tidak muncul di shape; respons tanpa `usage` dan `usage`
  tanpa key dikenal sama-sama menghasilkan alasan `parse` + key yang ada.
- Dashboard (`main.ts` `quotaBlock` + CSS `.diag`): bila token gagal
  dibaca, di bawah "Token: belum terbaca" tampil alasan spesifik +
  bentuk respons + petunjuk "Laporkan teks ini". Cara pakai: klik
  "Cek token" di kartu akun → baca alasan di bawah "Token: belum
  terbaca" → laporkan teks itu. Perbaikan parser menyusul SETELAH user
  melaporkan isi diagnostiknya.
- Android hanya bump versi (24→25, tanpa perubahan fungsional).
- **Belum teruji live:** diagnostik hanya terbukti di CI (unit test
  Rust + tsc + arg guard); tampilan + alasan di PC nyata baru terbukti
  saat user menekan "Cek token" setelah install v1.0.25.

## v1.0.26 — Retry POST 409 dengan ID action segar

- Laporan diagnostik user 9 Des 12:31 WIB (akun Elio, dari v1.0.25):
  "Diagnostik: POST fetchSubscriptionAction gagal (HTTP 409)".
  Penyebab terverifikasi dari kode: POST 1 memakai action ID cache
  (`40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63`) yang ditolak server di
  level routing action (diduga ID basi karena Muse redeploy); discovery
  ID segar TIDAK PERNAH dijalankan karena alur berhenti saat POST 1
  gagal — discovery hanya dijalankan bila POST sukses tapi parse gagal.
- Yang diperbaiki (`protocol.rs`):
  - Pada HTTP error 4xx dari POST 1 (minimal 409, semua 4xx),
    jalankan `discover_sub_action_id` dan coba ulang sekali dengan ID
    segar sebelum menyerah; cache ID diperbarui bila ID segar berbeda.
    Bila ID segar sama dengan yang lama atau discovery gagal, laporkan
    gagal dengan alasan yang membedakan kedua percobaan itu. 5xx dan
    gagal jaringan TIDAK di-retry (bukan masalah ID).
  - Body respons error server ditangkap ke diagnostik sebagai `shape`
    (dipotong maks 300 karakter, tag HTML dihilangkan, whitespace
    diratakan; body kosong → "body error kosong") — TANPA PERNAH
    menyalin nilai cookie / auth_token / notary. Frontend menampilkan
    shape tahap `post` dengan label "Isi error server" (bukan "Bentuk
    respons").
  - `post_sub_action_raw`, `discover_sub_action_id`, dan `auth_check`
    kini menerima parameter origin (produksi tetap `https://muse.ai`)
    supaya alurnya bisa diuji dengan server mock lokal.
- Verifikasi pola discovery terhadap bundle JS live TIDAK bisa
  dilakukan dari VM ini (muse.ai tidak terjangkau dari VM — curl
  HTTP 000, sementara google.com 200). Pola discovery sendiri adalah
  port persis dari ldjx7 (`extract_muse_sub_action_id_from_script`,
  jendela 220 karakter + hex 32–64 sesudah `createServerReference`)
  dan ID default-nya sama dengan yang dipakai ldjx7 — jadi polanya
  tidak diubah. Pembuktian retry dilakukan dengan test mock (di bawah),
  dan pembuktian live-nya menunggu user menekan "Cek token" di kartu
  Elio setelah install v1.0.26.
- Test baru (mock server HTTP lokal di `protocol.rs`, tanpa sesi live):
  POST 1 409 + discovery menemukan ID beda → retry dilakukan dan
  token terbaca (quota_detail terisi, cache ID diperbarui); ID segar
  juga 409 → diagnostik `post` menyebut "gagal dua kali" + potongan
  body error; discovery menemukan ID sama → tanpa POST ulang; HTTP 500
  → tanpa discovery dan tanpa POST ulang; test negatif — cookie yang
  dikirim mock-terima TIDAK PERNAH muncul di serialisasi status;
  aturan `error_body_snippet` (kosong, 300 karakter, strip HTML).
- Android hanya bump versi (25→26, tanpa perubahan fungsional).
- **Belum teruji live:** retry + diagnostik baru hanya terbukti di CI
  (test mock + tsc + arg guard); token Elio terbaca atau tidak baru
  terbukti saat user menekan "Cek token" setelah install v1.0.26.
  Bila retry dengan ID segar tetap 409, diagnostik baru akan
  menampilkan isi error server — itulah bukti berikutnya.

## v1.0.29 — Jalur Turbopack in-page untuk pembacaan token

- Laporan diagnostik user 9 Des 14:06 WIB (akun Elio, dari v1.0.28):
  "POST fetchSubscriptionAction gagal (HTTP 409); discovery gagal —
  GET / → HTTP 200, 160.1 KB; 112 path JS; 24 terunduh (1.0 MB),
  0 gagal; createServerReference 1x di 1 chunk; fetchSubscriptionAction
  0x; nama mirip Subscription: -; nama action: - | /settings → HTTP
  200, 150.0 KB; 112 path JS; CSR 1x di 1 chunk; fetchSubscriptionAction
  0x (batas 24 chunk / 8 MiB habis — sebagian chunk tidak dipindai)" +
  "Isi error server: Server Action unavailable." Pemicu langkah
  berikut di v1.0.28 TERPENUHI: pemindaian bundle mentok di anggaran
  (112 path, hanya 24 terpindai — action BISA SAJA ada di chunk yang
  tidak terpindai, jadi bukti "tidak ada" tidak konklusif) dan "nama
  action: -" meski ada 1x `createServerReference` (pola ekstraksi nama
  tidak cocok dengan format bundle saat ini). POST langsung ke
  `https://muse.ai/` dengan header `next-action` TERBUKTI mati.
- Yang dibangun (Windows saja — `protocol.rs`, `cookies.rs`,
  `lib.rs`, `main.ts`):
  - **Jalur in-page Turbopack** (port pola `session_manager.rs`
    ldjx7): token dibaca DARI DALAM tab WebView akun yang sudah
    login. `IN_PAGE_QUOTA_JS` (`protocol.rs`) memindai
    `globalThis.TURBOPACK` (bentuk array chunk + bentuk objek
    runtime; modul yang sudah dimuat + `tp.c` cache modul) untuk
    SEMUA nama action `createServerReference` (regex ketat + pemindaian
    longgar 400 karakter — menangkap kasus "nama action: -" di
    v1.0.28), mencatat ID + ID modul `fetchSubscriptionAction` bila
    ada, dan modul `preloadHatchSettingsData`. Bila ID belum ketemu,
    ia fetch script tag `/_next/static/` di DOM (force-cache,
    same-origin). Lalu ia memanggil aksi kuota dari konteks halaman:
    (a) fungsi modul langsung via `tp.i(modId)` — tanpa routing
    action ID sama sekali; (b) `preloadHatchSettingsData` via
    `tp.A(modId)`; (c) `callServer` dari cache modul (ID ditemukan
    atau ID default lama). Hasilnya dicari node langganannya
    (`findSubNode`, kedalaman maks 4) dan node itu DIPANGKAS ke
    whitelist key kuota saja sebelum menyeberang ke Rust — nilai di
    luar whitelist tidak pernah keluar dari halaman. Runtime ctx
    didapat lewat trik modul palsu ldjx7 (`push` modul
    `__musehub_init__` id 999999991 + entri run).
  - **Plumbing Tauri** (`cookies.rs`): `resolve_eval_webview`
    memakai webview tab akun yang sudah terbuka (bila URL-nya
    muse.ai), atau membuat child webview 1x1 tersembunyi berlabel
    `account-<id>` dengan `data_directory` akun itu (navigasi ke
    muse.ai) — webview ini TETAP menjadi webview tab akun, jadi saat
    user membuka tab, `show_account_tab` memakainya lagi. TIDAK
    membuka window baru. `eval_string` (oneshot +
    `eval_with_callback` + timeout, pola ldjx7) menjalankan probe
    kesiapan (`readyState === "complete"` + host muse.ai, maks 15
    dtk), kick-off `IN_PAGE_QUOTA_JS`, lalu poll hasil maks 15 dtk.
  - **Urutan fallback** (`refresh_quota`, `lib.rs`): POST dulu
    (murah + cepat; bila Muse memulihkan action-nya, langsung
    bekerja), lalu jalur in-page bila POST gagal. Jalur POST +
    discovery dipertahankan sebagai percobaan pertama, bukan dihapus.
    Bila kedua jalur gagal, satu diagnostik tahap "inpage"
    menggabungkan kedua alasan ("POST gagal (...); jalur in-page juga
    gagal: ...") + rincian in-page (nama action, bentuk hasil).
    Frontend menampilkan label "Rincian in-page" untuk tahap itu.
  - **Anggaran discovery naik 24 → 48 chunk** (total unduhan tetap
    maks 8 MiB) sebagai pelengkap murah — bukan pengganti jalur
    in-page. Teks batas di laporan discovery kini memakai konstanta
    (tidak lagi hardcode "24 chunk / 8 MiB").
  - **Cek senyap dashboard paralel** (`main.ts`): `Promise.all`
    untuk cek login + token semua akun — jalur in-page bisa menunggu
    muat halaman belasan detik per akun bila tab belum terbuka.
- Keamanan: payload JS TIDAK PERNAH membaca cookie / localStorage /
  token (test negatif di Rust + Node); node yang menyeberang ke Rust
  hanya berisi key kuota whitelist; `map_subscription_value` di Rust
  hanya membaca key yang dikenal; diagnostik hanya nama action +
  bentuk struktur (nama key) + alasan.
- Test: 33 test protokol Rust lolos lokal (mock crate, tanpa Tauri)
  termasuk 7 test in-page baru (parse hasil ok/lapis ganda/tahap
  gagal/JSON rusak/nilai sensitif tidak bocor/marker payload);
  `scripts/test-in-page-quota.mjs` (Node, mock Turbopack — 9 skenario:
  via fungsi modul, via callServer, via fetch script tag,
  no_turbopack, no_action, call_failed, no_quota_node, wrong_host,
  tanpa akses cookie) lolos; langkah Node baru di CI Windows;
  `tsc + vite build` lolos; `check-tauri-args.py` OK (tidak ada
  command baru — fallback menumpang di `refresh_quota`).
- Android hanya bump versi (28→29, tanpa perubahan fungsional).
- **Belum teruji live:** evaluasi JS di tab sungguhan TIDAK BISA
  dibuktikan dari VM ini (tanpa runtime Windows/WebView2, muse.ai
  tidak terjangkau). Yang terbukti baru: logika JS di mock Node +
  parse Rust + build/CI. Token Elio terbaca atau tidak baru terbukti
  saat user menekan "Cek token" setelah install v1.0.29 — atau
  diagnostik in-page barunya yang dilaporkan.

## v1.0.28 — Enumerasi semua nama action + discovery halaman /settings

- Laporan diagnostik user 9 Des 13:41 WIB (akun Elio, dari v1.0.27):
  "POST fetchSubscriptionAction gagal (HTTP 409); discovery gagal —
  GET / → HTTP 200, 176.1 KB; 24 path JS; 24 terunduh (1.0 MB),
  0 gagal; createServerReference 1x di 1 chunk; fetchSubscriptionAction
  0x; nama mirip Subscription: -" + "Isi error server: Server Action
  unavailable." Discovery BEKERJA secara mekanis, tapi di seluruh
  1,0 MB chunk homepage hanya ada SATU `createServerReference` dan NOL
  `fetchSubscriptionAction`, tanpa nama mirip Subscription. Kesimpulan:
  action `fetchSubscriptionAction` BENAR-BENAR TIDAK ADA di chunk
  homepage. Dua pertanyaan yang belum terjawab: (1) action yang 1x itu
  sebenarnya apa; (2) apakah action langganan hidup di chunk halaman
  lain.
- Yang diperbaiki (`protocol.rs`, Windows saja):
  - Enumerasi SEMUA nama action: `extract_all_action_names` memungut
    semua string berpetik berakhiran "Action" di dekat tiap
    `createServerReference` (maks 8, nama saja — ID hex tidak mungkin
    lolos filter, "Action" mengandung huruf non-hex). `DiscoveryReport`
    kini membawa `all_action_names` (gabungan semua halaman);
    `summary()` menambahkan "; nama action: ..." dan `failure_reason()`
    menambahkan "; semua nama action: ..." bila action tidak ditemukan.
    Ini menjawab pertanyaan (1) langsung dari diagnostik.
  - Discovery multi-halaman: bila homepage tidak menghasilkan ID,
    discovery kini memindai juga `/settings` dengan pola yang sama
    (GET halaman → path `/_next/static/*.js` → unduh + pindai chunk).
    `/settings` dipilih dengan nalar, bukan tebakan: ldjx7 memakai
    regex `^/(settings|profile|account)\b` untuk halaman muse.ai, dan
    fungsi `preloadHatchSettingsData`-nya menunjukkan data pengaturan
    (termasuk langganan) dimuat dari halaman pengaturan — halaman yang
    menampilkan kuota. `/profile`, `/account`, dan `/settings/billing`
    TIDAK dipindai (tidak ada bukti keduanya menampilkan kuota / route
    itu ada). Chunk yang sama di dua halaman hanya diunduh sekali
    (dedup per path); anggaran 24 chunk / 8 MiB berlaku TOTAL untuk
    semua halaman. Bila ID ditemukan di chunk settings, ID itu dipakai
    untuk POST + retry seperti biasa (alur `fetch_account_status` dan
    `retry_post_after_http_error` tidak berubah — keduanya memanggil
    `discover_sub_action_id` yang sama). Laporan mencatat per halaman:
    status GET, ukuran HTML, jumlah path JS, CSR, dan kemunculan
    `fetchSubscriptionAction` (baris "/settings → HTTP ...").
  - Homepage 404/500 tidak lagi menghentikan discovery — halaman
    pengaturan tetap dicoba (dulu `return` langsung). GET / gagal
    jaringan tetap menghentikan (host yang sama, tidak ada gunanya).
- Jalur Turbopack in-page (ldjx7 baru: pindai `globalThis.TURBOPACK` +
  `callServer` di dalam halaman) TIDAK diimplementasikan di v1.0.28:
  round-trip-nya (Tauri `eval` ke tab akun + hasil kembali via IPC)
  tidak bisa dibuktikan dari VM ini — muse.ai tidak terjangkau
  (curl HTTP 000), tidak ada runtime Windows/WebView2 di sini, dan CI
  hanya menjalankan unit test + build. Mengirim plumbing JS-eval yang
  belum terbukti ke tab login user lebih berisiko daripada manfaatnya.
  Tetap langkah berikut, terdokumentasi di sini: bila diagnostik
  v1.0.28 menunjukkan action memang tidak ada di chunk homepage DAN
  settings (nama action terenumerasi, tidak ada yang terkait kuota),
  barulah jalur in-page dibangun + diuji live oleh user.
- Test baru (mock server HTTP lokal di `protocol.rs`, tanpa sesi live):
  enumerasi melaporkan semua nama action (unik, tanpa ID hex);
  discovery menemukan ID di chunk /settings bila homepage hanya punya
  1x CSR lain → retry 409 berhasil dan token terbaca end-to-end
  (POST basi + POST segar, `settings_gets == 1`); bila ID tidak ada di
  mana pun, diagnostik menyebut semua nama action dari kedua halaman +
  baris "/settings → HTTP 200", tanpa ID hex / cookie yang bocor;
  /settings 404 tetap dicatat di laporan. Semua test protokol lolos
  di CI Windows (`cargo test`); test lokal di VM ini tidak mungkin
  (tidak ada Rust/cargo — sama seperti rilis sebelumnya).
- Android hanya bump versi (27→28, tanpa perubahan fungsional).
- **Belum teruji live:** discovery /settings + enumerasi nama action
  hanya terbukti di CI (test mock + tsc + arg guard); token Elio
  terbaca atau tidak baru terbukti saat user menekan "Cek token"
  setelah install v1.0.28. Bila masih gagal, diagnostik barunya akan
  menunjukkan nama action yang 1x di homepage itu apa, apakah ada
  aksi kuota bernama lain, dan apa isi chunk /settings — dan itulah
  bukti untuk langkah berikut (jalur WebView/Turbopack).

## v1.0.27 — Diagnostik discovery rinci + periksa semua kemunculan action

- Laporan diagnostik user 9 Des 12:56 WIB (akun Elio, dari v1.0.26):
  "POST fetchSubscriptionAction gagal (HTTP 409); pencarian ID action
  segar di bundle JS tidak menemukan ID (discovery gagal)" + "Isi error
  server: Server Action unavailable." Jadi server menolak di level
  action (bukan parse): action itu tampaknya sudah tidak ada / diganti
  nama / format pemanggilannya berubah, ATAU pola pencarian discovery
  sudah basi. Discovery v1.0.26 tidak memberi alasan apa pun bila
  gagal — hanya None — sehingga tidak bisa dibedakan homepage gagal
  vs 0 path JS vs 0 `createServerReference` vs nama action tidak ada.
- Yang diperbaiki (`protocol.rs`, Windows saja):
  - `discover_sub_action_id` kini mengembalikan `(Option<String>,
    DiscoveryReport)`: status GET / (jaringan vs HTTP), ukuran HTML,
    jumlah path `/_next/static/*.js` + 2 contoh path, jumlah chunk
    terunduh / gagal / total byte, jumlah `createServerReference` +
    di berapa chunk, jumlah kemunculan `fetchSubscriptionAction`, dan
    nama action yang mengandung "Subscription" di dekat
    `createServerReference` (nama saja, maks 8 — petunjuk bila action
    diganti nama). `DiscoveryReport::failure_reason()` membedakan tiap
    tahap gagal; `summary()` satu baris ringkas untuk dashboard.
    Diagnostik stage `discovery` memakai alasan itu + laporan sebagai
    `shape` (frontend: label "Rincian discovery"); di jalur retry 409,
    laporan discovery ditambahkan ke alasan stage `post` (shape tetap
    potongan isi error server). TANPA PERNAH menyalin nilai cookie /
    auth_token / notary / isi body / isi JS — laporan hanya hitungan,
    status, contoh path, dan nama action.
  - `extract_sub_action_id_from_script` kini memeriksa SEMUA kemunculan
    `fetchSubscriptionAction` (dulu hanya yang pertama — bila
    kemunculan pertama tidak punya ID di jendelanya tapi kemunculan
    lain punya, ID terlewat). Jendela 220 karakter + hex 32–64 sesudah
    `createServerReference` tetap sama (pola ldjx7).
  - Batas chunk naik 12 → 24 dengan total unduhan maks 8 MiB.
    Homepage non-sukses (404/500) tidak lagi dipindai untuk chunk —
    halaman error Next.js pun bisa memuat tag `/_next/static/` yang
    menyesatkan (bug ini ketahuan dari test mock: homepage 404 sempat
    "menemukan" ID dari HTML error-nya).
- Penyelidikan jalur alternatif (tidak ada yang ditebak):
  - ldjx7 Rust (`protocol_muse.rs`): pola discovery + POST-nya IDENTIK
    dengan kita (kemunculan pertama, jendela 220, batas 12 chunk, ID
    default sama, header/body/endpoint POST sama) — tidak ada pola /
    nama action / format POST yang lebih baru di sana.
  - ldjx7 yang lebih baru (`session_manager.rs`): pemindaian IN-PAGE
    lewat `globalThis.TURBOPACK` — pindai sumber fungsi modul yang
    sudah dimuat, ekstrak ID dengan regex
    `createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)`,
    lalu panggil action langsung di dalam halaman (fungsi modul via
    `tp.i(modId)` atau `callServer(aid, [{includeAgreement:true}])`);
    fallback-nya fetch script src dari halaman lalu regex-match. Jalur
    ini melewati soal routing POST sepenuhnya (panggilan terjadi di
    runtime halaman sendiri, cookie same-origin otomatis).
  - Jalur WebView in-page itu TIDAK diimplementasikan di v1.0.27:
    round-trip-nya (Tauri `eval` ke tab akun + hasil kembali via IPC)
    tidak bisa dibuktikan dari VM ini — muse.ai tidak terjangkau,
    tidak ada runtime Windows/WebView2 di sini, dan CI hanya
    menjalankan unit test + build. Mengirim plumbing JS-eval yang
    belum terbukti ke tab login user lebih berisiko daripada
    manfaatnya. Yang dikirim adalah diagnostik yang bisa membuktikan
    di mana tepatnya discovery gagal; bila laporan barunya menunjukkan
    nama action memang tidak ada di bundle, langkah berikut adalah
    jalur WebView/Turbopack di atas, dibangun + diuji live oleh user.
  - Format POST (header `next-action`, body
    `[{"includeAgreement":true}]`, endpoint `/`): sama persis dengan
    ldjx7, tidak ada bukti perubahan — 409 "Server Action unavailable"
    menunjuk ID/routing action, bukan format.
- Test baru (mock server HTTP lokal di `protocol.rs`, tanpa sesi live):
  homepage 404 → alasan menyebut HTTP 404; 0 path JS → "0 path";
  0 `createServerReference` → disebut; nama action tidak ada →
  "tidak muncul" + nama mirip `fetchUserSubscriptionAction` dilaporkan
  (nama saja, ID hex tidak bocor); ID di kemunculan kedua ditemukan
  (regresi perbaikan kemunculan-pertama); ID di chunk ke-15 ditemukan
  (regresi batas 12); `failure_reason` membedakan tiap tahap;
  test negatif — cookie yang dikirim mock-terima TIDAK PERNAH muncul
  di serialisasi status/laporan. Semua 22 test protokol lolos lokal
  (crate tiruan tanpa Tauri — VM ini tidak punya lib GTK untuk
  kompilasi Tauri Linux); test penuh tetap berjalan di CI Windows.
- Android hanya bump versi (26→27, tanpa perubahan fungsional).
- **Belum teruji live:** diagnostik discovery baru hanya terbukti di
  CI (test mock + tsc + arg guard); token Elio terbaca atau tidak baru
  terbukti saat user menekan "Cek token" setelah install v1.0.27.
  Bila masih gagal, diagnostik barunya akan menunjukkan tepat di mana
  — mis. "0 createServerReference" (bundle tidak memakai pola itu
  lagi) atau "nama mirip Subscription: ..." (action diganti nama) —
  dan itulah bukti untuk langkah berikut (jalur WebView/Turbopack).
