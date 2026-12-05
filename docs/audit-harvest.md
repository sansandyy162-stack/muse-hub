# Audit Harvest — Circle-Muse v0.28–v0.36 → Muse Hub

**Sumber:** repo lokal `~/workspace/muse-multi-account/` (Circle-Muse, privat),
commit terakhir `eafc991` — "Android v0.36: relay realtime Tahap 1 + hop
tersembunyi B2 + build diagnostik" (4 Des 2026).
**Tanggal audit:** 5 Des 2026.
**Tujuan:** memanen HANYA bagian yang terbukti jalan di v0.28–v0.36 untuk
dibawa ke proyek baru `~/workspace/muse-hub/`.

## Aturan panen (mengikat)

- **TIDAK dibawa: kode relay DOM-bridge lama** — sumber bug v0.36. Yang
  dikecualikan penuh: `RelayLogic.kt`, `RELAY_JS` + `RelayBridge` di
  `MuseActivity.kt`, controller relay di `MainActivity.kt`, dan kontrak
  broadcast relay (`ACTION_RELAY_RESULT` / `ACTION_RELAY_PARTIAL` /
  `ACTION_RELAY_CANCEL`). Relay di Muse Hub dibangun ulang dari nol
  lewat jalur protokol native (GraphQL + WebSocket), WebView hanya cadangan.
- Model data ruang (`RoomStore.kt`) dicatat di §7 hanya sebagai referensi
  bentuk penyimpanan — BUKAN sebagai kode relay yang dibawa.
- **Tidak ada nilai kredensial/secret apa pun di file ini.** Nama secret
  GitHub hanya disebut namanya, bukan nilainya. Sidik jari sertifikat
  disertakan karena itu data publik (tertera di README repo sumber).
- "Terbukti jalan" = terverifikasi tes live di HP user dan/atau harness
  99/99 (`harness/test.mjs`, v0.36). Hal yang rapuh terhadap perubahan
  muse.ai ditandai ⚠️ di tiap bagian.

---

## 1. Signing / keystore

### 1.1 Keystore baru (v0.29+)

- Keystore dibuat 1 Des 2026 setelah password keystore lama hilang dan
  tidak bisa dipulihkan. Konsekuensi yang tercatat: update v0.28 → v0.29
  TIDAK bisa menimpa — user harus uninstall v0.28, install v0.29, login
  ulang semua akun sekali; update v0.30+ menimpa normal lagi.
- Spesifikasi tercatat di README repo sumber: **RSA 2048, CN=Mas Dien,
  alias `circle-muse`, berlaku s.d. 25 Nov 2056**, sidik jari sertifikat
  SHA-256 `ED:E1:82:C3:94:B8:78:15:A5:7D:19:C8:AF:92:C1:F3:E2:75:89:4C:89:96:7B:57:3C:6D:5E:14:12:8C:8C:26`.
- File lokal (bukan di repo, chmod 0600):
  `~/workspace/secure/circle-muse-release.keystore` +
  `~/workspace/secure/circle-muse-keystore.properties`.
  File lama `~/workspace/secure/muse-multi-account-release.keystore`
  disimpan sebagai arsip (keystore ≤ v0.28, password hilang).
- **Untuk Muse Hub:** keystore yang sama dipakai lagi (supaya APK Muse Hub
  bisa menimpa instalasi Circle-Muse tanpa kehilangan login), ATAU dibuat
  keystore baru dengan konsekuensi yang sama seperti di atas (uninstall +
  login ulang sekali). Keputusan ada di user — jangan diam-diam ganti
  keystore.

### 1.2 Pola `app/build.gradle` (yang dibawa)

```groovy
def keystorePropertiesFile = rootProject.file("keystore.properties")
def keystoreProperties = new Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(new FileInputStream(keystorePropertiesFile))
}
signingConfigs {
    release {
        storeFile = keystoreProperties["storeFile"] ? rootProject.file(keystoreProperties["storeFile"]) : null
        storePassword = keystoreProperties["storePassword"]
        keyAlias = keystoreProperties["keyAlias"]
        keyPassword = keystoreProperties["keyPassword"]
    }
}
buildTypes {
    release {
        minifyEnabled = false
        buildConfigField("boolean", "DIAGNOSTIC", "false")
        if (keystorePropertiesFile.exists()) { signingConfig = signingConfigs.release }
    }
    debug { buildConfigField("boolean", "DIAGNOSTIC", "false") }
    diagnostic {   // v0.36, lihat §7.5
        initWith buildTypes.release
        buildConfigField("boolean", "DIAGNOSTIC", "true")
    }
}
```

- Kunci pola: `keystore.properties` + file keystore ditulis workflow di
  **root repo**, bukan di `app/`; kalau file tidak ada (build lokal),
  release dibangun **unsigned** — tidak pernah gagal build karena
  keystore tidak ada.
- `buildFeatures.buildConfig = true` (AGP 8+ tidak men-generate
  `BuildConfig` secara default; dipakai `UpdateChecker` + banner versi).
- Konfigurasi build v0.36: `namespace`/`applicationId`
  `com.masdien.musemulti`, `compileSdk 35`, `minSdk 28`, `targetSdk 35`,
  `versionCode 36`, `versionName "0.36"`, Java/Kotlin 17.
  **minSdk 28 adalah batas bawah `WebView.setDataDirectorySuffix()`**
  (§4) — jangan turunkan kalau pola isolasi §4 dipakai.

### 1.3 Pola GitHub Actions `.github/workflows/build-apk.yml` (yang dibawa)

- Trigger: `workflow_dispatch` + push ke `main` dengan perubahan di
  `app/**`, `build.gradle`, `settings.gradle`, workflow itu sendiri.
- Runner `ubuntu-latest`, Java 17 Temurin; paket SDK diinstal langsung
  via sdkmanager (`platforms;android-35`, `build-tools;35.0.0`) karena
  `setup-android@v3` rusak di SDK modern.
- Keystore didekode dari Secrets ke root repo saat build:

```yaml
- name: Decode release keystore
  env:
    KEYSTORE_BASE64: ${{ secrets.ANDROID_KEYSTORE_BASE64 }}
  run: |
    echo "$KEYSTORE_BASE64" | base64 -d > release.keystore
    cat > keystore.properties << 'EOF'
    storeFile=release.keystore
    storePassword=${{ secrets.ANDROID_KEYSTORE_PASSWORD }}
    keyAlias=${{ secrets.ANDROID_KEY_ALIAS }}
    keyPassword=${{ secrets.ANDROID_KEY_PASSWORD }}
    EOF
- name: Build release APK
  run: ./gradlew assembleRelease --no-daemon
- name: Upload APK artifact
  uses: actions/upload-artifact@v4
  with:
    name: MuseMultiAccount-apk
    path: app/build/outputs/apk/release/app-release.apk
```

