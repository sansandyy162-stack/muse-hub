# M4 — Layar Diagnostik "Native PoC" (PoC Protokol Native)

Milestone terakhir PoC relay native antar akun Muse Hub: layar di
aplikasi yang menjalankan M1–M3 untuk SATU akun dan menampilkan
hasil langkah demi langkah, supaya user bisa tes live di HP-nya.

Status: **SELESAI — kode + unit test hermetic + CI hijau** (run
47527797670). APK uji **v1.0.7** dirilis untuk tes live
(49.015.872 byte, SHA-256
`6c8208520c5e4a99c295665261c9d792918b4b8418f0c4e5a87b25dab7ae6168`,
[rilis v1.0.7](https://github.com/sansandyy162-stack/muse-hub/releases/tag/v1.0.7),
aset `app-release.apk`). Tidak ada perubahan pada alur WebView /
Dashboard / Chat — M4 hanya menambah satu rute + satu entri drawer.

> Acuan: `M2-auth.md` §"Yang BUTUH tes live di HP" (7 titik) +
> `M3-chat.md` §"Yang BUTUH tes live di HP" (10 titik) — keduanya
> digabung di bawah menjadi 17 titik uji live.

## Yang dibuat

### Implementasi — `app/src/main/java/com/masdien/musehub/core/native/`

| File | Isi |
|---|---|
| `DiagnosticRedaction.kt` | Redaksi tampil: `maskToken` (•••• + 4 karakter terakhir + panjang), `maskWsUrl` (host saja), `maskCookieHeader` (nama cookie saja), `truncateReply`, `formatDuration`. Murni, tanpa I/O. |
| `AccountCookieReader.kt` | Baca header cookie akun dari file `app_webview_<slotId>/Default/Cookies` (SQLite, read-only) — pola yang sama dengan `SessionProbe.hasCookies`. Fallback bila DB terkunci proses akun (WAL): salin Cookies + Cookies-wal/journal ke cache lalu baca salinannya. Cookie kedaluwarsa dilewati (epoch Chromium). `buildCookieHeader` + `copyCookiesDbFiles` murni/dapat diuji; baca SQL di balik interface `CookieDbOpener` (fake di test — SQLite Android hanya stub di JVM). |
| `NativeDiagnosticRunner.kt` | Model langkah (`DiagnosticStepId` 0–6, `DiagnosticStepStatus`, `DiagnosticStepResult`, `PendingApprovalInfo`, `DiagnosticReport` + `toRedactedSummary()`) + runner: `runAll()` (langkah 0–5, +6 bila approval muncul) dan `resumeAfterApproval()` (hanya dipanggil dari ketukan eksplisit user). Langkah gagal → sisanya SKIPPED, bukan hang/crash. |

### Instrumentasi minimal di M1–M3 (tanpa perubahan perilaku)

| File | Tambahan |
|---|---|
| `MuseAuthClient.kt` | `MuseAuthListener` (wake / lease attempt / token / notary + durasi) sebagai `var listener` (null = tidak ada pengamatan) + `isCredsCached()` (apakah kredensial masih di cache 240 dtk). Semua test M2 lama tidak tersentuh. |
| `MuseNoiseClient.kt` | `NoiseConnectResult` (koneksi + percobaan ke-berapa + host gateway) via `connectNoiseDetailed()`; `StreamReplyResult` (outcome + info koneksi + `skippedDecodeCount` + `finishNote` + `connectDurationMs`) via `sendAndStreamReplyDetailed()` / `resolveApprovalAndResumeDetailed()`; `connectNoise()` / `sendAndStreamReply()` / `resolveApprovalAndResume()` lama kini mendelegasikan ke varian detailed (perilaku sama — semua test M3 lama tetap memakai API lama). |
| `MuseReplyStreamer.kt` | `finishNote`: "message_done → agent.status idle" / "message_done → settle +2 dtk" / varian akhir-loop — membedakan DUA jalur penyelesaian yang ditanyakan M3 titik 5. |

### UI — `app/src/main/java/com/masdien/musehub/ui/diagnostic/NativeDiagnosticScreen.kt`

- Rute baru `Routes.NATIVE_POC = "native_poc"`, entri drawer
  "Native PoC (diagnostik)" di dekat Monitor (ikon Science),
  label jelas "Layar diagnostik — eksperimental".
- Pilih 1 akun (radio list dari `AccountStore` via daftar
  dashboard; default akun pertama yang login). Checkbox "Lewati
  cache 240 dtk (fetch kredensial baru)" untuk titik uji cache.
- Tombol "Jalankan tes" → langkah berjalan berurutan di
  `Dispatchers.IO`; tiap kartu langkah menampilkan status
  (Berjalan…/OK/NeedsAuth/NeedsApproval/FallbackWebView/Dilewati)
  + durasi + detail + badge "dari cache" bila berlaku.
- Kartu approval (bila muncul): ringkasan + opsi + teks sejauh
  ini + tombol **"Izinkan sekali"** — keputusan `allow_once`
  HANYA dikirim setelah ketukan ini; menutup layar = tidak ada
  keputusan. Tidak ada auto-decide di mana pun.
- Bila ada langkah NeedsAuth: tombol "Buka akun di WebView untuk
  login" (membuka `ChatActivity` akun itu).
- Tombol "Salin ringkasan diagnostik" (clipboard + toast) —
  ringkasan sudah diredaksi (lihat bawah).

### Kenapa cookie dibaca dari file (jebakan utama M4)

Layar jalan di proses UTAMA, tapi cookie Muse tiap akun ada di
data dir WebView proses `:acc_*` — `CookieManager` proses utama
TIDAK melihat cookie akun. `AccountCookieReader` membaca file
`app_webview_<slotId>/Default/Cookies` read-only (pola
`SessionProbe.hasCookies`). Verifikasi dari kode: `AccountStore`
(`deleteAccountData`) dan `SessionProbe` sama-sama memakai path
`app_webview_<slotId>`; `ChatActivity` memakai
`setDataDirectorySuffix(slotId)` per akun. Begitu string header
cookie didapat, semua langkah berikutnya (auth_check, lease,
token, WS) jalan di proses utama dengan OkHttp — cookie header
hanya hidup di memori runner, tidak pernah ditulis ke file/log.

Catatan WebView Android: kolom `value` di tabel `cookies`
adalah plaintext (berbeda dengan Chrome desktop yang memakai
`encrypted_value` terenkripsi). Bila `value` kosong, baris
dilewati — tidak ada upaya dekripsi.

## Apa yang tampil vs apa yang disembunyikan (redaksi)

| Tampil | Disembunyikan (tidak pernah tampil di layar/ringkasan/clipboard) |
|---|---|
| 4 karakter terakhir token + panjangnya (`••••oken (16 karakter)`) | Token lengkap, cookie lengkap (hanya nama cookie: `2 cookie (session, other)`) |
| Host gateway saja (`wss://gw1.metaaivm.com/v1/noise`) | URL WS lengkap (auth_token ada di query parameter) |
| Teks balasan Muse (lengkap di kartu balasan, ≤300 karakter di detail langkah) | — |
| Durasi tiap langkah + sub-langkah (wake/lease/token/notary) | — |
| `skippedDecodeCount`, `finishNote` (message_done vs idle) | — |
| Status tiap langkah (Ok/NeedsAuth/NeedsApproval/FallbackWebView) | — |
| vmType yang berhasil (`standard` vs `hatch_vm`), percobaan WS ke-1 vs ke-2, "dari cache" vs fetch baru | — |

Tidak ada satu pun `Log.*` berisi secret di modul ini (ikut
M1–M3).

## Unit test — `app/src/test/.../core/native/NativeDiagnosticTest.kt`

Hermetic (tanpa jaringan): fake HTTP (pola M2) + soket antrean
+ server palsu (pola M3, handshake responder sungguhan).
Total baru M4: **13 test** (126 lama M1+M2+M3 → 139 total).

- **Redaksi (4)**: token hanya 4 terakhir + panjang (token ≤4
  karakter tidak tampil sama sekali); URL WS tanpa query;
  cookie hanya nama; durasi + potong balasan.
- **Cookie (2)**: `buildCookieHeader` (lewati nilai kosong /
  kedaluwarsa / nama ganda); `copyCookiesDbFiles` (hanya file
  Cookies yang disalin).
- **Self-test (1)**: loopback Noise OK.
- **Runner happy path (1)**: semua langkah OK (lease
  `standard`, token `••••oken`, notary terisi, WS percobaan 1,
  balasan "Halo dari Muse", `skippedDecodeCount=0`,
  finishNote message_done); ringkasan bebas token/cookie/
  `auth_token`; jalan kedua dari cache tanpa HTTP gateway baru
  (auth_check memang jalan lagi — tidak di-cache).
- **NeedsAuth (2)**: cookie null → NeedsAuth + sisanya SKIPPED
  + 0 HTTP; auth_check 401 → NeedsAuth.
- **CVM + lease gagal (2)**: notary `delegation.…` → lease OK,
  token Fallback; lease tidak pernah `assigned` → lease
  Fallback, token SKIPPED.
- **Approval (1)**: `runAll` berhenti di NeedsApproval dengan
  `opens == 1` (TIDAK ADA auto-decide — decide butuh koneksi
  baru); `resumeAfterApproval("allow_once")` → decide
  `allow_once` + `ui` terkirim, balasan "Lanjutan selesai", APPROVAL OK.

## Bukti

- CI GitHub Actions (workflow `build-apk.yml`, langkah
  `testDebugUnitTest`): run **47527797670 HIJAU** —
  `testDebugUnitTest` (139/139 test: 13 M4 + 126 M1+M2+M3) +
  `assembleRelease`. Commit `7659418` (main).
- APK v1.0.7: 49.015.872 byte, SHA-256
  `6c8208520c5e4a99c295665261c9d792918b4b8418f0c4e5a87b25dab7ae6168`,
  rilis GitHub
  [v1.0.7](https://github.com/sansandyy162-stack/muse-hub/releases/tag/v1.0.7)
  (aset `app-release.apk`); salinan lokal
  `~/workspace/muse-hub-releases/MuseHub-v1.0.7.apk` (SHA sama).

### Riwayat CI (jujur)

- Run 47526925797 (commit `527af89`): **MERAH** —
  `compileDebugKotlin`: fungsi lokal `emit`/`report` dipassing
  sebagai value dengan nama telanjang — Kotlin menganggapnya
  pemanggilan tanpa argumen. Perbaikan (commit `204710b`):
  passing sebagai lambda (`{ step -> emit(step) }`).
- Run 47527413624 (commit `204710b`): **MERAH** —
  `testDebugUnitTest`, 1 gagal:
  `redaction_formatDuration_and_truncateReply` — `%.1f` memakai
  locale default CI (en_US → "1.5", test mengharap "1,5").
  Perbaikan (commit `7659418`): `formatDuration` memakai
  `Locale("in", "ID")` eksplisit.
- Run 47527797670 (commit `7659418`): **HIJAU** —
  `testDebugUnitTest` 139/139 + `assembleRelease`.

## Cara mengetes live di HP (titik uji — gabungan M2 + M3)

Buka drawer → **Native PoC (diagnostik)** → pilih akun →
**Jalankan tes**. Satu jalan tes mencakup semua titik di bawah;
catat hasil tiap langkah (atau salin ringkasannya).

### Dari M2 (auth, 7 titik)

1. **Auth check sungguhan**: akun login di WebView → langkah 1
   harus `Ok(true)`; lalu logout di WebView → jalankan lagi →
   harus `NeedsAuth`.
2. **Lease-vm sungguhan**: langkah 2 harus `Ok` dengan
   `gatewayUrl` + `vmId` nyata; catat `vmType` mana yang berhasil
   (`standard` vs `hatch_vm`) dan berapa lama tiap sub-langkah
   (wake/lease/token/notary tampil di detail).
3. **Token sungguhan**: langkah 3 menampilkan token
   `••••<4 karakter> (N karakter)`; catat `notaryToken` terisi
   atau null.
4. **CVM**: bila notary diawali `delegation.` → langkah 3 harus
   `FallbackWebView` (bukan crash) — catat apakah akun/VM itu
   memang CVM.
5. **Cache live**: jalankan dua kali berurutan → jalan kedua
   langkah 2–3 bertanda "dari cache" (instan, tanpa HTTP baru);
   tunggu > 240 dtk → fetch ulang. Atau centang "Lewati cache
   240 dtk" → selalu fetch baru.
6. **Sesi kedaluwarsa live**: (bila ada akun yang sesinya mati)
   → `NeedsAuth`, bukan fallback diam-diam.
7. **Header**: bila server menolak (mis. 403 di semua langkah
   padahal WebView login) → curigai `sec-ch-ua-platform:
   "macOS"` / UA Chrome 136 — catat status + pesan langkah
   sebagai temuan untuk revisi header.

### Dari M3 (chat, 10 titik)

8. **Koneksi WS sungguhan**: langkah 4 harus `Ok` — catat host
   gateway + apakah percobaan 1 (gateway lease) berhasil atau
   jatuh ke percobaan 2 (URL default); bila 403/penolakan saat
   connect, catat statusnya (curigai header WS).
9. **Handshake sungguhan**: Msg1 → Msg2 → Msg3 dengan server
   Muse → transport terbentuk (bukan error decrypt). Bila Msg2
   gagal decrypt, curigai prologue/pola Noise atau CVM.
10. **CVM (WS)**: bila payload Msg2 mengandung "confidential"
    atau notary diawali `delegation.` → `FallbackWebView`
    (bukan crash) — catat apakah VM itu memang CVM.
11. **Kirim "OK" → terima balasan**: langkah 5 harus `Ok(teks)`
    dengan teks balasan Muse yang masuk akal (bukan gema).
    Catat: apakah subscribe ack tiba, apakah event
    `delta.text_append` mengalir, berapa lama sampai balasan
    pertama (tampil di detail).
12. **message_done + settle**: setelah balasan lengkap, catat
    `finishNote` di detail langkah 5 — apakah
    "message_done → agent.status idle" atau
    "message_done → settle +2 dtk"? Ini menjawab urutan event
    yang benar-benar tiba.
13. **Field ServiceFrame**: catat `skippedDecodeCount` di detail
    langkah 5 + apakah decode berhasil. Bila 0 dan balasan
    lengkap → salah satu cabang field (1 vs 2) bekerja; bila
    > 0 berulang, catat sebagai temuan — ini memutuskan
    divergensi M3 §1 (field ServiceFrame 1 atau 2).
14. **Approval bila muncul**: bila Muse meminta izin di tengah
    balasan → langkah 5 `NeedsApproval` + kartu approval muncul;
    ketuk **"Izinkan sekali"** → streaming lanjut
    (`resolveApprovalAndResume`) dan balasan selesai. JANGAN
    ada auto-decide: sebelum ketukan, tidak ada koneksi baru
    yang dibuka.
15. **Timeout live**: matikan data/Wi-Fi di tengah streaming →
    harus berakhir `FallbackWebView` (bukan hang / crash).
    Perhatian: batas hard streaming 240 dtk — tes ini bisa
    memakan waktu sampai 4 menit; itu perilaku ldjx7, bukan hang.
16. **Balasan kosong**: bila server tidak membalas sampai idle
    deadline → `FallbackWebView`, bukan `Ok("")`.
17. **Header/URL WS**: bila server menolak WS padahal kredensial
    M2 valid, catat apakah perlu header tambahan (Origin /
    User-Agent) — jangan ditebak, buktikan dari respons.

## Yang masih berisiko / belum terjawab (temuan live yang dicari)

- **Divergensi ServiceFrame field 1 vs 2 (M3 §1)**: decoder
  menerima keduanya (field 2 didahulukan). Hasil live titik 13
  yang memutuskan — bila sudah pasti, cabang yang salah boleh
  dihapus di tahap lanjut.
- **Header `sec-ch-ua-platform: "macOS"` + UA Chrome 136**
  (M2, dibekukan ikut ldjx7): bila live menolak padahal WebView
  login, itu temuan titik 7.
- **Header WS**: `OkHttpNoiseSocketFactory` tidak mengirim header
  browser tambahan (Cookie/Origin/UA) — ldjx7 juga tidak. Bila
  server live menolak, itu temuan titik 17.
- **Cookie file vs WAL**: bila proses akun sedang hidup, DB
  Cookies bisa terkunci — reader memakai fallback salinan ke
  cache (best-effort). Bila langkah 1 tetap NeedsAuth padahal
  akun login, coba tutup sesi akun dulu (tombol × di tab),
  lalu jalankan tes lagi — dan laporkan sebagai temuan.
- **Cookie `value` plaintext**: asumsi WebView Android (bukan
  Chrome desktop). Bila file Cookies ternyata hanya berisi
  `encrypted_value`, langkah 1 akan NeedsAuth — laporkan.
- **Balasan "OK"**: prompt tes "OK" bisa dijawab sangat pendek
  / ambigu oleh Muse — teks balasan tetap dicatat apa adanya;
  bila balasan kosong berulang, itu temuan titik 16, bukan bug
  layar.
- **Durasi streaming**: hard deadline 240 dtk + idle 90 dtk
  (ikut ldjx7) — satu jalan tes bisa lama bila server lambat;
  layar menampilkan progres per langkah supaya tidak dikira hang.

## Langkah berikutnya (setelah M4 hijau live)

Bila 17 titik di atas hijau live, barulah diputuskan promosi ke
opt-in per akun (relay native antar akun — room). Bila ada titik
merah, perbaiki di milestone lanjut dengan temuan live sebagai
bukti (bukan tebakan): header, field ServiceFrame, atau fallback
cookie.
