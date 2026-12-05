# Kelayakan Build Gradle Lokal — Muse Hub (Circle-Muse Rebuild)

**Tanggal percobaan:** 5 Desember 2026, ~11:40–11:51 WIB (04:40–04:51 UTC)
**Lokasi kerja:** salinan repo di `~/workspace/build-test/muse-multi-copy/` (repo asli di `~/workspace/muse-multi-account/` **tidak dimodifikasi**)
**Tidak ada push/upload ke GitHub, tidak ada rilis, tidak ada `assembleRelease`, tidak ada keystore yang dipakai.**

## VERDIK: BUILD LOKAL TIDAK MUNGKIN — saat ini

**`./gradlew assembleDebug` (dan Gradle lokal) gagal sebelum kompilasi dimulai, 4× percobaan, dengan error yang sama.**

Penyebabnya bukan JDK, bukan SDK, bukan kode proyek, dan bukan RAM — melainkan **sandbox VM ini mencegat koneksi TCP loopback yang dibuat oleh proses JVM**. Gradle wajib menjalankan build lewat daemon process yang berkomunikasi dengan client lewat TCP `127.0.0.1`, jadi arsitektur Gradle tidak bisa jalan di lingkungan ini selama pencegatannya aktif.

Bukti paling jelas (uji kontrol, lihat §4): sebuah program Java minimal yang membuka socket ke `127.0.0.1` menerima balasan teks ini, bukan koneksi ke servernya:

> `muse: Other TCP connections is turned off for this assistant. To allow it, ask the user to open Muse settings -> Permissions -> Direct network protocols and switch other_tcp from Deny to Ask.`

Byte pertama pesan itu adalah `m` (kode ASCII 109) — persis cocok dengan error Gradle `Unexpected type tag 109 found` (§3).

### Yang masih kurang / jalan keluar

1. **Satu-satunya blocker: izin `other_tcp` = Deny.** User harus mengubahnya sendiri di aplikasi Muse: **Settings → Permissions → Direct network protocols → `other_tcp` dari Deny ke Ask**. Ini tindakan user, bukan sesuatu yang bisa diubah agen dari VM.
2. **Setelah izin itu diubah, seluruh percobaan harus diulang** (daemon Gradle → unduh dependensi → kompilasi). Belum ada bukti build akan sukses setelahnya — baru bisa dinyatakan MUNGKIN kalau `assembleDebug` benar-benar selesai.
3. Catatan sekunder (bukan blocker saat ini, tapi perlu diwaspadai saat retry): RAM bebas VM hanya ~300–550 MB dari total 7,7 GB; daemon Gradle dikonfigurasi `-Xmx1536m` plus daemon kompilasi Kotlin. Kalau build sudah bisa jalan tapi mati OOM, turunkan `org.gradle.jvmargs` atau bebaskan RAM dulu.
4. Gradle Wrapper (`./gradlew`) juga butuh perbaikan kecil saat retry: wrapper gagal mengunduh distribusi Gradle karena JVM wrapper tidak membaca proxy dari `gradle.properties` (lihat §3.1). Solusi: pakai Gradle lokal yang sudah terpasang (`~/workspace/tools/gradle-8.14.3/bin/gradle`, versi 8.14.3 = sama dengan wrapper), atau jalankan wrapper dengan `GRADLE_OPTS` berisi setting proxy JVM.

---

## 1. Lingkungan

| Item | Hasil |
|---|---|
| OS | Ubuntu 24.04.5 LTS, kernel 7.0.0-44-generic, x86_64 |
| User | `root`; `sudo` + `apt-get` tersedia |
| CPU | 4 core |
| RAM | 7,7 GB total; **hanya ~185–550 MB bebas** saat percobaan (7,2–7,5 GB terpakai) |
| Disk | 116 GB bebas dari 150 GB (`/home/hatch`, 23% terpakai); `/tmp` hanya 512 MB (tmpfs) |
| Internet | Ada, lewat egress proxy (curl ke `adoptium.net` respons < 1 detik) |
| Java sebelum percobaan | Tidak ada (`java` tidak ditemukan) — sesuai konteks tugas |
| Repo lokal | `~/workspace/muse-multi-account/` — AGP 8.5.2, Kotlin 2.0.20, `compileSdk = 35`, `minSdk = 28`, `targetSdk = 35`, Gradle wrapper 8.14.3 |

---

## 2. JDK 17 — BERHASIL (via tarball Temurin, bukan apt)

