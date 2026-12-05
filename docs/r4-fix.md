# R4 — Perbaikan 2 utang tes live (v1.0.8 → v1.0.9, tanpa bump versi)

Worker R4. Version TIDAK di-bump (tetap 1.0.8; v1.0.9 di R5).
Alur WebView / Dashboard / Chat tidak diubah.

## Kesimpulan utama — KURSI TETAP, bukan bug pemetaan

Verifikasi 6 Des 00:43 WIB (screenshot Monitor user:
Myong↔acc_dhy, Dhy↔acc_elio, Elio↔acc_myon):

- `AccountRegistry` punya **10 slot TETAP** (`acc_dhy` / `acc_elio` /
  `acc_myon` / `acc_04` … `acc_10`). Tiga nama pertama adalah **label
  lama dari versi dulu** supaya sesi lama tidak hilang.
- `AccountStore.addAccount()` memakai **slot kosong pertama**, jadi
  urutan tambah akun user menentukan kursi: Myong dulu → `acc_dhy`,
  Dhy kedua → `acc_elio`, Elio ketiga → `acc_myon`.
- Nama tampil sudah **BENAR** (displayName dari sesi Muse yang login
  di kursi itu); sesi/cookie tiap akun tetap milik akun itu, hanya
  tersimpan di folder kursi tersebut.
- **JANGAN PERNAH** "memperbaiki" dengan memindah sesi antar kursi,
  me-rename, atau memigrasi slotId — itu merusak login.
- Perbaikan untuk isu ini bersifat **TAMPILAN saja**: suffix slot
  mentah tidak pernah tampil sebagai identitas; kursi disebut
  label netral **"Slot N"** (nomor urut kursi dari registry);
  identitas = nama tampil live (`detectedName`) + avatar.

## A — Gateway lease + diagnostik WS yang menyesatkan

Bukti live v1.0.8 (2 run): percobaan gateway lease **tidak pernah**
berhasil, percobaan URL default **selalu** berhasil.

### A.1 Diagnostik meneruskan exception asli

- `OkHttpNoiseSocketFactory.open()` kini membangun **client per
  percobaan** dengan `connectTimeout = timeoutMs` percobaan itu
  (sebelumnya connectTimeout dikunci 12 dtk di `defaultWsClient()`,
  jadi angka 24 dtk percobaan 2 M5 tidak berlaku untuk TCP/TLS).
- `OkHttpNoiseSocket.onFailure` kini menyimpan **penyebab asli**
  (`UnknownHostException` / `SocketTimeoutException` /
  `SSLHandshakeException` / `IOException "Expected HTTP 101 …"`),
  bukan wrapper generik `"WebSocket Noise gagal"`. `open()` melempar
  penyebab itu (atau pesan timeout murni bila tidak ada onFailure).
- `MuseNoiseClient` mencatat kelas + pesan penyebab itu (sudah
  diredaksi via `DiagnosticRedaction`) di `NoiseAttemptTrace.failure`
  — laporan live kini bisa membedakan DNS gagal / TCP timeout /
  TLS-SNI gagal / penolakan HTTP upgrade. Tidak ada URL/token/cookie
  di jejak (pesan penyebab OkHttp tidak mengandungnya; redaksi tetap
  jalan sebagai pengaman).

### A.2 `actualHost` — sumber salah baca "host SAMA"

- `NoiseAttemptTrace` tambah field **`actualHost`**: host yang
  BENAR-BENAR didial percobaan itu (host URL default untuk percobaan
  default; host gateway lease untuk percobaan lease — bila gateway
  tidak valid, resolver jatuh ke URL default sehingga actualHost =
  host default). `describe()` kini menampilkan `actualHost`, bukan
  `gatewayHost`.
- Sebelum R4, `describe()` menampilkan `gatewayHost` (host lease)
  untuk SEMUA percobaan — termasuk percobaan default — sehingga
  laporan live v1.0.8 salah baca "host SAMA".
- `NativeDiagnosticRunner.attemptTracesDetail()`: perbandingan
  host/vmId vs baseline langkah 2–3 kini **hanya untuk percobaan
  lease**. Percobaan default diberi catatan "(URL default, bukan
  gateway lease langkah 2–3)" — membandingkan host default dengan
  host lease memang bukan temuan.
- Ringkasan diagnostik (`DiagnosticReport.toRedactedSummary()`)
  memakai label kursi netral (`AccountRegistry.slotLabel`), bukan
  slotId mentah.

### A.3 Urutan percobaan dibalik: default dulu

- Rencana baru: **`[default, lease]`**, atau **`[default]`** saja bila
  host lease == host default. Kind `"lease-retry"` dihapus.
- Timeout lease sebagai fallback terakhir: **5 dtk**
  (`LEASE_FALLBACK_TIMEOUT_MS`), bukan 24 dtk.
- Efek: memangkas ~36 dtk latensi koneksi per pesan (12 dtk lease +
  24 dtk lease-retry sebelum default dicoba di aturan M5 lama).

