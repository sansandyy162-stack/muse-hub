# M2 — Auth Flow REST Muse (PoC Protokol Native)

Milestone 2 dari PoC relay native antar akun Muse Hub: cek sesi +
dapatkan kredensial gateway (wake → lease-vm → token → notary
cadangan), dengan cache 240 detik dan deteksi CVM.

Status: **SELESAI — kode + unit test hermetic + CI hijau** (run
47523024334). Tidak ada APK yang dirilis untuk M2. Tidak ada
perubahan pada alur WebView / Dashboard / Chat.

> Acuan: `docs/ldjx7-feasibility.md` §2 (cookie + header) dan §3
> (`fetch_gateway_creds`), plus `protocol_muse.rs` di
> `~/workspace/ldjx7-ref/` (studi saja, tidak diubah).

## Yang dibuat

### Implementasi — `app/src/main/java/com/masdien/musehub/core/native/`

| File | Isi |
|---|---|
| `NativeOutcome.kt` | Taksonomi hasil (port `ProtocolOutcome` ldjx7, tanpa `NeedsApproval` — itu M3+): `Ok(data)` / `NeedsAuth(pesan)` / `FallbackWebView(pesan)`. |
| `MuseHttpClient.kt` | Interface `MuseHttpClient` (satu POST, bisa dipalsukan di test) + `OkHttpMuseHttpClient` (OkHttp 4.12.0, timeout connect 10 dtk / read-write 15 dtk) + `MuseHeaders` (header peniru browser, port `muse_headers()` + `CHROME_UA` ldjx7). |
| `MuseGatewayCreds.kt` | `MuseGatewayCreds { vmId, gatewayUrl, authToken, notaryToken }` + `MuseGatewayParsing` (parse lease-vm / token / notary / auth_check, semua defensif via org.json, tanpa lib JSON baru) + deteksi CVM. |
| `MuseAuthClient.kt` | `authCheck()` + `fetchGatewayCreds()` + cache 240 dtk (kunci SHA-256 cookie) + jam yang bisa di-inject (`MuseClock`). |
| `CookieProvider.kt` | `getMuseCookieHeader()` — baca `CookieManager.getInstance().getCookie("https://muse.ai")` dari proses `:acc_*` akun itu; null bila kosong. Fungsi kecil, tidak mengubah ChatActivity. |

Dependensi baru: `com.squareup.okhttp3:okhttp:4.12.0` (pin versi ini)
di `app/build.gradle.kts`. JSON memakai `org.json` bawaan Android.

### Endpoint + payload yang diimplementasi

Semua request: `POST https://muse.ai<path>`, header `MuseHeaders`
(Cookie + Origin `https://muse.ai` + Referer `https://muse.ai/` +
Accept `application/json` + `sec-ch-ua` Chrome 136 +
`sec-ch-ua-mobile: ?0` + `sec-ch-ua-platform: "macOS"` +
`sec-fetch-site/mode/dest` + User-Agent Chrome 136).

| Langkah | Endpoint | Body | Hasil |
|---|---|---|---|
| Auth check | `POST /api/auth/check` | `{}` | `{"ok": true}` → `Ok(true)` |
| 1. Wake | `POST /api/hatch/vm/wake` | `{"retry_count": 0}` | Fire-and-forget, hasil diabaikan |
| 2. Lease VM | `POST /api/hatch/lease-vm` | `{"vmType": "standard"}` lalu `{"vmType": "hatch_vm"}` | `status:"assigned"`, `gatewayUrl`, `vmId` (fallback `vmName`) |
| 3. Token | `POST /api/hatch/token` | `{"vmAddress": gatewayUrl, "vmName": vmName}` | `token` (auth_token), kadang `notary_token` |
| 4. Notary cadangan | `POST /api/hatch/noise-notary-token` | `{"vmName": vmName}` | `notaryToken` / `notary_token` — hanya bila langkah 3 tidak memberi notary |

### Taksonomi hasil

- **401/403 di langkah mana pun** (auth_check, lease, token,
  notary) → `NeedsAuth` — sesi kedaluwarsa, login ulang di WebView.
  Cookie kosong → `NeedsAuth` tanpa request.
