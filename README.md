# Muse Hub — Total Rebuild dari Circle-Muse

**Status: v1 — core nyata selesai (token Server Action + isolasi sesi +
notifikasi + download + File Download). Belum pernah dikompilasi/di-build.**
Tidak ada Java di VM ini dan build APK selama ini lewat GitHub Actions —
tim lain sedang mengecek kelayakan build lokal. **Jangan klaim kode ini
terkompilasi** sampai ada yang berhasil menjalankan `./gradlew assembleDebug`.

- **Nama aplikasi:** Muse Hub (diputus user 5 Des 2026)
- **Package:** `com.masdien.musehub`
- **Stack:** Kotlin + Jetpack Compose (Material 3), minSdk 28, targetSdk 34,
  compileSdk 34, AGP 8.5.2, Kotlin 2.0.20, Gradle 8.14.3 (wrapper disalin
  dari repo lama `muse-multi-account` — hanya wrapper, bukan kode aplikasi).
- **Kerja lokal saja:** JANGAN sentuh repo Circle-Muse, muse-multi-account,
  atau muse-multi-account-windows. Rilis dibuat via `gh release create`
  (pola proyek ini sejak v1.0.0 — CI hanya mengunggah artifact).

## Cara build (di mesin yang ada Java + Android SDK)

```bash
cd ~/workspace/muse-hub
./gradlew assembleDebug        # APK debug
./gradlew assembleRelease      # APK release (unsigned tanpa keystore.properties)
```

## Struktur proyek

```
muse-hub/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/   # wrapper Gradle 8.14.3
├── tools/generate_icon.py                  # generator ikon dari referensi user
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/masdien/musehub/
        │   ├── MainActivity.kt             # NavHost + drawer + toggle tema
        │   ├── MuseHubApp.kt               # Application (hook isolasi tahap 2)
        │   ├── model/Models.kt             # Account, DownloadedFile, FileCategory
        │   ├── data/DemoData.kt            # Data demo tahap 1
        │   ├── ui/theme/                   # Color.kt, Theme.kt, Type.kt
        │   ├── ui/navigation/Routes.kt
        │   ├── ui/dashboard/DashboardScreen.kt   # kartu akun + FAB + dialog tambah
        │   ├── ui/chat/ChatScreen.kt             # tab browser + WebView + pill
        │   ├── ui/files/FileDownloadScreen.kt    # kategori + daftar file
        │   ├── ui/components/              # Avatar, TokenBar, SwitchPill
        │   └── core/                       # KONTRAK TAHAP 2 (lihat bawah)
        │       ├── TokenProvider.kt
        │       ├── SessionManager.kt
        │       ├── NotificationDetector.kt
        │       └── FileRepository.kt
        └── res/
            ├── values/strings.xml, values/themes.xml
            ├── mipmap-{mdpi..xxxhdpi}/     # ic_launcher, foreground, background, round
            └── mipmap-anydpi-v26/          # adaptive icon XML
```

## Yang sudah jalan (v1)

- **Tema dark neon + light**, keduanya proper (bukan invert). Dark neon
  default; toggle di navigation drawer — pilihan tersimpan di prefs
  (`muse_hub_prefs` / `dark_theme`) supaya ChatActivity di proses lain
  membaca tema yang sama. Palet mengikuti referensi:
  latar gelap `#0B0E14`, kartu `#171B26`, aksen ungu `#8B5CF6`,
  cyan `#22D3EE`, pink `#EC4899`.
- **Dashboard**: header hamburger + judul "Muse Hub" + lonceng (badge total
  unread) + tombol refresh "Cek token"; daftar kartu akun DARI STORE NYATA
  (AccountStore + DashboardStore, bukan DemoData) — foto karakter
  (AvatarStore, fallback huruf), nama (manual > terdeteksi > tersimpan >
  "Mendeteksi…"), email, "Terakhir dibuka: …", token free =
  **sisa %** + bar warna (hijau >50%, kuning 20–50%, merah <20%;
  belum terbaca → teks "Token: belum terbaca" tanpa angka palsu),
  token tambahan = **"Extra: terpakai X% dari 29B"**, badge merah
  pesan belum dibaca. Install baru mulai KOSONG (tidak ada akun bawaan);
  FAB `+` menambah akun (slot kosong pertama) lalu langsung membuka
  sesinya untuk login sekali.
- **Chat** (`ChatActivity` per akun, proses `:acc_*`): header tab ala
  browser — satu tab per akun (avatar kecil + nama), tab aktif
  ter-highlight, klik tab pindah akun (activity lain, REORDER_TO_FRONT);
  bubble merah berisi angka + titik merah di tab yang ada unread;
  WebView memuat `https://muse.ai` dengan isolasi penuh (suffix data dir
  per proses, dipasang di `MuseHubApp.onCreate` sebelum WebView pertama);
  switch pill draggable di tepi kanan (ketuk = kembali ke Dashboard).
  Inject di `onPageFinished` (urutan audit §7.4): ENTER_NEWLINE_JS →
  TOKEN_JS → NOTIFY_JS → DOWNLOAD_BRIDGE_JS → MuseAccountBridge.
  Tombol + (attach file) jalan via `onShowFileChooser`.
- **Token** (`TokenProvider`/`TokenBridge`/`TokenJs`): Server Action
  `fetchSubscriptionAction` (POST `/` + header `Next-Action`, actionId
  di-resolve runtime dari bundle `/_next/static/`, fallback hardcode),
  parse RSC → objek `subscription`, auto-sync senyap 1,5 dtk, fallback
  DOM 4 fase, watchdog 45 dtk untuk cek manual, simpan lintas proses
  (file JSON atomik + broadcast bawa nilai). Deteksi nama dari judul
  tab + avatar otomatis (diunduh + cache per akun).