### A.4 Kredensial sekali per koneksi

- `connectNoiseDetailed()` memanggil `getCreds(false)` **SEKALI**
  dan memakai kredensial yang sama untuk semua percobaan. Sebelumnya
  tiap percobaan memanggil wake + lease + token penuh.
- Refresh hanya bila **terbukti basi**: kegagalan open WS yang
  menunjukkan penolakan upgrade HTTP **401/403**
  (`looksLikeAuthFailure`, murni, bisa di-test) → refresh sekali,
  ulangi percobaan yang sama. DNS gagal / TCP timeout / TLS gagal
  TIDAK memicu refresh.

## B — Nama tampil + label kursi

### B.1 Sumber kebenaran tunggal: `detectedName`

Keputusan R4: **nama terdeteksi dari sesi MENANG bila ada**.
Prioritas `AccountStore.displayName()` (logika murni di
`resolveDisplayName()`, bisa di-unit-test JVM):

```
terdeteksi dari sesi > nama manual (nickname) > nama tersimpan > "Mendeteksi…"
```

- Nama yang diketik user (dialog tambah akun / rename) hanya
  **nickname sekunder**: tampil hanya bila nama sesi belum
  terdeteksi, tidak pernah menutupi nama sesi.
- `AccountStore.sessionName(slotId, detectedName)` memberi pemanggil
  "nama sesi sebenarnya" ("" bila belum terdeteksi);
  `AccountStore.nickname(slotId)` memberi nama manual bila ada.
- Bila `sessionExpired = true`, nama terdeteksi DIABAIKAN (basi).

### B.2 Satu helper untuk semua pemanggil

- `DashboardData.loadLightAccounts()` kini membaca `detectedName`
  (+ `sessionExpired`) dari `DashboardStore.getAccountInfo` — satu
  file JSON kecil per slot, tanpa token/bitmap — dan memakai
  `AccountStore.displayName()` yang sama dengan
  `loadDashboardAccounts()`. Sebelumnya tab bar memakai nama
  tersimpan saja.
- `ProcessMonitor.snapshot()` memakai helper yang sama (nama +
  `sessionExpired`) untuk tiap baris akun.
- `NotifyBridge.displayNameFor()` memakai `AccountStore.displayName()`
  yang sama. **Map hardcode slot→nama dihapus**
  (`acc_dhy → "Dhy"` dst. — map itu menebak identitas dari suffix
  kursi). Bila belum ada nama apa pun, judul notifikasi memakai
  label kursi netral ("Slot N"), bukan suffix mentah.

### B.3 UI rename / "Ikuti nama akun Muse" — TIDAK dihidupkan, KDoc diperbaiki

Temuan saat mengerjakan: **tidak ada UI-nya**.

- `renameAccount()` hanya dipanggil dari alur tambah akun
  (MainActivity). Klaim KDoc lama "long-press kartu" salah — tidak
  ada pemanggil UI long-press di mana pun.
- `setAutoName()` **belum punya pemanggil UI sama sekali** — tidak ada
  switch "Ikuti nama akun Muse" di aplikasi.
- Menghidupkannya butuh dialog rename + switch di `DashboardScreen`
  dan plumbing callback baru di `MainActivity` — di luar file yang
  boleh disentuh R4. Maka diambil opsi kedua dari tugas: **KDoc
  diperbaiki** (menyatakan keadaan sebenarnya) dan keduanya tetap
  dipertahankan sebagai API store. Follow-up tercatat di bawah.

### B.4 Identitas basi dibersihkan

- `AccountStore.clearStaleIdentity(context, slotId)`: kosongkan
  `detectedName` + hapus avatar (best-effort).
- `loadDashboardAccounts()` memanggilnya saat `sessionExpired`
  true (pembersihan malas, di thread latar). Setelah dibersihkan,
  nama jatuh ke nickname / "Mendeteksi…" dan avatar kembali ke
  huruf awal.
- Hook live yang berwenang (`MuseAccountBridge.onSessionStatus`)
  berada di luar file yang boleh disentuh R4 — follow-up di bawah.

### B.5 Label kursi "Slot N" (tampilan saja)

- `AccountRegistry.slotLabel(slotId)` — "Slot N", 1-based, nomor
  urut kursi dari registry; slot tak dikenal → id mentahnya (jejak
  debug, bukan label tampil).
- Dipakai di: layar Monitor (subtitle baris proses — proses mentah
  `:acc_*` tidak tampil), ringkasan diagnostik Native PoC,
  judul notifikasi (fallback), `AccountStore.slotLabel()`.
- Catatan: `ui.relay.RoomDisplay` (R3) punya label "Slot N" sendiri
  yang relatif terhadap urutan anggota room, bukan registry —
  keduanya sengaja beda ranah; R3 tidak disentuh.

### B.6 Alur tambah akun

- Dialog tambah akun (`DashboardScreen.AddAccountDialog`): label
  field nama menjadi **"Nama label (opsional)"** + penjelasan
  "Nama akun mengikuti nama sesi Muse setelah login — yang diketik
  di sini hanya label sementara."
