# M5 — Perbaikan Langkah 5 PoC Native + Instalasi APK (v1.0.8)

Perbaikan atas temuan tes live v1.0.7 (5 Des 22:06 WIB, akun
`acc_elio`): langkah 0–4 hijau, langkah 5 merah — kirim "OK" tidak
menerima balasan lengkap via Noise dalam 85,9 dtk →
`FallbackWebView`; `skippedDecodeCount=0`.

> Acuan: hasil diagnosa agen diagnosa (dari kode + referensi ldjx7),
> dipakai sebagai spesifikasi — tidak ada diagnosa ulang dari nol.

## Penyebab paling mungkin (hipotesis (a))

Pesan terkirim ke gateway/VM yang tidak punya sesi daemon yang hidup
untuk `vm_id` itu. Bukti: (1) satu-satunya anomali adalah gagalnya
percobaan WS 1 ke host gateway hasil lease; percobaan 2 hanya terjadi
bila percobaan 1 gagal di `socketFactory.open()`. (2) Token dicetak
untuk gateway lease, tapi percobaan 2 memakai URL default
`wss://hatch.metaaivm.com/v1/noise` — handshake Noise XX tidak
membawa autentikasi aplikasi, jadi handshake bisa sukses sementara
daemon di host default tidak punya sesi untuk `vm_id` itu →
subscribe/stream diterima di transport tapi NOL event. (3) Durasi
85,9 dtk ≈ jendela idle 90 dtk yang tidak tersentuh → tidak ada satu
pun event yang tiba.

Caveat: hipotesis ini runtuh bila `gatewayUrl` lease ternyata memang
`hatch.metaaivm.com`. Laporan live tidak memuat `gatewayHost` lease
maupun alasan gagal percobaan 1 — keduanya tidak disimpan diagnostik
saat itu. Diagnostik baru (di bawah) merekam keduanya.

## Yang TIDAK diubah (sesuai spesifikasi)

- Isi `buildChatStreamBody`, field subscribe/stream, deadline 90/240
  dtk, cabang decode field 1/2, alur WebView/Dashboard/Chat.
- Payload kirim identik dengan ldjx7 field-demi-field.
- Hipotesis (b) ditolak sebagai penyebab utama (tidak ada teks yang
  tiba), (c) lemah, (d) ditolak. `skippedDecodeCount=0` dikonfirmasi
  BUKAN penyebab field 1 vs 2.

## Perbaikan utama — fallback host (`MuseNoiseClient.kt`)

Percobaan konek WS kini maks. 3, bukan 2:

1. **lease** — gateway dari lease + kredensial cache, timeout 12 dtk.
2. **lease-retry** — gateway lease YANG SAMA sekali lagi +
   kredensial baru + timeout lebih panjang (24 dtk,
   `LEASE_RETRY_TIMEOUT_MS`).
3. **default** — URL default + kredensial baru, timeout 12 dtk.

Percobaan 2 dilewati bila host lease SAMA dengan host default
(`isDefaultHost()` / `planConnectAttempts()` — murni, tanpa I/O):
mengulang URL yang sama tidak ada gunanya, dan percobaan default itu
sendiri sudah menjadi ulangan dengan kredensial baru. Gagal handshake
/ CVM tetap terminal (ikut ldjx7). Aman untuk jalur yang sudah
bekerja: bila host lease terjangkau, percobaan 1 sukses seperti biasa
— tidak ada yang berubah.

## Diagnostik baru (hitung saja, tanpa isi pesan / secret / URL lengkap)

- `MuseNoiseConnection` — `NoiseStreamDiagnostics` (snapshot sebelum
  koneksi ditutup): `rawWsFrames` (pesan biner WS pasca-handshake),
  `decryptOk`/`decryptFail`, frame per jenis (Response / BodyChunk /
  Reset / gema-AppRequest), event per stream (1 subscribe, 2 chat,
  ≥3 probe), `subscribeAckStatus`, `streamFirstResponseStatus` +
  stream id-nya (status Response pertama stream 2 — INI YANG HILANG
  di laporan v1.0.7; streamer membuangnya, koneksi kini merekamnya),
  `queuedLinesTotal` (baris JSON subscribe yang terbentuk,
  via `SubLineBuffer.totalQueuedLines`).
- `fetchPendingApproval` — hasil tiap probe `GET /approvals`
  tercatat sebagai `ApprovalProbeTrace` (`2xx-pending`,
  `2xx-tanpa-pending`, `non-2xx <status>`, `timeout`, `reset`,
  `error`); sebelumnya kegagalan probe ditelan (return null).
- `NoiseAttemptTrace` per percobaan konek: jenis (`lease` /
  `lease-retry` / `default`), `gatewayHost` (host saja), `vmId`,
  timeout, dan `failure` = kelas exception + pesan wrapper saja
  (direksi via `DiagnosticRedaction.sanitizeErrorMessage()` — hapus
  URL lengkap + query `auth_token`/`notary_token`/`vm_id`).
  `connectNoiseDetailed()` kini mengembalikan
  `NoiseConnectDetailedResult` (outcome + jejak) sehingga jejak tetap
  tersedia bila koneksi tidak pernah terbentuk.