- **Notifikasi** (`NotifyJs`/`NotifyBridge`/`NotificationHelper`/
  `BadgeHelper`): deteksi "Muse selesai menjawab" via MutationObserver
  (throttle 500 ms) + interval 1,5 dtk — sinyal pertumbuhan teks +
  tombol Stop hilang, selector toleran + try/catch; notifikasi per akun
  (ID 1000+slot, tap → sesi akun itu), badge launcher via ringkasan
  ID 999. Izin `POST_NOTIFICATIONS` diminta sekali di `MainActivity`.
- **Download** (`DownloadBridge`/`DownloadSaver`/`DownloadJs`):
  blob: (JS fetch → base64 → bridge) / data: (decode langsung) /
  http(s): (DownloadManager + cookie sesi) → folder Downloads;
  MediaStore API 29+ / file langsung API 28; `sanitizeFilename`.
- **File Download** (`RealFileRepository`): scan folder Downloads
  (MediaStore + File API), 3 kategori + daftar file, filter kategori
  (ketuk kartu) + pencarian, aksi Buka / Bagikan / Hapus via
  FileProvider. Batasan API 33+: file non-media dari aplikasi lain
  bisa gagal dibuka (izin READ_MEDIA_* hanya foto/video).
- **Navigasi**: Dashboard ↔ File Download via NavHost + drawer;
  chat sebagai activity terpisah per akun.
- **Ikon launcher**: dari `referensi-icon-neon-m.jpg` (referensi user,
  logo "M" neon gradien ungu-pink-cyan motif jaringan di atas hitam).
  Dibuat dengan `tools/generate_icon.py` (PIL): adaptive icon
  (foreground logo M di safe zone + background hitam) dan legacy
  `ic_launcher`/`ic_launcher_round` semua densitas (mdpi–xxxhdpi).
  Preview foreground terverifikasi visual — logo M lengkap, terpusat.

## Yang masih TODO / batasan v1

- **Belum dikompilasi.** Lihat catatan di atas.
- **UpdateChecker**: `API_URL` masih placeholder
  `https://api.github.com/repos/TODO/muse-hub/releases/latest` (repo
  GitHub Muse Hub belum ada; user melarang upload) — cek update selalu
  gagal diam-diam sampai URL diganti.
- **Lonceng notifikasi di dashboard** belum membuka apa-apa (pusat
  notifikasi belum ada).
- **`ic_notification_large`** (mark "M" 192px untuk large icon
  notifikasi) belum ada di `res/drawable/` — notifikasi tampil dengan
  small icon saja sampai aset dibuat.
- **DemoData** masih ada (`data/DemoData.kt` + `DemoFileRepository`
  sebagai fallback) tapi TIDAK dipakai layar mana pun.
- **Relay antar-akun TIDAK ada di v1** — sengaja. Dibangun ulang nanti
  lewat modul protokol native (lihat `docs/ldjx7-feasibility.md`).
- **Keystore/signing**: belum ada keputusan — keystore Circle-Muse
  (alias `circle-muse`) bisa dipakai lagi supaya APK Muse Hub menimpa
  instalasi Circle-Muse tanpa kehilangan login, ATAU dibuat keystore
  baru (konsekuensi: uninstall + login ulang sekali). Keputusan ada di
  user. Tanpa `keystore.properties`, build release unsigned.
- Avatar foto hanya tampil bila AvatarStore berhasil mengunduhnya dari
  halaman Muse; bila tidak, fallback huruf awal.
- Tema light sudah didefinisikan penuh tapi belum diuji visual di
  perangkat (tidak ada emulator di VM).
- `muse.ai` diblokir dari VM ini — tampilan WebView, Server Action,
  dan deteksi DOM hanya bisa dibuktikan live di HP user.

## Muse Hub Windows (v1.0.22 — rilis gabungan pertama)

Satu repo, satu rilis, dua installer: setiap rilis GitHub membawa
`app-release.apk` (Android) DAN `MuseHub-<versi>-setup.exe` (Windows),
nomor versi SAMA. Detail lengkap: `docs/windows/muse-hub-windows.md`.

- **Stack:** Tauri 2 (Rust + WebView2 + Vite + TypeScript vanilla),
  di `windows/`. Dependensi dipin sama dengan ldjx7
  (tauri =2.12.6, snow 0.9, tokio-tungstenite 0.26, reqwest 0.13).
- **Fitur MVP:** dashboard 10 akun (login WebView terisolasi per akun
  via `data_directory`), Agent Hub rooms (relay paralel stateless
  lewat protokol Noise native — port `protocol_muse.rs` + Kotlin
  Android), @mention, balas, antrean FIFO, jawaban streaming +
  "mengetik…", approval Sentinel (tidak pernah auto-decide), kuota
  via Server Action, File Download, Setting + cek update (filter
  `.exe` — cerminkan filter `.apk` Android).
- **Build:** HANYA di GitHub Actions (`windows-latest`,
  `.github/workflows/build-windows.yml`) — VM ini tidak punya Rust.
  Validasi lokal yang bisa: `cd windows && npm ci && npm run build`
  (tsc + vite saja). Rilis dibuat agen via `gh release create`
  dengan KEDUA aset.
- **Batas jujur:** installer TIDAK ditandatangani (SmartScreen muncul
  saat pertama install); isolasi akun + jalur native Rust BELUM teruji
  live di Windows sungguhan; jalur native tidak punya input
  gambar/file; WebView adalah fallback permanen.
