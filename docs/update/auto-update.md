# Auto-update Muse Hub (v1.0.17)

## Batas jujur

Install senyap total **tidak mungkin** di Android untuk aplikasi biasa —
`PackageInstaller` sistem selalu meminta konfirmasi user. Yang dibangun
adalah alur "popup → unduh → installer terbuka otomatis": user ketuk
[Update] di dialog, APK terunduh (progres terlihat), installer sistem
terbuka, user ketuk "Install" di sana. Itulah yang dimaksud user
("klik cek update muncul pop up install update").

## Komponen

- `core/UpdateChecker.kt` — cek `GET .../releases/latest` (tanpa auth;
  repo kini publik sejak 6 Des 2026, jadi API ini jalan). Sejak v1.0.17
  hasilnya rinci (`UpdateCheckResult`): `UpdateAvailable` / `UpToDate` /
  `CheckFailed` / `Disabled`. Pelajaran bug repo privat: dulu kegagalan
  cek mengembalikan null yang diterjemahkan Setting sebagai "Sudah memakai
  versi terbaru" — sekarang kegagalan ditampilkan sebagai kegagalan
  ("Tidak bisa mengecek update — periksa koneksi internet").
  `checkForUpdate` lama dipertahankan sebagai wrapper (map ke null).
  Penanda versi yang ditolak (`dismissedVersion`, prefs
  `muse_update_check`) supaya dialog otomatis tidak nagih.
- `core/AppUpdater.kt` — logika unduh + installer:
  - `apkFileName(version)` → `MuseHub-<version>.apk` (nama dibersihkan).
  - `shouldShowAutoUpdateDialog(dismissedVersion, info)` — murni.
  - `downloadApk(url, destFile, onProgress)` — HttpURLConnection,
    stream ke `filesDir/update/` (bukan DownloadManager: progres +
    pembatalan terkendali, tanpa receiver tambahan). Progres di-throttle
    200 ms; pembatalan / kegagalan menghapus file setengah jadi.
    File tujuan di `filesDir` supaya bisa dibuka lewat FileProvider
    yang sudah ada (`files-path` di `file_paths.xml`).
  - `openInstaller(context, apkFile)` — pola yang sama dengan
    `RealFileRepository.openFile` untuk .apk (v1.0.8): cek
    `canRequestPackageInstalls()` → false arahkan ke Settings
    "Install aplikasi tak dikenal" (`NeedsInstallPermission`); true →
    ACTION_VIEW installer via FileProvider + MIME APK.
- `ui/update/UpdateDialog.kt` — `UpdateAvailableDialog`: judul
  "Versi baru tersedia: X", tombol [Update] / [Nanti]; saat mengunduh
  tampil progres (MB + %); gagal → pesan + [Coba lagi]; izin instalasi
  belum diberikan → pesan + [Buka installer]. Tutup dialog saat
  mengunduh = batalkan unduhan.
- `MainActivity.MuseHubRoot` — cek otomatis saat aplikasi dibuka:
  `checkForUpdateDetailed(force = false)` (cache 24 jam yang sudah ada)
  bila toggle notifikasi update menyala; dialog muncul bila ada update
  dan versinya belum pernah ditolak. Toggle mati = tidak ada cek dan
  tidak ada dialog.
- `ui/settings/SettingsScreen.kt` — tombol "Cek update sekarang"
  memakai hasil rinci: ada update → dialog; sudah terbaru → teks;
  gagal → teks "Tidak bisa mengecek update…"; toggle mati → teks
  "dimatikan". Cek manual mengabaikan penanda "ditolak".

## Verifikasi

- `core/AppUpdaterTest.kt` (12 test): keputusan hasil cek (gagal vs
  sudah-terbaru vs ada-update), dialog otomatis (ditolak → sembunyi,
  versi baru → muncul lagi), nama file, unduh lewat server HTTP lokal
  (sukses + progres, 404, pembatalan menghapus file setengah jadi).
- `core/UpdateCheckerTest.kt`: kasus lini 1.0.16 → 1.0.17.

## Cara tes live (jujur)

v1.0.17 adalah versi terbaru saat rilis — jadi dialog TIDAK akan
muncul di v1.0.17 sampai ada rilis yang lebih baru. Tes end-to-end
yang realistis: tetap di v1.0.16 (atau v1.0.14) → buka aplikasi →
dialog "Versi baru tersedia: 1.0.17" muncul → ketuk [Update] → unduh
berprogres → installer sistem terbuka → ketuk "Install" → aplikasi
menjadi v1.0.17. Tombol "Cek update sekarang" di Setting v1.0.17
hanya menampilkan dialog bila ada versi yang lebih baru.