- **Verifikasi pasca-login (email sesi vs email tersimpan) BELUM
  bisa dibuat**: tidak ada sumber email terdeteksi — `TokenJs` /
  `MuseAccountBridge` / `DashboardStore.AccountInfo` tidak menangkap
  email sesi (hanya `detectedName` dari `document.title`).
  Follow-up: tambah penangkapan email sesi dulu (butuh sentuhan
  `TokenJs`/`MuseAccountBridge`, di luar file R4), baru bandingkan
  dengan `AccountStore.getEmail()` dan beri peringatan bila berbeda.

## File diubah

| File | Perubahan |
|---|---|
| `core/native/MuseNoiseConnection.kt` | Client per percobaan (connectTimeout = timeout percobaan); `openFailure()` meneruskan penyebab asli |
| `core/native/MuseNoiseClient.kt` | `NoiseAttemptTrace.actualHost` + `describe()`; rencana `[default, lease]`; `LEASE_FALLBACK_TIMEOUT_MS` 5 dtk; kredensial sekali + refresh hanya 401/403 (`looksLikeAuthFailure`) |
| `core/native/NativeDiagnosticRunner.kt` | Ringkasan pakai `slotLabel`; perbandingan host/vmId hanya untuk percobaan lease |
| `core/AccountRegistry.kt` | `slotLabel()` |
| `core/AccountStore.kt` | Prioritas nama terdeteksi-menang (`resolveDisplayName` murni); `sessionName()`; `nickname()`; `slotLabel()`; `clearStaleIdentity()`; KDoc rename/setAutoName diperbaiki |
| `core/NotifyBridge.kt` | `displayNameFor()` via `AccountStore`; map hardcode dihapus |
| `core/ProcessMonitor.kt` | `ProcInfo.slotLabel`; nama via helper bersama (+ detectedName) |
| `ui/dashboard/DashboardData.kt` | `loadLightAccounts` pakai detectedName; `loadDashboardAccounts` pakai `sessionExpired` + pembersihan identitas basi |
| `ui/dashboard/DashboardScreen.kt` | Dialog tambah akun: "Nama label (opsional)" + penjelasan |
| `ui/monitor/MonitorScreen.kt` | Subtitle baris: "Slot N · PID …" (bukan `:acc_*`) |
| `core/native/MuseNoiseStep5FixTest.kt` | Test diperbarui ke urutan baru + `actualHost` + kelas exception asli + sekali fetch kredensial |
| `core/R4DisplayNameTest.kt` | Test baru: prioritas nama, sesi kedaluwarsa, `slotLabel` |
| `docs/r4-fix.md` | Dokumen ini |

## Test + CI

- Unit test JVM baru/diubah: `MuseNoiseStep5FixTest`
  (default-berhasil-sekali-coba, default-gagal→lease-berhasil,
  host-lease==default, semua-gagal, `looksLikeAuthFailure`,
  `describe()` pakai `actualHost`) dan `R4DisplayNameTest`
  (prioritas nama, sesi kedaluwarsa, `slotLabel`).
- CI: GitHub Actions, run **47551695522** — `testDebugUnitTest` +
  `assembleRelease` **HIJAU** (job `build` success; kedua step
  `BUILD SUCCESSFUL`). Catatan: run pertama R4 (47550955079) sempat
  MERAH karena 2 test lama yang assert urutan M5 belum diperbarui
  (`MuseNoiseIntegrationTest.connect_retriesSameLeaseGatewayBeforeDefault`,
  `NativeDiagnosticTest.runner_happyPath_allStepsOk_summaryRedacted`) —
  keduanya diperbarui ke aturan R4 di commit f2029b1, run kedua hijau.

## Follow-up (di luar lingkup / file R4)

1. **Dialog rename + switch "Ikuti nama akun Muse"**: butuh
   plumbing callback di `MainActivity` + dialog di `DashboardScreen`
   (long-press kartu → dialog rename + switch auto-nama).
2. **Hook live pembersihan identitas basi**:
   `MuseAccountBridge.onSessionStatus(expired=true)` sebaiknya
   langsung memanggil `AccountStore.clearStaleIdentity()` supaya
   tidak menunggu dashboard dimuat.
3. **Verifikasi email pasca-login**: tambah penangkapan email sesi
   (`TokenJs`/`MuseAccountBridge` + field di `AccountInfo`), lalu
   bandingkan dengan `AccountStore.getEmail()` dan beri peringatan
   bila berbeda.
4. **Tes live di HP** (butuh user): Native PoC satu akun — langkah 4
   kini menampilkan percobaan 1 = URL default; bila default gagal,
   jejak menampilkan kelas asli (mis. `UnknownHostException` untuk
   DNS, `SocketTimeoutException` untuk TCP timeout). Monitor: nama
   tampil = nama sesi, subtitle baris = "Slot N · PID …".