- **Gagal sewa VM** (kedua `vmType` tidak `assigned`), **token
  kosong**, **error jaringan/timeout**, **body bukan JSON** →
  `FallbackWebView` — bukan error fatal; pemanggil beralih ke WebView.
- **CVM**: notary diawali `delegation.` → `FallbackWebView`
  (jalan buntu, ikut ldjx7).
- **Kegagalan tidak di-cache** — hanya `Ok` yang masuk cache.
  Wake gagal dan notary cadangan gagal diabaikan (notary boleh
  tetap null).

### Cache

- TTL **240 detik** (`CREDS_CACHE_TTL_MS = 240_000`), ikut ldjx7.
- Kunci = SHA-256 hex dari (cookie + `"|"` + proxy URL).
  **Proxy TIDAK dipakai di M2** — tidak ada konfigurasi proxy per
  akun di Muse Hub saat ini, jadi bagian proxy kunci selalu string
  kosong (ditandai di kode `MuseAuthClient.cacheKey`). Bila proxy
  per akun ditambahkan nanti, kunci harus memakai URL proxy itu
  supaya dua akun berproxy beda tidak saling memakai cache.
- `forceRefresh = true` melewati cache (untuk M4 / refresh manual).

### Yang sengaja TIDAK dilakukan di M2

- **Tidak ada Noise connect/stream** — itu M3 (memakai
  `MuseGatewayCreds` + `NoiseHandshake` M1).
- **Tidak ada kuota** — `fetchSubscriptionAction` SUDAH ADA di
  `TokenProvider`, dipakai ulang nanti, tidak diduplikasi.
- **Tidak ada log secret**: tidak ada satu pun `Log.*` berisi
  cookie/token/notary di modul ini. `authToken`/`notaryToken`
  hanya hidup di memori `MuseGatewayCreds`.
- `sec-ch-ua-platform` dibiarkan `"macOS"` dan User-Agent Chrome
  136 persis seperti ldjx7 (dibekukan, bukan ditebak jadi
  "Android") — bila live test menunjukkan Meta menolak nilai ini,
  itu temuan M4.

## Unit test — `app/src/test/.../core/native/MuseAuthClientTest.kt`

Hermetic (tanpa jaringan): `FakeHttpClient` merekam request +
menghitung panggilan; `FakeClock` memajukan waktu. Semua
cookie/token di test adalah DUMMY.

Yang diuji (27 test — gabung dengan 8 test M1 = 35 test total):

- **Parsing lease-vm**: sukses `assigned`; `vmId` hilang →
  fallback `vmName`; varian ditolak (status bukan `assigned`,
  `gatewayUrl` hilang, `vmId`+`vmName` hilang, bukan JSON, `{}`).
- **Parsing token**: dengan/tanpa `notary_token`; token kosong →
  null; notary menerima `notaryToken` maupun `notary_token`.
- **Deteksi CVM**: `delegation.…` → `FallbackWebView`, dan notary
  cadangan tidak dipanggil bila `/token` sudah memberi notary.
- **Alur penuh**: urutan persis wake → lease → token → notary;
  body wake `{"retry_count": 0}`; body token berisi gatewayUrl +
  vmName dari lease; wake gagal diabaikan; lease `standard` gagal
  → coba `hatch_vm`; lease tidak pernah `assigned` → fallback
  tanpa memanggil token; token kosong/bukan JSON → fallback;
  notary cadangan gagal → notary null tapi tetap `Ok`.
- **Pemetaan error**: 401/403 di auth_check, lease, dan token →
  `NeedsAuth`; 500/timeout (IOException) di lease/auth_check →
  `FallbackWebView`; cookie kosong → `NeedsAuth` tanpa request.
- **Auth check**: `{"ok": true}` → `Ok(true)`; `{"ok": false}` →
  `NeedsAuth`; bukan JSON → `FallbackWebView`.
- **Header**: Cookie + Origin + Referer + Accept + `sec-ch-ua` +
  User-Agent terkirim di auth_check dan di semua langkah gateway
  (assert pada request yang ditangkap fake client).
- **Cache**: panggilan kedua dalam 240 dtk tanpa HTTP baru
  (dibuktikan penghitung panggilan fake); 239 dtk masih cache,
  241 dtk fetch ulang; kunci beda per cookie, berupa SHA-256 hex
  64 karakter (bukan cookie itu sendiri); kegagalan tidak
  di-cache; `forceRefresh` melewati cache.