### 2.1 Jalur apt — GAGAL (stall)
- `sudo apt-get update -qq` dijalankan; **lebih dari 6 menit tanpa output apa pun**, lalu dihentikan paksa (SIGTERM).
- `apt-get install -y openjdk-17-jdk` tidak pernah dicoba karena `apt update` tidak selesai. Penyebab stall tidak dipastikan (kemungkinan lambatnya apt lewat egress proxy); tidak dikejar lebih jauh karena jalur tarball langsung berhasil.

### 2.2 Jalur tarball Eclipse Temurin 17 — BERHASIL
- Unduh: `curl -sL https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse` → `~/workspace/tools/jdk-17/temurin-17.tar.gz`
- Ukuran: **193.630.735 byte (±185 MB)**, terunduh dalam **7,7 detik**.
- Diekstrak ke `~/workspace/tools/jdk-17/jdk-17/` (total 504 MB termasuk tarball).
- Verifikasi:
  - `java -version` → `openjdk version "17.0.21.1" 2026-11-17, OpenJDK Runtime Environment Temurin-17.0.21.1+2 (build 17.0.21.1+2)`
  - `javac -version` → `javac 17.0.21.1`
- Lokasi final: `JAVA_HOME=~/workspace/tools/jdk-17/jdk-17`

---

## 3. Android SDK — SUDAH ADA, LENGKAP, TERVERIFIKASI

Tidak perlu mengunduh apa pun. SDK sudah terpasang sebelumnya di `~/workspace/tools/android-sdk/` (445 MB), dan Gradle lokal 8.14.3 juga sudah ada di `~/workspace/tools/gradle-8.14.3/`.

`sdkmanager --list_installed`:
- `build-tools;35.0.0`
- `platform-tools 37.0.1`
- `platforms;android-35` (rev 2)
- Lisensi sudah diterima (`licenses/android-sdk-license`, `android-sdk-preview-license`)

Ini cocok dengan kebutuhan proyek (`compileSdk = 35`, AGP 8.5.2). Lokasi final: `ANDROID_HOME=~/workspace/tools/android-sdk`.

Catatan: ada juga `~/.gradle/gradle.properties` (dan salinan lama di `~/workspace/.gradle-home/gradle.properties`) yang berisi setting proxy egress + `org.gradle.jvmargs`. Namun Gradle yang berjalan memakai home `/root/.gradle` (karena proses berjalan sebagai root), sehingga file proxy di `/home/hatch/.gradle` **tidak terbaca** oleh build — relevan untuk unduhan dependensi nanti (lihat §5).

---

## 4. Uji build nyata — GAGAL di komunikasi daemon (sebelum kompilasi)

Repo disalin ke `~/workspace/build-test/muse-multi-copy/` dengan `rsync -a --exclude='build' --exclude='*.apk'` (5,3 MB, sumber saja). Semua percobaan memakai `JAVA_HOME` + `ANDROID_HOME` di atas.

### 4.1 Percobaan 1 — `./gradlew assembleDebug` (wrapper) — GAGAL unduh distribusi
```
Downloading https://services.gradle.org/distributions/gradle-8.14.3-all.zip
Exception in thread "main" javax.net.ssl.SSLException: Unsupported or unrecognized SSL message
    at java.base/sun.security.ssl.SSLSocketInputRecord.handleUnknownRecord(...)
    ...
    at org.gradle.wrapper.Install.forceFetch(SourceFile:2)
```
Penyebab: JVM wrapper tidak memakai proxy egress (pengaturan proxy di `gradle.properties` baru dibaca setelah Gradle berjalan). Bukan blocker utama — diatasi dengan Gradle lokal.

### 4.2 Percobaan 2–4 — Gradle lokal 8.14.3 `assembleDebug` — GAGAL, error sama
`~/workspace/tools/gradle-8.14.3/bin/gradle assembleDebug` (dengan daemon, lalu `--no-daemon`, lalu `--no-daemon --stacktrace`), masing-masing gagal dalam ~5–9 detik:
```
FAILURE: Build failed with an exception.
* What went wrong:
Could not receive a message from the daemon.
...
Caused by: org.gradle.internal.remote.internal.MessageIOException:
    Could not read message from '/127.0.0.1:39605'.
Caused by: java.lang.IllegalArgumentException: Unexpected type tag 109 found.
```
`gradle --status` sesudahnya: daemon tercatat STOPPED ("no longer found in the daemon registry").