- `NativeDiagnosticRunner` — langkah 4 menampilkan jejak percobaan
  + perbandingan host/vmId lease tiap percobaan vs baseline langkah
  2–3 ("host sama/BEDA, vmId sama/BEDA"); detail langkah 5 kini
  memuat `firstTextDetail`, `finishNote`, `connectDurationMs`, dan
  ringkasan diagnostik stream di SEMUA outcome (dulu hanya saat Ok —
  itu sebabnya laporan live Fallback tidak memuat ketiganya).
  Ringkasan salin (`toRedactedSummary`) ikut memuatnya otomatis
  karena mengambil detail langkah.

## Tambahan scope v1.0.8 — instalasi APK dari File Download

(User 5 Des 22:22 WIB.) `openFile` sudah ACTION_VIEW + FileProvider
+ MIME apk OK, tapi manifest belum punya `REQUEST_INSTALL_PACKAGES`
→ instalasi APK dari aplikasi gagal di Android 8+; toast gagal pun
generik.

- `AndroidManifest.xml`: tambah
  `<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />`.
- `FileRepository.kt`: `openFile()` kini mengembalikan
  `OpenFileResult` (`Opened` / `NeedsInstallPermission` / `Failed`).
  Khusus .apk (deteksi murni `isApkFile()` — ekstensi/MIME):
  cek `packageManager.canRequestPackageInstalls()` — bila false,
  arahkan ke Settings `ACTION_MANAGE_UNKNOWN_APP_SOURCES`
  (`Uri` paket `com.masdien.musehub`) + kembalikan
  `NeedsInstallPermission`; bila true, ACTION_VIEW installer dengan
  MIME `application/vnd.android.package-archive` + FileProvider URI +
  `FLAG_GRANT_READ_URI_PERMISSION`. Perilaku Buka untuk tipe file
  lain tidak berubah.
- `FileDownloadScreen.kt`: `NeedsInstallPermission` → toast
  "Izinkan 'Install aplikasi tak dikenal' untuk Muse Hub, lalu
  ketuk Buka lagi" (LONG); `Failed` → toast gagal seperti semula.

## Unit test — baru 14 test M5 (+ 3 test APK)

`MuseNoiseStep5FixTest.kt` (11 test) + `FileRepositoryTest.kt`
(3 test) + 1 test lama diperbarui
(`connect_retriesWithDefaultUrlAndFreshCreds` →
`connect_retriesSameLeaseGatewayBeforeDefault` — kini mengharapkan
ulangan lease, bukan default):

- Keputusan retry host (murni): host default → `[lease, default]`;
  host lease lain → `[lease, lease-retry, default]`.
- Retry lease sukses: 2 URL lease yang sama, `refreshFlags`
  `[false, true]`, jejak `lease` gagal (`IOException: …`, tanpa URL/
  token) + `lease-retry` OK (timeout 24 dtk).
- Retry lease gagal → default sukses: 3 URL, `attemptIndex` 2.
- Host lease == host default → tanpa lease-retry (2 percobaan).
- Semua percobaan gagal → jejak 3 percobaan tetap ada di hasil.
- Hitungan koneksi: frame sampah + Response 1/200 + BodyChunk 1 +
  Response 2/201 + Reset 3 + gema → `rawWsFrames=6`,
  `subscribeAck=200`, `streamFirstResponseStatus=201`,
  `skippedDecodeCount=1`, ringkasan memuat ketiganya.
- Baris subscribe terhitung (termasuk baris terpotong yang
  dilengkapi belakangan).
- Probe /approvals: non-2xx 500 dan 2xx-tanpa-pending tercatat.
- Redaksi: `sanitizeErrorMessage` menghapus URL + token.
- `isApkFile` (ekstensi/MIME) + konstanta MIME APK.

## Bukti

- CI GitHub Actions (workflow `build-apk.yml`, langkah
  `testDebugUnitTest`): run **47537086834 HIJAU** —
  `testDebugUnitTest` (153/153 test: 139 M1–M4 + 14 baru) +
  `assembleRelease`. Commit `4fe947a` (main).
- APK v1.0.8: 49.048.680 byte, SHA-256
  `db7dd0b3dad0f903cb07806e74098a4649497753b55bc8471fd5c29bedd5e8d6`,
  rilis GitHub
  [v1.0.8](https://github.com/sansandyy162-stack/muse-hub/releases/tag/v1.0.8)
  (aset `app-release.apk`); salinan lokal
  `~/workspace/muse-hub-releases/MuseHub-v1.0.8.apk` (SHA sama,
  terverifikasi dari aset rilis yang diunduh ulang).

### Riwayat CI (jujur)

- Run 47536206849 (commit `3e5cfbb`): **MERAH** —
  `compileDebugUnitTestKotlin`: import `assertNotNull` tertinggal
  di `MuseNoiseStep5FixTest.kt`. Perbaikan (commit `c272292`).
- Run 47536483926 (commit `c272292`): **MERAH** — 153 test jalan,
  1 gagal: `planConnectAttempts_leaseHost_retriesSameLeaseFirst`
  (ekspektasi test salah — gateway tidak valid memang di-resolve
  ke URL default oleh `NoiseWsUrl`, jadi `isDefaultHost` = true).
  Perbaikan ekspektasi (commit `4fe947a`).
- Run 47537086834 (commit `4fe947a`): **HIJAU** — 153/153 test +
  `assembleRelease`.