## Bukti

- CI GitHub Actions (workflow `build-apk.yml`, langkah
  `testDebugUnitTest`): run **47523024334 HIJAU** —
  `testDebugUnitTest` (35/35 test: 27 M2 + 8 M1) + `assembleRelease`.
  Commit `6ae9d25` (main).
- Lokal: tidak bisa dijalankan — VM ini tidak punya Java/Android
  SDK dan `muse.ai` diblokir dari VM, jadi CI adalah satu-satunya
  verifikasi build+test.

### Riwayat CI (jujur)

- Run 47522365705 (commit `c6f8570`): **MERAH** —
  `testDebugUnitTest`, 27 test M2, **23 gagal**, semuanya dengan
  `java.lang.RuntimeException: Method optString/has in
  org.json.JSONObject not mocked`. Akar masalah: `org.json` bawaan
  Android hanya stub di `android.jar` — di unit test JVM,
  `JSONObject` melempar, bukan mem-parse. Bukan bug logika
  (4 test yang tidak menyentuh `JSONObject` lolos).
  Perbaikan (commit `95347d7`): `testImplementation("org.json:json:20240303")`
  — org.json asli HANYA di classpath test; di APK tetap dipakai
  org.json framework Android.
- Run 47522696230 (commit `95347d7`): **MERAH** — 27 test M2,
  **26 lolos, 1 gagal**: `fetchGatewayCreds_notaryFallbackFailure_isIgnored`
  (`ComparisonFailure: expected dummy-auth-token but was tok-1`).
  Akar masalah: bug TEST, bukan kode — test memakai token stub
  `tok-1` tapi `assertOutcomeOk` default mengharapkan
  `dummy-auth-token`. Perbaikan (commit `6ae9d25`): teruskan
  `authToken = "tok-1"` ke assert.
- Run 47523024334 (commit `6ae9d25`): **HIJAU** —
  `testDebugUnitTest` 35/35 (27 M2 + 8 M1) + `assembleRelease`.

## Yang BUTUH tes live di HP (untuk M4)

Tidak satu pun request sungguhan yang bisa diverifikasi dari VM
ini. Titik uji live (diagnostik M4 — layar "Native PoC"):

1. **Auth check sungguhan**: akun login di WebView → panggil
   `authCheck()` → harus `Ok(true)`; lalu logout di WebView →
   harus `NeedsAuth`.
2. **Lease-vm sungguhan**: `fetchGatewayCreds()` → harus `Ok`
   dengan `gatewayUrl` + `vmId` nyata; catat `vmType` mana yang
   berhasil (`standard` vs `hatch_vm`) dan berapa lama tiap langkah.
3. **Token sungguhan**: `authToken` terisi (tampilkan hanya
   4 karakter terakhir + panjang, JANGAN tampilkan penuh);
   `notaryToken` terisi atau null — catat mana yang terjadi.
4. **CVM**: bila `notaryToken` diawali `delegation.` → hasil
   harus `FallbackWebView` (bukan crash) — catat apakah akun/VM
   itu memang CVM.
5. **Cache live**: panggil dua kali berurutan → panggilan kedua
   instan tanpa HTTP baru; tunggu > 240 dtk → fetch ulang.
6. **Sesi kedaluwarsa live**: (bila ada akun yang sesinya mati)
   → `NeedsAuth`, bukan fallback diam-diam.
7. **Header**: bila server menolak (mis. 403 di semua langkah
   padahal WebView login) → curigai `sec-ch-ua-platform:
   "macOS"` / UA Chrome 136 — catat status + body (tanpa cookie)
   sebagai temuan untuk revisi header.

## Langkah berikutnya (M3)

Noise connect/stream: `wss://<gateway>/v1/noise` +
`NoiseHandshake` M1 + framing Chunk + codec Protobuf (amplop
`ServiceRequest`/`ServiceFrame`/`AppRequest` dari
`ldjx7-feasibility.md` §4) + `POST /chat/subscribe` dan
`POST /chat/stream`. Memakai `MuseGatewayCreds` dari M2 ini
sebagai input; `authToken` dikirim sebagai query parameter WS
(bocor ke log server/proxy — perlakukan sebagai rahasia).