### 4.3 Diagnosis — daemon-nya sehat, koneksinya yang dicegat
- Log daemon (`/root/.gradle/daemon/8.14.3/daemon-*.out.log`) menunjukkan daemon **start normal, listen di `127.0.0.1:<port>`, dan menunggu** (`Daemon server started`, `daemon is running. Sleeping until state changes.`). Tidak ada exception saat menerima koneksi — daemon tidak pernah mencatat ada koneksi masuk.
- Port yang dikontak client (`127.0.0.1:39605`) **persis sama** dengan port listen daemon 9036. Jadi client menyambung ke alamat yang benar, tetapi menerima byte sampah.
- Uji kontrol socket (program Java minimal, dua proses terpisah):
  - **Java server + Java client** (loopback): client menerima `muse: Other TCP connections is turned off for this assistant. To allow it, ask the user to open Muse settings -> Permissions -> Direct network protocols and switch other_tcp from Deny to Ask.` Server tidak pernah mencatat `ACCEPTED`.
  - **Java server + Python client**: BERHASIL (`JAVA-LOOPBACK-OK`).
  - **Python server + Python client** (proses terpisah): BERHASIL (`PY-CROSSPROC-OK`).
  - **Python server + Java client**: GAGAL dengan pesan pencegatan yang sama (193 byte).
  - **Python server + Python client dalam satu proses**: BERHASIL.
- Kesimpulan: **koneksi TCP keluar dari proses JVM dicegat sandbox**, apa pun tujuannya — termasuk loopback ke daemon Gradle sendiri. Koneksi TCP dari proses Python tidak dicegat. Loopback kernel sendiri sehat.
- `Unexpected type tag 109` = byte `m` (109) = huruf pertama `muse: Other TCP connections...`. Rantai sebab-akibat lengkap dan konsisten.
- Efek samping kecil di log daemon saat shutdown (`IllegalStateException: Cannot start managing file contention because this handler has been closed` di `PersistentDaemonRegistry.remove`) — itu hanya gejala daemon yang dimatikan paksa setelah client gagal, bukan penyebab.

### 4.4 Yang TIDAK sempat teruji
Karena kegagalan terjadi sebelum konfigurasi proyek selesai, belum teruji: unduh dependensi (AGP 8.5.2, Kotlin 2.0.20, dsb. dari Google/Maven Central — butuh proxy yang saat ini tidak terbaca Gradle karena masalah home `/root/.gradle` vs `/home/hatch/.gradle`), kompilasi Kotlin, dexing, maupun pembuatan APK debug. **Tidak ada APK yang dihasilkan.**

---

## 5. Yang sudah terpasang dan bisa dipakai ulang saat retry

| Komponen | Lokasi | Status |
|---|---|---|
| JDK Temurin 17.0.21.1 | `~/workspace/tools/jdk-17/jdk-17/` (+ tarball di sebelahnya) | Berfungsi (`java -version` OK) |
| Android SDK (platform 35, build-tools 35.0.0, platform-tools 37.0.1, lisensi diterima) | `~/workspace/tools/android-sdk/` | Lengkap, terverifikasi via `sdkmanager --list_installed` |
| Gradle 8.14.3 (biner lokal, = versi wrapper) | `~/workspace/tools/gradle-8.14.3/bin/gradle` | Berfungsi (`gradle --version` OK) |
| Salinan repo untuk build-test | `~/workspace/build-test/muse-multi-copy/` | Utuh, repo asli tidak tersentuh |
| Log build | `/tmp/build-debug.log`, `/tmp/build-debug2.log`, `/tmp/build-nodaemon.log`, `/tmp/build-stack.log`, `/tmp/build-info.log` | Tersimpan (ephemeral, `/tmp`) |
| Log daemon | `/root/.gradle/daemon/8.14.3/daemon-*.out.log` | Tersimpan |

## 6. Langkah retry (setelah user mengubah `other_tcp` ke Ask)

1. Jalankan ulang `assembleDebug` di `~/workspace/build-test/muse-multi-copy/` dengan Gradle lokal + `JAVA_HOME`/`ANDROID_HOME` di atas.
2. Kalau unduhan dependensi gagal karena proxy, salin `gradle.properties` berisi setting proxy egress ke `/root/.gradle/gradle.properties` (Gradle home efektif proses root), atau set `GRADLE_USER_HOME=/home/hatch/.gradle`.
3. Kalau daemon mati OOM (RAM bebas hanya ~300–550 MB), turunkan `-Xmx` di `org.gradle.jvmargs` (proyek: 1536m) dan/atau bebaskan RAM sebelum build.
4. Hanya nyatakan MUNGKIN kalau `assembleDebug` selesai dengan `BUILD SUCCESSFUL` dan APK debug benar-benar ada di `app/build/outputs/apk/debug/`. Jangan jalankan `assembleRelease` dan jangan sentuh keystore.