- Empat nama secret (nilai TIDAK dicatat di sini):
  `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`,
  `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
- ⚠️ Catatan audit: komentar di workflow menyebut backup keystore di
  `~/workspace/secure/muse-multi-account-release.keystore` — itu
  **komentar basi**; file keystore baru yang benar adalah
  `circle-muse-release.keystore` (§1.1). Perbaiki komentarnya saat
  menyalin workflow ke Muse Hub.

### 1.4 Verifikasi sertifikat APK (pelajaran yang dibawa)

- Jangan percaya parser signing-block tulisan tangan — pernah berulang
  kali memberi sidik jari yang salah (build v0.19, v0.21, v0.22).
- Metode yang benar (tersimpan di `harness/apk_cert.py`): ekstrak
  sertifikat DER dari signing block lalu parse dengan
  `openssl x509`. Selalu validasi metode dengan kontrol yang diketahui:
  APK v0.21 yang sidik jarinya
  `42:98:71:A9:31:10:28:AD:53:37:60:12:98:26:B9:9A:61:53:89:B2:CB:2A:55:88:9C:1A:2A:CE:F0:47:03:A7`.
  Kalau metode memberi sidik jari berbeda untuk v0.21, metodenya yang
  salah, bukan APK-nya.

---

## 2. Baca token — Server Action `fetchSubscriptionAction`

File: `app/src/main/java/com/masdien/musemulti/MuseActivity.kt`
(konstanta `TOKEN_JS`, `TokenBridge`, `startTokenCheck()`,
`requestTokenCheck()`), `DashboardStore.kt` (penyimpanan),
`MainActivity.kt` (render bar token).

### 2.1 Jalur utama: Server Action (v0.28, dikeraskan v0.30)

muse.ai dibangun di Next.js. Panel Usage yang sama disajikan lewat
Server Action: **POST ke `/` dengan header `Next-Action`** mengembalikan
teks RSC yang memuat objek `"subscription"` lengkap (persen weekly,
reset, plan, token tambahan). **Tidak perlu membuka menu Settings sama
sekali.**

Pola pemanggilan (di `fetchQuotaDirect(isManual)` dalam `TOKEN_JS`):

```js
rawFetch('/', {
  method: 'POST',
  credentials: 'include',
  headers: {
    'Accept': 'text/x-component',
    'Content-Type': 'text/plain;charset=UTF-8',
    'Next-Action': actionId
  },
  body: JSON.stringify([{ includeAgreement: false }])
});
```

- ⚠️ `rawFetch` = `window.__museRawFetch`, yaitu `fetch` asli yang
  disimpan SEBELUM `TOKEN_JS` membungkus `window.fetch` untuk
  intersepsi `/api/session` (§2.5). Server Action HARUS memakai fetch
  asli, bukan yang terbungkus.
- Respons bukan-OK → tahap `sa_http_<kode>`; tidak ada objek
  subscription → `sa_no_subscription`; fetch melempar → `sa_fetch_error`;
  timeout 15 detik → `sa_timeout`; berhasil → `sa_ok`.
- Dua panggilan bersamaan (auto-sync + "Cek token" manual) **berbagi
  satu promise** lewat guard `window.__museQuotaFetching` /
  `window.__museQuotaPromise` — dulu panggilan kedua langsung gagal dan
  jatuh ke DOM padahal SA sedang jalan.
- Auto-sync senyap: sekali per halaman, ~1,5 detik setelah load
  (`setTimeout(..., 1500)`, sekali saja via
  `window.__museInitialSyncScheduled`) — bar token terisi tanpa menekan
  tombol.
- Kalau SA berhasil SETELAH timer DOM mendahului: hentikan mesin DOM +
  tutup menu yang sempat terbuka (`dismissUi()` = kirim Escape
  keydown/keyup 2x) + tampilkan toast sukses.

### 2.2 Resolusi `actionId` saat runtime (v0.30)

`resolveSubscriptionActionId()` — ID dicari dari bundle JS, bukan
ditebak:

1. Pindai maksimal **12 bundle pertama** `script[src*="/_next/static/"]`
   (pakai `rawFetch` + `cache: 'force-cache'`), berurutan, berhenti saat
   ketemu.
2. Pola UTAMA (ala proyek referensi): ID hex 40–42 karakter dalam tanda
   kutip yang berada tepat SEBELUM `"fetchSubscriptionAction"` (dalam
   ~120 karakter sesudahnya, tanpa titik-koma):
   `/["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"/`
   Pola lama (ambil hex terakhir dalam 4000 karakter ke belakang)
   terbukti salah ambil hash chunk lain → POST SA gagal diam-diam.
3. Fallback terakhir: ID hardcode
   `406cd44441421b58cea8309747129141947de9f499` (variabel
   `FALLBACK_SUB_ACTION_ID` di `TOKEN_JS`). ⚠️ ID ini bisa basi saat
   muse.ai redeploy — resolusi runtime yang utama.
4. Hasil di-cache di `window.__museSubActionId`.

### 2.3 Parse respons RSC

`parseRscText(text)`:

- Kalau teks tidak mengandung `"subscription"` → null.
- Pecah per baris; tiap baris buang prefix `n:` (kolom `:` di posisi
  ≤ 4), `JSON.parse` sisanya, lalu `findSubscriptionIn(parsed, 0)` —
  rekursif sampai kedalaman 4, mencari key `subscription` yang
  bernilai objek.
- Fallback kalau parse per baris gagal: `extractBalancedJson` — cari
  `{` pertama sesudah `"subscription":` lalu hitung kurung seimbang
  dengan memperhatikan string/escape, lalu `JSON.parse`.

`parseSubscriptionObject(sub)` — field yang dibaca (semua best-effort,
dengan validasi rentang):

| Sumber di objek | Hasil |
|---|---|
| `usage.percentUsed` (number) atau `usageRowValueLabel` ("46%") | `usedPct` → `remainingPct = 100 - usedPct` (validasi 0–100) |
| `statusSubtitle` ("Weekly limit resets on …") atau `usage.resetsAt` (epoch detik) | `resetText` ("Reset Kamis 09:47" / "Reset Dec 4") |
| `usageRowLabel` atau `tier.name` | `plan` (buang suffix " plan", kapitalisasi awal) |
| `topupRowValueLabel` ("1% used (29B tokens left)") atau `topupTotal`/`topupBalance` | `additionalText` + `extraUsedPct` |
| `usage.unlimited` / `sub.unlimited` / kata "unlimited" di label | `unlimited` → tampil "Tanpa batas" |

Return null kalau `weeklyPct` dan `addPct` dua-duanya null dan bukan
unlimited — artinya objek ketemu tapi tidak ada data token.

### 2.4 Jalur fallback DOM (v0.27) — hanya kalau SA gagal

`__museRequestTokenCheck()`: coba SA dulu (timeout 15 dtk); kalau gagal
→ `startDomCheck()` → mesin fase dengan polling + timeout per fase:

| Fase | Aksi | Timeout |
|---|---|---|
| 0 | Cari + klik pintu masuk Settings | 8 dtk |
| 1 | Cari + klik item Settings di menu | 6 dtk |
| 2 | Cari + klik tab General/Umum | 5 dtk |
| 3 | Tunggu dialog Usage terbaca | 10 dtk |

Total terburuk ~29 dtk — masih di dalam watchdog Kotlin 45 dtk (§2.6).
Urutan kandidat pintu masuk fase 0: (1) tombol `more` di dock bawah
(`[data-testid="hatch-dock-more"]`); (2) tombol yang `aria-label`-nya
persis `Settings` / `設定` / `设置`; (3) substring testid dock/more;
(4) ikon paling kanan di bar bawah; (5) tombol profil. Satu klik dua
cara (`press(el)`): `el.click()` dulu, kalau error kirim event mouse
sintetis (mousedown + mouseup + click) di titik tengah elemen —
WebView Android tidak punya CDP, ini padanannya.
Pesan tahap kegagalan DOM: `dom_entry_missing`, `dom_menu_closed`,
`dom_dialog_no_data` (dialog terbuka tapi tidak ada data).
⚠️ Jalur ini yang paling rapuh terhadap perubahan DOM muse.ai — di
Muse Hub, jalur ini HANYA cadangan; jalur utama tetap Server Action,
dan jangka panjang diganti protokol native.

### 2.5 Intersepsi fetch untuk status sesi (v0.28)

Bersamaan dengan `TOKEN_JS`, `window.fetch` dibungkus secara
**pass-through penuh** — request tidak diubah/diblokir sama sekali;
hanya respons yang URL-nya mengandung `/api/session` yang di-clone
lalu dibaca JSON-nya:

```js
window.__museRawFetch = window.fetch.bind(window);
window.fetch = function() {
  var p = window.__museRawFetch.apply(window, arguments);
  if (url.indexOf('/api/session') !== -1) {
    p.then(function(res) {
      res.clone().json().then(function(d) {
        // parseSessionResponse(res.status, d) -> {vmState, vmName, expired}
        // expired = (status === 401)
        sendSessionStatus(...); // dedupe per key, kirim ke MuseAccountBridge
      });
    });
  }
  return p;
};
```

- `vm_state`/`vm_name` dibaca dari field `vm_state`/`vm_name` (atau
  `status` sebagai fallback `vm_state`); **401 = sesi kedaluwarsa**.
- Hasil dikirim lewat bridge `MuseAccountBridge.onSessionStatus` →
  `DashboardStore.setSessionStatus` → broadcast `notifyAccountChanged`.
- Deteksi nama akun: `parseIdentityTitle(document.title)` dengan regex
  `/Chat\s*[—\-]\s*(.+)$/i` (bukan sekadar "Muse"); fallback elemen
  identity di panel status (`[data-testid*="identity"]` dsb.).
  ⚠️ Perubahan `document.title` TIDAK memicu MutationObserver body
  (title ada di `<head>`) — perbaikan BUG 8 (v0.35): observer langsung
  di elemen `<title>` + cek berkala tiap 400 ms di `tick()`.
  Nama MANUAL user tidak pernah diganti oleh ini (hanya subtitle).

### 2.6 Sisi Kotlin: `TokenBridge` + watchdog

```kotlin
@JavascriptInterface
fun onTokenFound(remainingPct: Int, resetText: String, extraText: String,
                 isUsagePage: Boolean, planName: String = "")
@JavascriptInterface
fun onTokenStage(stage: String)          // sa_*, dom_* — untuk pesan spesifik
@JavascriptInterface
fun onTokenCheckSucceeded()              // SA ok tapi toast belum tampil (dedupe)
@JavascriptInterface
fun onTokenDomFallback()                 // SA gagal -> alur DOM mulai
```

- `onTokenFound`: `remainingPct` di-coerce ke -1..100; dedupe terhadap
  nilai tersimpan (tulis hanya kalau berubah); simpan via
  `DashboardStore.saveToken` (commit sinkron + JSON, §2.7); kalau
  berubah → `notifyTokenChanged` (broadcast bawa nilai baru);
  matikan watchdog kalau "Cek token" aktif; toast sukses
  `"Token <nama>: sisa X%"` (atau `"Token <nama>: tanpa batas"`)
  HANYA kalau pembacaan dari dialog Usage (`isUsagePage`) dan angka
  valid — auto-sync senyap tidak pernah memunculkan toast.
- `startTokenCheck()` (dipicu intent `EXTRA_USAGE=true` dari dashboard
  atau `tokenCheckPending` di `onPageFinished`): toast "Mengecek
  token…", watchdog **45 detik** dengan pesan SPESIFIK per tahap
  terakhir (`dom_dialog_no_data` / `dom_entry_missing` /
  `dom_menu_closed` / `sa_*` / generik "buka sendiri Settings →
  General").
- `requestTokenCheck()`: `evaluateJavascript` itu async — cek dulu
  `typeof window.__museRequestTokenCheck === 'function'`, ulang sampai
  5x tiap 800 ms; kalau tetap tidak ada, inject ulang `TOKEN_JS` lalu
  panggil. (Bug v0.24: panggilan langsung setelah inject bisa no-op.)

### 2.7 Penyimpanan token lintas proses (pelajaran bug v0.30)

`DashboardStore.TokenInfo(remainingPct, resetText, extraText, checkedAt, planName)`;
`remainingPct = -1` berarti belum pernah terbaca — **jangan tampilkan
angka palsu**. Key prefs `"token_<slotId>"` =
`"remainingPct|resetText|extraText|checkedAt|planName"`.

**Akar bug yang ditemukan tes live 3 Des:** `SharedPreferences`
di-cache PER PROSES. Proses akun (`:acc_*`) menulis token baru ke
disk (commit sinkron), tapi proses dashboard TIDAK PERNAH me-reload
file itu — `refresh()` tetap membaca angka lama. Perbaikan v0.29
(commit + broadcast + refresh) tidak cukup. Perbaikan dua lapis (v0.30,
yang dibawa):

1. Nilai baru dikirim lewat **extras broadcast**
   `ACTION_DASHBOARD_CHANGED` (`KIND_TOKEN`) — `MainActivity`
   menyimpannya di map `tokenOverrides` dan menerapkannya langsung ke
   state UI saat itu juga, tanpa membaca ulang prefs.
2. Token JUGA ditulis ke **file JSON kecil per slot**
   (`filesDir/dashboard/token_<slotId>.json`, tulis atomik tmp+rename)
   dan `getToken()` membacanya segar dari disk tiap kali, dengan prefs
   sebagai fallback; yang lebih baru (`checkedAt`) yang menang.
   Pola yang sama untuk info akun (`acct_<slotId>.json`) dan statistik
   (`stat_<slotId>.json`, v0.35).

JANGAN pakai `MODE_MULTI_PROCESS` (deprecated, tidak bisa diandalkan).
`filesDir` dipakai bersama semua proses aplikasi (UID sama) — file di
sini terlihat proses akun maupun proses dashboard.

### 2.8 Render bar token di dashboard (`MainActivity.kt`)

`tokenFor(slotId)` = utamakan `tokenOverrides` (extras broadcast),
kalau tidak ada baca segar via `DashboardStore.getToken`. Warna bar
(dua tempat render — kotak detail ~baris 1991 dan kartu ~baris 2591,
ambang sama):

- `remainingPct > 50` → hijau (`R.color.token_good`)
- `>= 20` → kuning (`R.color.token_warn`)
- `< 20` → merah (`R.color.discord_red`, digelapkan ke `#C81E42` supaya
  kontras teks putih ≥ 4,5:1)
- `remainingPct < 0` → teks "Token: belum terbaca — ketuk Cek token
  di bawah" (tanpa bar palsu)

Baris "Weekly": `"<used>% used • <resetText>"` dengan progress
`remainingPct`. Baris "Additional": progress `100 - extraUsedPct`
(warna blurple); kalau `extraText` mengandung "Tanpa batas" / "Never
expires" → judul "Additional • Permanen".
**Catatan untuk Muse Hub:** tampilan kartu yang diputus user 5 Des
(2026) adalah token free = **sisa dalam %**, token tambahan = **jumlah
pemakaian dari total token tambahan** — render di atas sudah menyediakan
kedua angka itu (`remainingPct` dan `extraUsedPct` + `extraText`).

---

## 3. Deteksi notifikasi live — MutationObserver + polling

File: `MuseActivity.kt` (konstanta `NOTIFY_JS`, `NotifyBridge`),
`NotificationHelper.kt`, `BadgeHelper.kt`, `DashboardStore.recordReply`.

### 3.1 `NOTIFY_JS` — mesin deteksi "Muse selesai menjawab"

Di-inject di setiap `onPageFinished` (guard `window.__museNotifyBridge`
supaya sekali per dokumen; listener menempel di `document` jadi tetap
jalan walau muse.ai pindah halaman ala SPA).

**Pelajaran dari v0.15/v0.16 (keduanya gagal total di HP user):**
deteksi lama menebak-nebak struktur DOM muse.ai (selector tombol Stop
dan selector balasan asisten) — ternyata keduanya tidak cocok dengan
halaman aslinya. **v0.17 tidak lagi menebak DOM.** Sinyal utamanya
adalah pertumbuhan teks halaman itu sendiri.

State machine (variabel di dalam IIFE):

```js
var generating = false, stopSeen = false, lastLen = 0;
var stableChecks = 0, growthChecks = 0, initialized = false;
```

- `rootTextLen()` = panjang `innerText` dari `document.querySelector('main')`
  atau `document.body` (fallback).
- `stopPresent()` = ada elemen dengan `aria-label`/`title` mengandung
  Stop/Berhenti/Hentikan (case-insensitive), ATAU tombol yang teksnya
  persis `stop` / `berhenti` / `hentikan` / `stop generating` / `batalkan`.
- `check()` (tiap tick):
  - Cek pertama: catat panjang teks awal saja.
  - Tombol Stop terlihat → `generating = true`, `stopSeen = true`,
    panggil `onReplyStarted()` (sekali, via flag `startedNotified`).
  - `generating && stopSeen` lalu tombol Stop hilang → `finish()`
    langsung, tanpa menunggu stabilisasi.
  - Teks tumbuh: update `lastLen`; kalau tumbuh **> 20 karakter dalam
    2 cek berurutan** → `generating = true` + `onReplyStarted()`
    (menangkap streaming tanpa tombol Stop; render malas / perubahan
    kecil tidak dikira balasan baru).
  - Teks menyusut → reset `stableChecks` (navigasi / render ulang).
  - `generating` dan teks stabil **2 cek** → `finish()` (~3 detik pada
    interval 1,5 dtk).
- `finish()`: reset state, panggil
  `MuseNotifyBridge.onReplyFinished(lastReplyText().slice(0, 140))`.
  `lastReplyText()` mengambil teks balasan asisten TERAKHIR yang
  panjangnya > 10 karakter dari selector
  `[data-message-author-role="assistant"]` / `[data-role="assistant"]` /
  `[class*="assistant"]`; kalau tidak ketemu → string kosong (notif
  tetap tampil dengan teks default).
- Pengawas ganda:
  - **Utama:** `new MutationObserver(checkThrottled).observe(document.body,
    { childList: true, subtree: true, characterData: true })` dengan
    throttle max 1x per 500 ms (supaya `innerText` tidak dihitung tiap
    mutasi — v0.36: MutationObserver sebagai detektor utama, ~0 beban
    saat idle).
  - **Jaring pengaman:** `setInterval(check, 1500)`.

Terbukti jalan: notifikasi live terverifikasi di HP user sejak v0.19
("Notif beneran muncul pas live", 2 Des 2026).

### 3.2 Sisi Kotlin: `NotifyBridge.onReplyFinished(snippet)`

```kotlin
if (relayActive) return            // balasan relay TIDAK dinotifikasi
val slotId = ... // dari class activity (AccountRegistry)
DashboardStore.recordReply(this, slotId, markUnread = !isForeground)
BadgeHelper.syncBadge(this)
if (isForeground) return           // user sedang melihat sesi ini
if (DashboardStore.getStats(this, slotId).muted) return
NotificationHelper.notifyReplyDone(this, displayName, slotIndex, snippet, activityClass)
```

- Statistik selalu dicatat; `unread` hanya naik kalau user TIDAK sedang
  melihat sesi itu. Akun yang dibisukan tetap menghitung statistik tapi
  tidak memunculkan notifikasi.
- `recordReply`: `repliesToday` +1 (dengan rollover tanggal),
  `unread` +1 kalau `markUnread`.

### 3.3 `NotificationHelper.kt` — notifikasi per akun

- Channel `muse_reply_done` ("Muse selesai menjawab"),
  `IMPORTANCE_DEFAULT`, dibuat sekali via `ensureChannel()`; kalau user
  mematikan channel di Pengaturan HP, notif tidak tampil sampai
  dihidupkan lagi.
- Satu notifikasi per akun, ID = `1000 + slotIndex` (tiap akun tidak
  saling menimpa). Judul = nama akun, isi = cuplikan baris pertama
  jawaban (atau "Muse selesai menjawab"), `BigTextStyle`, tap →
  `Intent` ke activity akun itu dengan
  `FLAG_ACTIVITY_REORDER_TO_FRONT`, `PendingIntent` per `slotIndex`
  (request code berbeda), grup `muse_replies`, `autoCancel`.
- Ikon besar: drawable `ic_notification_large` (mark "M") dirender
  jadi Bitmap 192px (`largeIconBitmap()`); gagal render → notif tetap
  tampil dengan small icon saja. Dipakai API framework langsung (tanpa
  androidx.core) supaya tidak menambah dependensi.
- Izin `POST_NOTIFICATIONS` (Android 13+) diminta sekali di
  `MainActivity.onCreate`; kalau ditolak, aplikasi tetap jalan, cuma
  tidak ada notif.

### 3.4 `BadgeHelper.kt` — badge angka di ikon launcher

- Jalur standar Android (API 26+; dipakai One UI Samsung di Android
  8+): launcher menampilkan badge dari **notifikasi aktif** aplikasi.
  Karena itu badge dijaga lewat satu notifikasi ringkasan (ID 999)
  yang membawa `setNumber(total belum dibaca)`.
- Notifikasi ringkasan: channel `muse_badge` ("Belum dibaca"),
  `IMPORTANCE_LOW` (tanpa bunyi/getar), `ongoing` (tidak bisa
  di-swipe), tap → dashboard; total 0 → notifikasi dicabut (badge
  hilang). Notifikasi per akun digabung dalam satu grup
  (`GROUP_KEY = "muse_replies"`) dengan ringkasan ini sebagai group
  summary.
- Hitungan = total unread dari akun yang TIDAK dibisukan.
- Yang TIDAK dipakai: legacy Samsung BadgeProvider
  (`com.sec.android.provider.badge`) — pra-Android 8, butuh izin
  tambahan, diabaikan One UI di API 28+.
- Dipanggil dari: `NotifyBridge.onReplyFinished` (sesudah recordReply),
  `MuseActivity.onResume` (sesudah markOpened), `MainActivity.refresh()`.

---

## 4. Isolasi sesi — 1 akun = 1 proses + 1 data dir

File: `app/src/main/AndroidManifest.xml`, `MuseApplication.kt`,
`MuseActivity.kt` (subclass di akhir file), `AccountRegistry.kt`,
`SessionProbe.kt`.

### 4.1 Manifest — satu activity per akun, satu proses per activity

```xml
<activity android:name=".MuseDhyActivity"
    android:configChanges="orientation|screenSize|keyboardHidden"
    android:exported="false"
    android:process=":acc_dhy" />
<!-- ... pola sama untuk acc_elio, acc_myon, acc_04 s.d. acc_10 -->
```

- **WAJIB beda class, bukan activity-alias.** `MainActivity` memakai
  `FLAG_ACTIVITY_REORDER_TO_FRONT`, dan Android mencocokkan activity
  yang sudah jalan lewat "real activity" (class target), bukan alias.
  Kalau semua akun berbagi satu class, tap "Dhy" malah memajukan
  instance Elio yang sudah kebuka duluan (bug 1 Des 16:24).
- 10 slot disiapkan di awal karena proses Android hanya bisa
  dideklarasikan di Manifest — slot tidak bisa dibuat sambil jalan.
  Kalau butuh > 10, tambah slot di `AccountRegistry` + Manifest + satu
  subclass di `MuseActivity.kt`.
- `configChanges="orientation|screenSize|keyboardHidden"` supaya
  rotasi tidak me-restart WebView.
- Proses utama (launcher, `MainActivity`) **TIDAK BOLEH membuat
  WebView** — tidak punya suffix (§4.2).

### 4.2 `MuseApplication.kt` — `setDataDirectorySuffix()`

```kotlin
class MuseApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val suffix = suffixForProcess(Application.getProcessName())
            if (suffix != null) WebView.setDataDirectorySuffix(suffix)
        }
    }
    private fun suffixForProcess(processName: String?): String? {
        val suffix = processName.substringAfter(":", "")
        return if (suffix.startsWith("acc_")) suffix else null
    }
}
```

- Dipanggil di SETIAP proses (utama + tiap `:acc_*`).
- `setDataDirectorySuffix()` HARUS dipanggil sebelum WebView pertama
  dibuat di proses itu, dan cuma bisa sekali per proses. Karena tiap
  akun jalan di proses sendiri, tiap proses dapat suffix sendiri →
  cookie, cache, localStorage, dan IndexedDB kepisah di folder
  `app_webview_<suffix>/` masing-masing.
- Proses utama tidak punya `":"` → suffix null → tidak set apa-apa dan
  tidak pernah membuat WebView.

### 4.3 `AccountRegistry.kt` — daftar slot

```kotlin
object AccountRegistry {
    data class Slot(val id: String, val defaultName: String,
                    val activity: Class<out MuseActivity>)
    val slots = listOf(
        Slot("acc_dhy", "Dhy", MuseDhyActivity::class.java),
        Slot("acc_elio", "Elio", MuseElioActivity::class.java),
        Slot("acc_myon", "Myon", MuseMyonActivity::class.java),
        Slot("acc_04", "Akun 4", MuseAcc04Activity::class.java),
        // ... s.d. acc_10
    )
    fun slotById(id: String): Slot? = slots.firstOrNull { it.id == id }
}
```

- 3 slot pertama memakai suffix lama (`acc_dhy` / `acc_elio` /
  `acc_myon`) supaya sesi yang sudah login di v0.1/v0.2 tidak hilang.
- Subclass di akhir `MuseActivity.kt` (satu baris per akun):
  `class MuseDhyActivity : MuseActivity()` dst.

### 4.4 `SessionProbe.kt` — probe keadaan sesi nyata (tab Sesi, v0.29)

- **"Warm di RAM":** `warmSlotIds()` — `ActivityManager
  .getRunningAppProcesses()`, filter nama proses yang mengandung
  `":acc_*"`. Proses milik aplikasi sendiri selalu terlihat di sini.
  Best-effort: kalau Android sudah mematikan prosesnya, akun itu tidak
  lagi warm.
- **"Cookie tersimpan":** `hasCookies(slotId)` — buka file
  `app_webview_<slotId>/Default/Cookies` (SQLite) **read-only**, hitung
  `SELECT COUNT(*) FROM cookies WHERE host_key LIKE '%muse.ai%'`.
  Kalau query gagal (DB dikunci proses akun yang hidup) → fallback:
  file ada dan tidak kosong = cookie tersimpan. Membuka read-only tidak
  mengubah apa pun dan tidak mengganggu proses akun.
- **Tutup sesi hangat:** `requestCloseSession(slotId)` /
  `requestCloseAllSessions()` mengirim broadcast
  `ACTION_CLOSE_SESSION` (+ extra `slot_id` / `close_all`).
  `MuseActivity` mendaftarkan receiver-nya di `onCreate` (bukan
  onResume) supaya sesi yang sedang di-background pun menerima lalu
  `finish()` — WebView ikut di-destroy di `onDestroy`, RAM lepas,
  cookie login tetap tersimpan.
- `webViewVersion()`: versi engine WebView terpasang
  (`WebView.getCurrentWebViewPackage()?.versionName`).

### 4.5 Perilaku lifecycle terkait isolasi (di `MuseActivity.kt`)

- `onPageFinished`: heuristik URL saja untuk status login terakhir
  diketahui — URL mengandung `login`/`signin`/`sign-in`/`/auth` →
  `DashboardStore.setLoggedIn(slot, false)`, selain itu true.
  Status login bersifat TERAKHIR DIKETAHUI, bukan cek live: tidak ada
  WebView yang dibangunkan di background (boros baterai).
- `onResume`: kalau slot akun ini sudah tidak ada di `AccountStore`
  (dihapus dari menu utama selagi sesinya kebuka di belakang) →
  `finish()`; lalu `DashboardStore.markOpened()` (unread=0,
  `lastOpenedAt`, `openCount` naik hanya kalau pembukaan sebelumnya
  sudah > 60 dtk lalu — supaya rotasi layar tidak menggelembungkan
  hitungan); `BadgeHelper.syncBadge()`; segarkan label tombol switch.
- `onPause`: akumulasi durasi sesi (`addSessionSeconds`) + **flush
  cookie ke disk** (`CookieManager.getInstance().flush()`) setiap kali
  sesi ditinggalkan, supaya login tidak hilang kalau proses dimatikan
  Android.
- `onDestroy`: unregister receiver; `webView.destroy()`. Switch akun
  memakai `REORDER_TO_FRONT` sehingga activity/proses tetap hidup di
  background dan `onDestroy` tidak terpanggil saat switch.
- `onBackPressed`: `webView.canGoBack()` → `goBack()`, kalau tidak bisa
  → `super.onBackPressed()`.

---

## 5. Download blob:/data: ke Downloads

File: `MuseActivity.kt` (`setDownloadListener`,
`onDownloadRequested()`, `startDownload()`, `saveBytesToDownloads()`,
`sanitizeFilename()`, `DownloadBridge`, konstanta
`DOWNLOAD_BRIDGE_JS`).

### 5.1 Tiga jalur download (di `onDownloadRequested`)

| URL | Jalur |
|---|---|
| `blob:` | Ambil isi lewat JS di halaman → kirim base64 lewat bridge (§5.2). DownloadManager tidak bisa mengambil URL `blob:`. |
| `data:` | Isinya sudah ada di URL (base64) → decode langsung di Kotlin, simpan via `saveBytesToDownloads`. |
| `http(s):` | `DownloadManager` (§5.3). |
| Selain itu | Toast "File ini tidak bisa di-download dari aplikasi". |

### 5.2 Jalur `blob:` — `DOWNLOAD_BRIDGE_JS` + `DownloadBridge`

Di-inject di setiap `onPageFinished` (guard `window.__museDownloadBridge`):

```js
// 1) Catat anchor terakhir yang diklik (untuk nama file asli):
document.addEventListener('click', function(e) {
  var a = e.target.closest('a');
  if (a) window.__lastAnchor = { href: a.getAttribute('href') || '',
                                 download: a.getAttribute('download') || '' };
}, true);
// 2) Tangkap klik link blob: (capture phase, sebelum handler lain)
document.addEventListener('click', function(e) {
  var a = e.target.closest('a');
  if (!a) return;
  var href = a.getAttribute('href') || '';
  if (href.indexOf('blob:') !== 0) return;
  e.preventDefault(); e.stopPropagation();
  var filename = a.getAttribute('download') || 'download';
  window.__museFetchAndSend(href, filename);
}, true);
// 3) Ambil isi + kirim base64 ke aplikasi:
window.__museFetchAndSend = function(url, filename) {
  fetch(url, { credentials: 'include' }).then(function(r) {
    if (!r.ok) throw new Error('HTTP ' + r.status);
    return r.blob();
  }).then(function(blob) {
    var reader = new FileReader();
    reader.onloadend = function() {
      var base64 = String(reader.result || '').split(',')[1] || '';
      window.MuseDownloadBridge.onFileData(
        base64, filename, blob.type || 'application/octet-stream');
    };
    reader.onerror = function() {
      window.MuseDownloadBridge.onFileError('gagal membaca file');
    };
    reader.readAsDataURL(blob);
  }).catch(function(err) {
    window.MuseDownloadBridge.onFileError(String(err && err.message || err));
  });
};
```

- Link http/https biasa TIDAK disentuh script ini — tetap lewat
  DownloadManager (lebih hemat memori untuk file besar).
- Sisi Kotlin (`DownloadBridge`, `@JavascriptInterface`, berjalan di
  thread background — Toast harus lewat `runOnUiThread`):
  `onFileData(base64, filename, mimeType)` → `Base64.decode` →
  `sanitizeFilename` → `saveBytesToDownloads` → Toast
  "Download selesai: `<nama>`" / "Download gagal".
  `onFileError(message)` → Toast "Download gagal: `<pesan>`".
- Jalur `blob:` dari `setDownloadListener` (bukan dari klik yang
  ditangkap JS): Kotlin memanggil
  `__museFetchAndSend('<url>', <nama dari __lastAnchor kalau href-nya
  cocok, kalau tidak 'download'>)` lewat `evaluateJavascript`.
- ⚠️ Batasan: isi file lewat bridge (base64) — file yang sangat besar
  (ratusan MB) bisa lambat; link `blob:` yang sudah dicabut halamannya
  sebelum fetch jalan juga gagal.

### 5.3 Jalur `http(s):` — `DownloadManager` + cookie sesi

```kotlin
val request = DownloadManager.Request(Uri.parse(url)).apply {
    setMimeType(mimetype)
    addRequestHeader("User-Agent", userAgent)
    // Cookie sesi akun yang sedang dibuka — penting supaya file
    // yang butuh login tetap bisa diunduh.
    CookieManager.getInstance().getCookie(url)?.let {
        addRequestHeader("Cookie", it)
    }
    setTitle(filename)   // URLUtil.guessFileName(url, contentDisposition, mimetype)
    setDescription("Download dari Muse")
    setNotificationVisibility(
        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
    setAllowedOverMetered(true)
    setAllowedOverRoaming(true)
}
(getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
```

- Kunci: header `Cookie` diambil dari `CookieManager` proses ini —
  tiap proses hanya melihat cookie akunnya sendiri, jadi file yang
  butuh login tetap bisa diunduh dari akun yang benar.
- Android 9 (API 28, minSdk aplikasi): butuh izin runtime
  `WRITE_EXTERNAL_STORAGE` untuk folder publik — permintaan yang
  tertunda disimpan di `pendingDownload`, lalu dilanjutkan di
  `onRequestPermissionsResult`; kalau ditolak → Toast "Izin
  penyimpanan ditolak — download dibatalkan". Android 10+ tidak butuh
  izin ini. Permission dideklarasi dengan `maxSdkVersion="28"`.

### 5.4 `saveBytesToDownloads()` + `sanitizeFilename()`

```kotlin
// API 29+: MediaStore.Downloads (tanpa izin)
contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
    ContentValues().apply {
        put(DISPLAY_NAME, filename); put(MIME_TYPE, mimeType)
        put(IS_PENDING, 1)
    })?.let { uri ->
        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        // lalu IS_PENDING = 0 via contentResolver.update
    }
// API 28: tulis langsung ke Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)
```

- `sanitizeFilename`: ambil bagian sesudah `/` atau `\` terakhir,
  kosong → `"download"`; kalau tidak ada ekstensi, tambahkan dari MIME
  (apk → `.apk`, png → `.png`, jpeg → `.jpg`, pdf → `.pdf`,
  mp4 → `.mp4`, mp3 → `.mp3`, txt → `.txt`, zip → `.zip`).

---

## 6. Pola lintas proses — pelajaran umum (WAJIB dibaca sebelum menulis store baru)

Semua state yang ditulis dari dua arah (proses utama ↔ proses akun)
mengikuti pola yang sama — ini pelajaran termahal dari v0.29–v0.35:

1. **Jangan andalkan cache `SharedPreferences` lintas proses.**
   Tulis dari proses lain tidak terlihat proses ini sampai filenya
   di-reload. Pola v0.30/v0.35: tulis ke **file JSON kecil per slot di
   `filesDir/dashboard/`** (atau `filesDir/<fitur>/`), **atomik
   tmp+rename** (tulis file `.tmp` lalu `renameTo(target)` — pembaca
   tidak pernah melihat file setengah tertulis; fallback tulis
   langsung + hapus tmp kalau rename gagal), dan baca segar dari disk
   tiap kali; prefs hanya fallback; yang lebih baru (`checkedAt` /
   `updatedAt`) yang menang.
2. **Broadcast bawa nilai baru sebagai extras.** Jangan broadcast
   "ada yang berubah, baca ulang" — proses penerima akan membaca
   cache basi. `DashboardStore.ACTION_DASHBOARD_CHANGED` dengan extras
   (`kind` = `token`/`acct`, `slotId`, + field nilai). `MainActivity`
   menyimpan di map `tokenOverrides`/`acctOverrides` dan menerapkan
   langsung ke state UI; `onResume` membaca file JSON segar sebagai
   jaring pengaman. Receiver didaftarkan dengan
   `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`.
3. **filesDir dipakai bersama semua proses** (UID sama) — file di sini
   terlihat proses akun maupun proses dashboard. Beda dengan
   `SharedPreferences` yang di-cache per proses.
4. **Read-modify-write tidak atomik antar proses** — diterima di sini
   karena tiap field hanya ditulis satu proses pada satu waktu dan
   selisih satu hitungan bukan masalah. Kalau Muse Hub butuh hitungan
   yang eksak, pakai file lock / satu proses penulis.

---

## 7. Hal lain yang terbukti jalan dan layak dibawa

### 7.1 `AccountStore.kt` — daftar akun + nama tampil

- Prefs `"muse_accounts"`, format `"slotId:nama;slotId:nama"`.
  Sanitasi nama: buang `;`, `:`, newline, max 30 karakter.
- **Install baru mulai dari menu utama yang benar-benar kosong**
  (v0.9, tidak ada akun bawaan). `addAccount()` memakai slot kosong
  pertama, nama awal `""` — nama + foto terisi otomatis dari akun Muse
  setelah sesi dimuat sekali; sebelum terdeteksi, nama tampil
  `"Mendeteksi…"`.
- Prioritas nama tampil (`displayName()`): **nama manual (override) >
  nama terdeteksi dari sesi ("Chat — <nama>") > nama tersimpan >
  "Mendeteksi…"**. `load()` tetap menyimpan nama mentah supaya
  `save()` tidak menimpa nama manual dengan nama terdeteksi.
- `setAutoName(slot, on)`: saklar "Ikuti nama akun Muse" — ON hapus
  tanda manual, OFF tandai manual. `renameAccount()` (via long-press
  kartu) otomatis mematikan saklar auto-nama. Set manual disimpan di
  `KEY_MANUAL_NAMES` (StringSet).
- ⚠️ Migrasi v0.35 (BUG 7): migrasi v0.34 menandai SEMUA akun lama
  sebagai manual — akibatnya nama otomatis tidak pernah berlaku untuk
  akun lama. Perbaikan sekali jalan: bersihkan tanda manual hasil
  bulk-marking itu (`KEY_MANUAL_MIGRATED_V035`).
- `removeAccount()` + `deleteAccountData(slotId)`: hapus direktori
  `app_webview_<slotId>` secara rekursif (cookie, cache, localStorage)
  supaya sesi benar-benar logout; slot kosong bisa dipakai akun baru.
  Best-effort: kalau proses akun masih hidup, sisa file ikut bersih
  saat prosesnya mati (dan activity akun menutup sendiri lewat guard
  `onResume`, §4.5).

### 7.2 `AvatarStore.kt` + deteksi avatar di `TOKEN_JS`

- Alur: JS di halaman (`detectAvatar()`) menemukan URL avatar →
  `MuseAccountBridge.onAvatarFound(url)` → Kotlin mengunduh dengan
  `HttpURLConnection` memakai **cookie sesi akun itu**
  (`CookieManager.getInstance().getCookie(url)`), timeout 15 dtk,
  tolak kalau `contentLength > 2 MB` atau respons bukan 2xx →
  simpan via `AvatarStore.saveAvatar` (filesDir/avatars/`<slotId>.jpg`,
  atomik tmp+rename, tolak byte kosong / > 2 MB / bukan gambar
  — probe `BitmapFactory.decodeByteArray`).
- Heuristik skor JS (supaya tidak salah ambil gambar chat): hanya
  `<img>` terlihat berukuran 16–200 px + elemen ber-background-image +
  `svg image`; skor: `googleusercontent`/`lh3.` +5, alt mengandung
  avatar/profil/profile +3, `closest('[data-testid*="avatar"]')` +2,
  `closest('[class*="avatar"]')` +2, di dalam `header`/`nav` +1;
  kandidat harus skor ≥ 3; kandidat dengan skor LEBIH TINGGI boleh
  menggantikan yang sudah dikirim (BUG 10, v0.35); sumber
  `srcset` dan CSS `background-image` juga dipindai.
- BUG 9 (v0.35): URL yang sudah BERHASIL disimpan tidak diunduh ulang;
  percobaan yang GAGAL boleh dicoba lagi sesudah 60 detik (jangan kunci
  selamanya pada kandidat pertama yang salah).
- `loadAvatarBitmap(slot, targetPx=128)`: downsample + potong lingkaran
  (`circularBitmap`, `PorterDuff.Mode.SRC_IN`), cache `LruCache` 8
  entri. Fallback UI: huruf awal nama (lihat `MainActivity.makeAvatarView`).
  Foto dihapus saat akun dihapus (`deleteAvatar`).
- Deteksi dipanggil bareng `detectIdentity` (observer + sekali sesudah
  halaman tenang 2,5 dtk) supaya avatar yang muncul belakangan tetap
  ketangkap.

### 7.3 `DashboardStore.kt` — statistik per akun

- Key prefs `"stat_<slotId>"` =
  `"unread|repliesToday|date|lastOpenedAt|muted|loggedIn|colorIndex|openCount|totalSessionSeconds"`
  (format lama 7 kolom tetap kebaca). `repliesToday` dihitung per
  tanggal (`yyyy-MM-dd`) dengan rollover otomatis.
- Fungsi: `recordReply(slot, markUnread)`, `markOpened` (unread=0 +
  `lastOpenedAt` + `openCount`), `addSessionSeconds` (dipanggil
  `MuseActivity.onPause`), `setLoggedIn`, `setMuted`, `clearUnread`
  ("Tandai sudah dibaca"), `setColorIndex` (5 warna kartu, -1 =
  otomatis dari slot), `clearSlot` (hapus prefs + file JSON saat akun
  dihapus).
- `AccountInfo(detectedName, vmState, vmName, sessionExpired, updatedAt)`
  — key `"acct_<slotId>"`; `setDetectedName` / `setSessionStatus`
  dedupe (tulis hanya kalau berubah, return true kalau berubah —
  pemanggil memakai ini untuk memutuskan broadcast).
- Pill merah **"Sesi kedaluwarsa"** di kartu dashboard tampil saat
  `AccountInfo.sessionExpired` true (401 dari `/api/session`, §2.5).

### 7.4 `MuseActivity.kt` — perilaku WebView lain yang terbukti

- **Enter = baris baru** (`ENTER_NEWLINE_JS`, v0.14): listener
  `keydown` capture-phase; hanya Enter tanpa modifier di
  `textarea`/`contentEditable`; hanya event ASLI keyboard
  (`e.isTrusted`) — event sintetis (mis. dari relay) JANGAN dicegat,
  harus sampai ke handler kirim muse.ai (BUG 3, v0.35). Sisipkan via
  `document.execCommand('insertText', false, '\n')`, fallback
  `setRangeText` + dispatch event `input` (bubbles).
- **Tombol switch akun (pill):** `Button` di dalam sesi, label
  `"<nama tampil> ▾"`, bisa **digeser** (OnTouchListener; tap tanpa
  geser tetap membuka menu); posisi tersimpan sebagai fraksi ukuran
  layar di prefs `"switch_button_pos"` (`x_frac`/`y_frac`) — tetap
  proporsional walau layar diputar. Tap → `PopupMenu`: daftar akun
  (akun aktif ditandai ✓) → buka activity akun itu dengan
  `FLAG_ACTIVITY_REORDER_TO_FRONT`; item "Menu utama" dan
  "＋ Tambah akun" → `MainActivity` (`FLAG_ACTIVITY_CLEAR_TOP`).
- **Pemilih file:** `WebChromeClient.onShowFileChooser` → intent dari
  `fileChooserParams.createIntent()` + `CATEGORY_OPENABLE`;
  `onActivityResult` → `FileChooserParams.parseResult` → callback.
  Tanpa ini, tombol + (attach file) di chat tidak menghasilkan apa-apa.
- **Inject di `onPageFinished` (urutan):** `ENTER_NEWLINE_JS` →
  `DOWNLOAD_BRIDGE_JS` → `NOTIFY_JS` → `TOKEN_JS` → `RELAY_JS`
  (dikecualikan, §aturan) → flag diagnostik kalau
  `BuildConfig.DIAGNOSTIC` → proses `tokenCheckPending` /
  `relayPending` (pola "minta sebelum halaman siap, jalankan sesudah
  load" — dipakai juga untuk "Cek token" dari dashboard).
- **Urutan pendaftaran bridge** (nama persis, jangan diubah tanpa
  alasan — JS di halaman memanggil nama ini):
  `MuseDownloadBridge`, `MuseNotifyBridge`, `MuseTokenBridge`,
  `MuseAccountBridge`, `MuseRelayBridge` (dikecualikan),
  `MuseDiagnosticBridge` (hanya saat DIAGNOSTIC).
- Settings WebView: `javaScriptEnabled = true`,
  `domStorageEnabled = true`, `databaseEnabled = true`.

### 7.5 Build diagnostik (v0.36) — pola yang dibawa

- Build type `diagnostic` (`initWith release`, `DIAGNOSTIC=true`):
  menyalakan `WebView.setWebContentsDebuggingEnabled(true)` + bridge
  `MuseDiagnosticBridge` (log DOM/network ke logcat). Build rilis
  **tidak pernah** menyalakan debugging WebView dan tidak menambahkan
  bridge ini.
- Workflow `.github/workflows/build-diagnostic.yml`: HANYA
  `workflow_dispatch` (manual), TIDAK PERNAH otomatis dan TIDAK PERNAH
  jadi GitHub Release. APK ditandatangani keystore yang SAMA seperti
  rilis (supaya bisa menimpa aplikasi rilis di HP tanpa kehilangan
  login), tapi siapa pun dengan adb bisa menginspeksi sesi Muse yang
  sedang login — **JANGAN dibagikan; instal ulang APK rilis sesudah
  selesai mendiagnosa.** Panduan: `DIAGNOSTIC-ADB-GUIDE.md`.
- ⚠️ Untuk Muse Hub: pola ini berguna saat debug selector/DOM di HP
  user — tapi JANGAN pernah jadikan build diagnostik sebagai rilis.

### 7.6 `UpdateChecker.kt` — cek update otomatis

- Membandingkan `BuildConfig.VERSION_NAME` dengan release terbaru
  GitHub lewat API publik (tanpa auth):
  `GET https://api.github.com/repos/<owner>/<repo>/releases/latest`,
  `HttpURLConnection` + `org.json` (bawaan Android, tanpa dependensi
  baru), timeout 8 dtk.
- Ambil `tag_name` + URL asset `.apk` pertama (`browser_download_url`);
  kalau tidak ada asset APK → pakai `html_url`.
- Perbandingan versi per segmen angka (`"0.9" < "0.10"`), normalisasi
  buang prefix `v` dan suffix `-debug`.
- Cache: hasil cek terakhir di prefs `"muse_update_check"`; cek otomatis
  max 1x/24 jam, cek manual selalu memaksa jaringan; offline / error
  API = gagal diam-diam (tanpa banner/toast/crash). Dijalankan di thread
  background — tidak pernah memblokir start aplikasi.
- ⚠️ `API_URL` di kode sumber menunjuk repo `sansandyy162-stack/Circle-Muse`
  — **wajib diganti ke repo Muse Hub** saat menyalin.

### 7.7 `ProfileStore.kt` — profil pemilik aplikasi

- Bukan profil akun Muse: identitas user di aplikasi (nama + foto)
  untuk card profil di menu AKUN. Nama default `"Mas Dien"` kalau belum
  diubah; foto `filesDir/profile.jpg` (dipilih dari perangkat, max
  4 MB, simpan atomik tmp+rename, `AvatarStore.evict("owner-photo")`
  sesudah simpan). Dipakai bersama `AvatarStore.loadBitmapFile` untuk
  render lingkaran.

### 7.8 `RoomStore.kt` — model data ruang (REFERENSI bentuk penyimpanan saja)

- Satu file JSON `filesDir/rooms/rooms.json`, tulis atomik tmp+rename
  (pola §6), kebaca semua proses (satu UID). Log tiap ruang dibatasi
  200 pesan terakhir.
- `Room(id, name, members: List<Member(slotId, role)>, relayOn, messages, createdAt)`;
  `Member(slotId, role teks bebas)` — satu akun bisa ada di ruang
  berbeda dengan peran berbeda; `Message(senderSlotId null = pesan
  user/admin, senderName, senderRole, text, ts)`.
- Default KOSONG: tidak ada ruang bawaan; user membuat ruang sendiri.
  TIDAK ADA cookie/kredensial di sini — hanya id slot, nama, peran, dan
  isi percakapan.
- **Yang TIDAK dibawa dari file ini:** kontrak broadcast relay
  (`ACTION_RELAY_RESULT` / `ACTION_RELAY_PARTIAL` /
  `ACTION_RELAY_CANCEL` + extras) — itu kontrak orkestrasi relay
  DOM-bridge lama. Muse Hub mendesain kontrak relaynya sendiri di atas
  protokol native.

### 7.9 Harness Node (`harness/`)

- `harness/test.mjs` — **99 checks, 99/99 lolos di v0.36**. Dijalankan
  dengan Node (tanpa Android). Cakupan: perilaku `TOKEN_JS`, properti
  struktur (build rilis `DIAGNOSTIC=false`, build type diagnostic ada,
  `setWebContentsDebuggingEnabled` hanya 1x + dalam guard DIAGNOSTIC,
  bridge diagnostik hanya saat DIAGNOSTIC), kontras warna WCAG, simulasi
  filter/statistik.
- `harness/js/enter_newline.js`, `harness/js/identity.js` — salinan JS
  yang bisa diuji di Node (⚠️ `harness/js/relay.js` dikecualikan —
  relay lama). `harness/fake_dom.mjs` — DOM palsu untuk pengujian.
- `harness/apk_cert.py` — verifikasi sertifikat APK (§1.4);
  `harness/extract.py` — ekstraksi pendukung.

---

## Lampiran A — Peta file sumber (yang dipanen)

| File sumber | Isi yang dipanen |
|---|---|
| `app/build.gradle` | signingConfigs release via `keystore.properties`; build type `diagnostic`; `buildConfig = true`; SDK 35 / minSdk 28 |
| `.github/workflows/build-apk.yml` | CI: Java 17, sdkmanager langsung, decode keystore dari 4 secrets, `assembleRelease`, upload artifact |
| `.github/workflows/build-diagnostic.yml` | CI diagnostik manual-only, keystore sama |
| `app/src/main/AndroidManifest.xml` | 10 activity `:acc_*`, `configChanges`, izin INTERNET / WRITE_EXTERNAL_STORAGE (maxSdk 28) / POST_NOTIFICATIONS |
| `MuseApplication.kt` | `setDataDirectorySuffix()` per proses |
| `AccountRegistry.kt` | 10 slot, suffix lama dipertahankan |
| `MuseActivity.kt` | WebView setup, inject JS, `TOKEN_JS` (SA + DOM fallback + identity + avatar + fetch intercept), `NOTIFY_JS`, `DOWNLOAD_BRIDGE_JS`, `ENTER_NEWLINE_JS`, bridges, download 3 jalur, switch pill, lifecycle guards |
| `SessionProbe.kt` | warm process, cookie SQLite read-only, close-session broadcast |
| `DashboardStore.kt` | Stats, TokenInfo, AccountInfo, pola JSON segar + broadcast extras |
| `AccountStore.kt` | Daftar akun, nama manual vs terdeteksi, hapus akun + hapus data WebView |
| `AvatarStore.kt` | Simpan/muat avatar lingkaran, cache, validasi gambar |
| `ProfileStore.kt` | Profil pemilik (nama + foto) |
| `NotificationHelper.kt` | Notifikasi per akun (ID 1000+slot) |
| `BadgeHelper.kt` | Badge launcher via notifikasi ringkasan ID 999 |
| `UpdateChecker.kt` | Cek update GitHub API (⚠️ ganti `API_URL`) |
| `harness/test.mjs`, `harness/apk_cert.py` | Harness 99 checks; verifikasi sertifikat DER + openssl |
| `README.md` (§ fitur + kunci signing) | Spesifikasi keystore baru, riwayat perbaikan v0.29–v0.36 |
| `DIAGNOSTIC-ADB-GUIDE.md` | Panduan build diagnostik |
| `RELAY-REALTIME-RESEARCH.md` | Riset latensi relay (5–40 dtk/hop didominasi jawaban model) — dibaca sebagai konteks, BUKAN kode yang dibawa |

## Lampiran B — Titik rapuh (waspada saat muse.ai berubah)

1. **Server Action** (§2.1–2.3): `actionId` di-resolve runtime dari
   bundle — kalau muse.ai mengganti framework/endpoint atau nama action
   `fetchSubscriptionAction`, jalur ini mati dan fallback DOM yang
   jalan. Bentuk objek `subscription` juga bisa berubah (field
   `usage.percentUsed`, `topupRowValueLabel`, dsb.).
2. **Fallback DOM** (§2.4): selector `hatch-dock-more`, `aria-label`
   Settings, struktur dialog Settings → General — semuanya heuristik.
3. **Deteksi nama/avatar** (§2.5, §7.2): pola judul `"Chat — <nama>"`,
   testid identity/avatar, domain `googleusercontent`/`lh3.`.
4. **Deteksi selesai menjawab** (§3.1): sengaja dibuat tidak bergantung
   struktur DOM (pertumbuhan teks + tombol Stop generik) — ini yang
   paling tahan lama; selector balasan asisten hanya untuk cuplikan.
5. **Intersepsi `/api/session`** (§2.5): bergantung pada endpoint itu
   tetap ada dan field `vm_state`/`vm_name`/401.
6. **Isolasi sesi** (§4): bergantung pada `WebView.setDataDirectorySuffix`
   (API 28+) dan perilaku proses Android — bukan pada muse.ai, jadi
   stabil.
7. **Download `blob:`** (§5.2): bergantung pada `fetch(blob:)` +
   `FileReader.readAsDataURL` di WebView — standar web, stabil.
