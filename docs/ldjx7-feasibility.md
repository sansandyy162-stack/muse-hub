# Studi Kelayakan: Channel Native Muse ala ldjx7 untuk Rebuild Muse Hub

- **Tanggal studi:** 5 Desember 2026
- **Repo referensi:** `https://github.com/ldjx7/multi-agent-account-manager` (aplikasi "叠号 Dié Hào", Tauri 2)
- **Versi yang dikloning:** 0.5.0 (`package.json` + `src-tauri/Cargo.toml`)
- **Lokasi klon lokal (JANGAN diubah):** `~/workspace/ldjx7-ref/` (`git clone --depth 1`)
- **Sifat studi:** baca kode saja. Tidak ada login, tidak ada pengujian live, tidak ada kredensial yang dikirim ke mana pun.
- **Status repo referensi:** studi saja, BUKAN untuk diadopsi mentah-mentah (developer pihak ketiga; jangan percayakan cookie sesi ke sana).

---

## 0. Koreksi penting terhadap premis awal

Dua klaim dalam brief tugas **tidak terbukti di kode repo ini**:

1. **Tidak ada GraphQL.** Pencarian `graphql` di seluruh `src-tauri/src/*.rs` dan `src/*.ts` menghasilkan **nol hasil**. Gateway Muse di repo ini adalah **REST biasa** (`POST /api/hatch/*` di `https://muse.ai`) + **WebSocket Noise**, bukan GraphQL gateway. Kemungkinan istilah "GraphQL gateway" berasal dari proyek lain atau dari dokumentasi Meta yang berbeda — di ldjx7 tidak ada.
2. **Tidak ada file `.proto`.** Pencarian `*.proto` di repo menghasilkan **nol file**. Skema Protobuf **tidak didefinisikan secara deklaratif** — ldjx7 memakai codec Protobuf tulisan tangan (`PbWriter` / `pb_decode`, ~150 baris) dengan nomor field di-hardcode di kode. Artinya "skema pesan" hanya bisa dipulihkan dari kode Rust-nya, bukan dari sebuah `.proto` resmi.

Selain itu, README repo mengakui sumber inspirasinya: `qybaihe/botark` ("参考了其原生协议直连工作台思路，用于完善 Muse（Noise + Protobuf）…"). Jadi ldjx7 sendiri adalah turunan dari riset pihak ketiga lainnya — rantai reverse-engineering, bukan dokumentasi resmi Meta.

---

## 1. Arsitektur channel Muse di ldjx7 — gambaran besar

Satu file menjadi pusat segalanya:

| Lapisan | File | Peran |
|---|---|---|
| Protokol Muse (inti) | `src-tauri/src/protocol_muse.rs` (2.294 baris) | Auth-check, lease VM, token, Noise handshake, framing Protobuf, kirim/terima chat, approval, kuota |
| Hasil bersama | `src-tauri/src/protocol_client.rs` | Enum `ProtocolOutcome<T>` (`Ok` / `NeedsAuth` / `NeedsApproval` / `FallbackWebView`), HTTP client, `fetch_media_as_data_url` |
| Orkestrasi | `src-tauri/src/session_manager.rs` (~26.000 baris) | Memanggil fungsi protokol untuk chat 1:1, relay grup, dan refresh kuota; menangani fallback |
| Spesifikasi provider | `src-tauri/src/providers.rs` | `muse.ai` entry URL + daftar `allowed_hosts` (muse.ai, metaaivm.com, meta.com, meta.ai, …) |
| Dependensi native | `src-tauri/Cargo.toml` | `snow 0.9` (Noise), `tokio-tungstenite 0.26` (WS), `reqwest 0.13` (HTTP), `aes-gcm`, `sha2`, `base64` |
| Frontend | `src/main.ts`, `src/types.ts` | Mode "⚡轻量原生对话" (lightweight) vs "网页隔离模式" (WebView) per akun |

Prinsip desain yang paling penting: **WebView adalah mode utama, protokol native adalah mode ringan opt-in per akun** (toggle ⚡ di kartu akun). Setiap kegagalan protokol bermuara ke `FallbackWebView` — protokol tidak pernah menjadi satu-satunya jalan.

Alur end-to-end (dirinci di §2–§7):

```
Login sekali di WebView (atau import cookie)
  → cookie muse.ai dibaca dari cookie store profil terisolasi
  → POST /api/auth/check            (cek sesi)
  → POST /api/hatch/vm/wake → lease-vm → token   (dapat gateway + auth_token)
  → WSS + Noise_XX_25519_AESGCM_SHA256 handshake
  → POST /chat/subscribe (stream 1)
  → POST /chat/stream {items, node_id}  (stream N)
  → event JSON lines: delta.text_append … delta.message_done / agent.status
  → selesai (atau approval → POST /approvals/{id}/decide → lanjut streaming)
Kuota dibaca lewat jalur TERPISAH (HTTPS + Next.js Server Action, bukan Noise).
```

---

## 2. (a) Autentikasi / login — sesi & cookie

**Tidak ada login username/password di kode protokol.** Satu-satunya kredensial adalah **cookie sesi `muse.ai`** yang diperoleh dengan salah satu dari dua cara:

1. **Login normal di WebView** — pengguna login sekali di WebView profil terisolasi per akun; cookie tersimpan di cookie store platform itu.
2. **Import cookie** (README §2) — tempel JSON array / Netscape `cookies.txt` / header HTTP `Cookie:` di dialog "新增账号". Hanya `muse.ai` saja sudah cukup untuk chat + kuota, tapi **tanpa cookie `.meta.com` email tidak bisa dikenali otomatis** (akun tampil sebagai "已登录账号" + tombol "手动改名"). Import `muse.ai` + `meta.com` sekaligus direkomendasikan; email lalu dibaca dari `accountscenter.meta.com`.

### Dari mana `cookie_header` berasal

`session_manager.rs`, `read_protocol_cookie_header_for_key()` (baris ~11174):

```rust
async fn read_protocol_cookie_header_for_key(
  &self, app: &AppHandle, key: &AccountKey,
) -> Result<String, String> {
  // ...
  let spec = resolve_provider(&key.provider_id)...; // entry_url = https://muse.ai/
  #[cfg(target_os = "macos")]
  { let (header, _) = platform::read_macos_cookies_for_url(app, parsed_uuid, url).await?; ... }
  #[cfg(windows)]
  { let (header, _) = self.read_windows_cookies_for_url(app, key, url).await?; ... }
  #[cfg(mobile)]
  { let specs = platform::mobile::export_profile_cookies(app, &key.uuid, spec.allowed_hosts, urls).await?; ... }
}
```

Artinya cookie dibaca langsung dari cookie store WebView/WKWebView per profil (macOS: `WKWebsiteDataStore` per UUID; Windows: WebView2 `UserDataFolder`; mobile: `export_profile_cookies`), lalu dirangkai menjadi satu header `name=value; name2=value2` oleh `read_multi_host_cookie_header()` (baris ~8272). Tidak ada token refresh terpisah — kalau cookie mati, satu-satunya jalan adalah login ulang di WebView.

### Header HTTP yang dipakai

`protocol_muse.rs`, `muse_headers()` — setiap request REST membawa cookie + header peniru browser:

```rust
const MUSE_ORIGIN: &str = "https://muse.ai";
// muse_headers(): Cookie, Origin: https://muse.ai, Referer: https://muse.ai/,
// Accept: application/json, sec-ch-ua: "Chromium";v="136", ...,
// sec-ch-ua-mobile: ?0, sec-ch-ua-platform: "macOS",
// sec-fetch-site: same-origin, sec-fetch-mode: cors, sec-fetch-dest: empty
// + User-Agent Chrome/136 via CHROME_UA di protocol_client.rs
```

### Cek sesi

`auth_check()` (`protocol_muse.rs`):

```rust
let resp = client.post(format!("{MUSE_ORIGIN}/api/auth/check"))
  .headers(muse_headers(cookie_header))
  .json(&serde_json::json!({}))
  .send().await;
// 401/403 → NeedsAuth("Muse 登录已过期")
// body {"ok": true} → Ok(true); selain itu → NeedsAuth / FallbackWebView
```

---

## 3. (b) "Gateway" — endpoint REST, bukan GraphQL

Tidak ada query/mutation GraphQL. Yang ada adalah empat endpoint REST di `https://muse.ai`, semuanya di `fetch_gateway_creds()` (`protocol_muse.rs`, ~baris 530–660):

| Langkah | Endpoint | Body | Hasil |
|---|---|---|---|
| 1. Bangunkan VM | `POST /api/hatch/vm/wake` | `{"retry_count": 0}` | Diabaikan hasilnya (fire-and-forget) |
| 2. Sewa VM | `POST /api/hatch/lease-vm` | `{"vmType": "standard"}` lalu `"hatch_vm"` | `status:"assigned"`, `gatewayUrl`, `vmId`/`vmName` |
| 3. Minta token | `POST /api/hatch/token` | `{"vmAddress": gateway_url, "vmName": vm_name}` | `token` (auth_token), kadang `notary_token` |
| 4. Token notaris (cadangan) | `POST /api/hatch/noise-notary-token` | `{"vmName": vm_name}` | `notaryToken` / `notary_token` |

Aturan penting:

- Kredensial gateway di-cache **240 detik** (`CREDS_CACHE_TTL`), kunci cache = SHA-256 dari (cookie + proxy URL). Struct-nya `MuseGatewayCreds { vm_id, gateway_url, auth_token, notary_token }`.
- **CVM (Confidential VM) = jalan buntu:** jika `notary_token` diawali `delegation.` → langsung `FallbackWebView("机密 VM (CVM) 需网页端证明…")`. Ini satu-satunya deteksi CVM di jalur REST; deteksi kedua ada di handshake Noise (§4).
- 401/403 di langkah mana pun → `NeedsAuth` (sesi kedaluwarsa).
- Gagal sewa VM / tidak ada token → `FallbackWebView`, bukan error fatal.

**Implikasi untuk rebuild:** endpoint-endpoint ini tidak berdokumen dan bisa berubah nama/body-nya kapan saja. Tidak ada versioning terlihat di path-nya.

---

## 4. (c) WebSocket Noise — handshake, enkripsi, frame

### URL WebSocket

`resolve_noise_ws_url()` (`protocol_muse.rs`):

```rust
const DEFAULT_MUSE_NOISE_WS: &str = "wss://hatch.metaaivm.com/v1/noise";
// gateway https://<host> → wss://<host>/v1/noise (path dipaksa ke /v1/noise)
// host HARUS *.metaaivm.com / *.muse.ai / *.meta.ai —
// selain itu fallback ke DEFAULT_MUSE_NOISE_WS
```

Koneksi dibuat di `connect_muse_noise()` (~baris 1440–1560):

- TCP dibuka lewat `proxy_bridge::connect_proxied_tcp()` (proxy per akun), lalu `tokio_tungstenite::client_async_tls()` dengan timeout 12 detik. **Dua percobaan:** percobaan ke-1 pakai gateway dari lease + kredensial cache; percobaan ke-2 pakai URL default + kredensial baru.
- Query string WS: `vm_id`, `auth_token`, `notary_token` (opsional), `app_id=hatch-web`, `request_id=<UUID v4>`. **Perhatikan: `auth_token` dikirim sebagai query parameter URL (bukan header)** — ini bocor ke log server/proxy; di Kotlin nanti harus diperlakukan sebagai rahasia.

### Handshake Noise

Menggunakan crate Rust **`snow` 0.9**, pola persis seperti brief:

```rust
const NOISE_PATTERN: &str = "Noise_XX_25519_AESGCM_SHA256";
let builder = snow::Builder::new(NOISE_PATTERN.parse().unwrap());
let keypair = builder.generate_keypair()?;                       // ephemeral X25519
let mut hs = builder.local_private_key(&keypair.private).build_initiator()?;
// Msg 1: hs.write_message(&[], &mut buf) → kirim sebagai WS Binary
// Msg 2: baca WS Binary → hs.read_message(&msg2, &mut buf)
//   → jika payload mengandung "confidential" → CVM → FallbackWebView
// Msg 3: hs.write_message(&[], &mut buf) → kirim
let transport = hs.into_stateless_transport_mode()?;            // selesai
```

Poin-poin teknis yang wajib ditiru di Kotlin:

- **Pola XX, initiator, payload handshake kosong** (ketiga pesan `write_message(&[])` / `read_message` tanpa payload aplikasi). Tidak ada prologue khusus yang terlihat di kode (snow default: prologue kosong).
- **`StatelessTransportState`, bukan transport state biasa.** Nonce dikelola manual: `send_nonce` dan `recv_nonce` mulai dari 0, naik 1 per pesan. Ini memungkinkan beberapa stream (subscribe + chat + approvals) multipleks di satu koneksi.
- Buffer handshake 65.535 byte; timeout Msg 2 = 10 detik.

### Format frame (Noise sudah terbuka)

Setiap pesan aplikasi dienkripsi sebagai **satu atau beberapa frame Noise**, masing-masing dikirim sebagai **satu pesan WS Binary**. `encrypt_noise_request()`:

```rust
const MAX_NOISE_CHUNK: usize = 65489; // 65535 − 16 (tag AEAD) − margin
// plaintext per chunk = Chunk{1: chunk_id (u64 acak), 2: index, 3: total, 4: bytes}
// tiap chunk → transport.write_message(send_nonce, plain, out) → out = cipher + 16 byte tag
// send_nonce += 1 per chunk
```

Penerima (`read_next_event()`): dekripsi per frame dengan `recv_nonce`, decode Chunk, kumpulkan berdasarkan `chunk_id` sampai `entry.len() == total`, lalu gabungkan berurutan. Pesan yang gagal decode Protobuf **dilewati diam-diam** (`continue`) — perilaku toleran yang menyembunyikan error parsing.

### Amplop Protobuf di dalam Noise (HTTP-over-Noise)

Tiga lapis bersarang (semua field di-hardcode, tanpa `.proto`):

```
ServiceRequest {
  1: service: uint     // 0 = daemon (dihilangkan bila 0), 1 = sentinel
  2: ServiceFrame: bytes
}
ServiceFrame {
  1: stream_id: uint
  2: AppRequest: bytes        // untuk request
  3: Response: bytes          // untuk respons
  4: BodyChunk: bytes         // untuk streaming body
  5: Reset: bytes             // {1: code, 2: reason}
}
AppRequest {
  1: verb: string             // "GET" / "POST"
  2: path: string             // mis. "/chat/stream"
  3: headers: bytes (berulang) // tiap header = {1: name, 2: value}
       // selalu: Accept-Encoding: identity
       // bila body non-empty / bukan GET: content-type: application/json
  4: body: bytes
  5: stream: bool = true
}
Response { 1: status: uint, 3: body: bytes, 4: end_body: bool }
BodyChunk { 1: data: bytes, 2: end_body: bool }
```

Konstanta layanan: `SERVICE_DAEMON = 0`, `SERVICE_SENTINEL = 1`.

---

## 5. (d) Protobuf — codec tulisan tangan

Tidak ada `.proto`, tidak ada codegen. `PbWriter` / `pb_decode()` (`protocol_muse.rs`, ~baris 660–800) adalah codec minimal:

```rust
pub struct PbWriter(Vec<u8>);   // varint, tag(field<<3|wire), uint/bool/bytes/string
pub fn pb_decode(buf: &[u8]) -> Result<Vec<PbField<'_>>, String>;
// PbField { field: u32, int: Option<u64>, bytes: Option<&[u8]> }
// wire type yang didukung: 0 (varint), 2 (length-delimited), 1 (64-bit, dilewati), 5 (32-bit, dilewati)
```

Satu-satunya unit test di file ini justru menguji codec + pola Noise ini:

```rust
#[test] fn pb_codec_roundtrip_and_noise_pattern_valid() { /* … */ }
```

**Untuk Kotlin ini kabar baik:** seluruh skema pesan muat dalam satu tabel field (lihat §4) dan codec-nya ±150 baris. Tidak perlu `protoc` sama sekali — atau, kalau mau rapi, tulis `.proto` sendiri dari tabel itu dan generate via `protobuf-kotlin-lite` (lihat §8).

---

## 6. (e) Kirim & terima pesan

### Kirim — `send_and_stream_reply()` (~baris 2080–2130)

```rust
// 1. connect_muse_noise() → MuseNoiseConn
// 2. stream_id 1, SERVICE_DAEMON, POST /chat/subscribe, body {"delta_stream": true}
// 3. upload lampiran (bila ada) → upload_muse_attachments()
// 4. stream_id baru, POST /chat/stream, body:
//    {"items": [...], "node_id": "<uuid>", "capabilities": ["delta_stream"]}
```

Item chat: `{"type":"text","text": prompt}`; gambar ≤ 4 MB dikirim inline sebagai `{"type":"image","mime_type":…,"data_base64":…,"filename":…}`; file lebih besar / non-gambar di-upload dulu per chunk **512 KB** (`MUSE_FS_CHUNK_BYTES = 524_288`) via `POST /fs/write` (`{path, data_base64, overwrite, append, create_parent}`) ke `workspace/user/files/<nama>_<idx>_<6 hex><ext>`, lalu dikirim sebagai `{"type":"file_ref","path": rel_path, …}`.

### Terima — `stream_muse_reply()` + `process_muse_event_line()`

Byte dari stream subscribe (stream 1) dikumpulkan menjadi baris JSON `{event, payload}`. Event yang ditangani:

| Event | Arti |
|---|---|
| `delta.message_start` | Reset state pesan |
| `delta.text_append` | `payload.text` ditambahkan ke balasan; emit progres ke UI tiap ≥8 karakter / 40 ms |
| `delta.message_done` | Ambil teks dari `payload.transcript.messages[]` (role assistant) bila streaming teks kosong; kumpulkan link & media; set `settle_deadline` +2 detik |
| `agent.status` | `payload.activity_code` (`idle`/`ready`/`done`/… = selesai; mengandung `approv`/`permission`/`consent`/`confirm` = cek approval). `idle` + `saw_message_done` + ada teks/media → selesai |
| `tool.*` / event approval lain | Reset settle deadline; cek `GET /approvals` |

Media di balasan: part bertipe `image`/`video`, URL `/fs/raw/`, atau ekstensi media → gambar diunduh ulang via `fetch_media_as_data_url()` (cookie ikut dikirim, maks 4 MB) menjadi `data:` URL; video dibiarkan sebagai URL.

Batas waktu: **hard deadline 240 detik**, idle deadline 90 detik (diperpanjang ke 75 detik tiap ada event). Balasan kosong sampai akhir → `FallbackWebView("Muse Noise 暂未收到完整回复…")`.

### Approval (izin tool) — layanan Sentinel

- Cek: `GET /approvals` (service `SERVICE_SENTINEL`) → cari item `status == "pending"` di `pending_approvals`/`pending`/`approvals`/`items`.
- Putuskan: `POST /approvals/{approval_id}/decide` (service Sentinel), body:
  `{"approval_id", "decision": "allow_once"|"allow_always"|"deny"|"deny_always", "notification_channel": "ui", "always_scope"?, "expected_message_revision"?}`.
  `"allow"` dinormalisasi ke `"allow_once"`. Setelah decide, streaming dilanjutkan dengan `approval_id` itu masuk daftar `ignored_ids`.
- Selama streaming, approval dicek berkala (tiap 2,5 detik saat tidak ada teks) — jadi latensi deteksi approval bisa sampai ~2,5 detik.

---

## 7. (f) Baca kuota/token — BUKAN lewat Noise

**Jalur kuota sepenuhnya terpisah dari channel Noise.** `fetch_account_status()` (`protocol_muse.rs`, ~baris 490–530):

1. `auth_check()` dulu (401/403 → `NeedsAuth`).
2. `POST https://muse.ai/` dengan header **`next-action: <action_id>`** dan body `[{"includeAgreement":true}]`, `Accept: text/x-component`, `Content-Type: text/plain;charset=UTF-8`. Ini adalah **Next.js Server Action** bernama `fetchSubscriptionAction`.
3. `action_id` default di-hardcode: `40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63`. Kalau request gagal, `discover_muse_sub_action_id()` men-scrape halaman utama, mengunduh sampai 12 file `/_next/static/*.js`, dan mencari `createServerReference("<hex 32–64>", …, "fetchSubscriptionAction")`. **Fakta bahwa repo ini butuh penemuan runtime membuktikan ID ini sudah pernah berubah.**
4. Respons adalah format RSC (React Server Components) multi-baris; `parse_muse_subscription_response()` memindai tiap baris, parse JSON, dan mencari node `subscription.usage` secara rekursif (kedalaman maks 4) via `map_muse_subscription_value()` / `find_muse_sub_in_value()`.

Field yang dibaca (nama camelCase dan snake_case keduanya diterima):

- `subscriptionType` (`PAID`/`COMPLIMENTARY`/`FREE`), `tier.name`, `usageRowLabel` (fallback: nama tier)
- `usage.state` (`UNLIMITED` → persen disembunyikan), `usage.percentUsed`, `usage.quotaStatus` (`DEPLETED` → 100%), `usage.resetsAt` (epoch → "约 X 分钟/小时/天后重置")
- `usageRowValueLabel` ("已使用 42%"), `topupBalance` / `topupTotal` → persen terpakai token tambahan = `(total − balance) / total`
- Hasil akhir: `QuotaDetail { plan_label, plan_value, plan_subtext, plan_used_percent, extra_label, extra_value, extra_subtext, extra_used_percent }`; persen sisa = `100 − used`.

Unit test di repo memvalidasi parsing ini dengan contoh RSC (`percentUsed: 42.4` → "已使用 42%", sisa 58%, topup terpakai 70%).

**Catatan untuk Muse Hub:** pola ini SAMA dengan yang sudah dipakai Circle-Muse v0.29+ (`fetchSubscriptionAction`) — jadi jalur kuota ini sudah dikenal tim dan relatif paling stabil. Yang baru dari ldjx7 hanyalah pembungkusnya (discovery + parsing defensif).

---

## 8. (g) Fallback ke WebView — kapan & bagaimana

### Kapan fallback terjadi

Enum `ProtocolOutcome<T>` (`protocol_client.rs`, baris ~30):

```rust
pub enum ProtocolOutcome<T> {
  Ok(T),
  NeedsAuth(String),
  NeedsApproval { partial_text: String, thread_url: Option<String>, approval: DirectApprovalRequest },
  FallbackWebView(String),
}
```

Hampir semua kegagalan di `protocol_muse.rs` mengembalikan `FallbackWebView`, antara lain:

| Pemicu | Contoh pesan |
|---|---|
| WS gagal/timout (2 percobaan habis) | "Muse Noise WS 连接失败/超时" |
| Noise Msg1/Msg2/Msg3 gagal | "Noise Msg2 解密失败" |
| Payload Msg2 mengandung `confidential` (CVM) | "Muse CVM 机密实例需走网页端" |
| `notary_token` diawali `delegation.` (CVM) | "机密 VM (CVM) 需网页端证明，自动回退 WebView" |
| Lease VM gagal / token kosong | "Muse VM 暂未分配，回退 WebView" / "Muse 缺少 gateway auth_token" |
| HTTP client gagal init | "初始化 Muse 协议客户端失败" |
| Kirim subscribe/stream gagal | "Muse chat.subscribe 发送失败" |
| Stream kosong sampai timeout | "Muse Noise 暂未收到完整回复，切换 WebView 兜底" |
| Approval decide gagal / HTTP non-2xx | "Muse 提交审批失败…" |

### Bagaimana fallback dijalankan

- **Di level orkestrasi** (`session_manager.rs`): hasil `FallbackWebView` untuk refresh kuota hanya menampilkan notice + mempertahankan nilai kuota lama; untuk kirim pesan, UI diberi tahu agar pengguna beralih ke WebView. Fallback bersifat **per operasi** — kegagalan satu pesan tidak mematikan mode protokol untuk akun itu.
- **Di level UI** (`src/main.ts`): setiap akun punya toggle `lightweightChat` / `usesNativeDirectStage(acc)` — tombol "切换网页隔离模式" ⇄ "切换轻量原生对话". Pengguna bisa kembali ke WebView dengan satu klik kapan saja, dan sebaliknya.
- **Di level platform:** mobile hanya membuka satu sesi akun dalam satu waktu, tanpa background keepalive — jadi fallback di mobile praktis berarti "buka WebView akun itu".
- **Anti-rate-limit sebagai pelengkap:** pengaturan "同代理仅保活当前账号" (default ON), interval refresh kuota default 15 menit (0–120, 0 = manual), dan jeda 1,2 detik antar refresh akun berproxy sama. Ini bukan fallback, tapi pagar pengaman agar channel protokol tidak memicu pembatasan Meta.

**Kesimpulan bagian ini: WebView bukan sekadar fallback — WebView adalah tempat login terjadi, tempat CVM dilayani, dan tempat segala sesuatu yang tidak dipahami protokol berakhir. Protokol adalah optimasi, bukan pengganti.**

---

## 9. Alur lengkap (login → kirim → terima → baca kuota)

1. **Login:** sekali di WebView profil terisolasi (atau import cookie `muse.ai` + `.meta.com`). Tidak ada kredensial lain yang disimpan.
2. **Cek sesi:** `POST /api/auth/check` dengan cookie. 401/403 → minta login ulang.
3. **Dapat gateway:** `vm/wake` → `lease-vm` (standard → hatch_vm) → `token` (+ `noise-notary-token` bila perlu). Cache 240 detik. CVM → fallback WebView.
4. **Buka channel:** `WSS https://<gateway>/v1/noise?vm_id&auth_token&app_id=hatch-web&request_id` → handshake Noise XX (Msg1 → Msg2 → Msg3, `snow`) → `StatelessTransportState`, nonce 0/0.
5. **Kirim:** `POST /chat/subscribe` (stream 1) → upload lampiran bila ada (`/fs/write` per 512 KB atau inline base64) → `POST /chat/stream {items, node_id, capabilities:[delta_stream]}`.
6. **Terima:** dekripsi frame → rakit chunk (maks 65.489 byte/chunk) → baris JSON event → `delta.text_append` (streaming) → `delta.message_done` + `agent.status: idle` + settle 2 detik → selesai. Approval di tengah jalan → `GET /approvals` → `POST /approvals/{id}/decide` → lanjut streaming.
7. **Kuota (jalur terpisah):** `POST /` + header `next-action: fetchSubscriptionAction` → parse RSC → `percentUsed` / `topupBalance` / `topupTotal` → persen sisa & reset.

---

## 10. Feasibility reproduksi di Kotlin native Android

### 10.1 Pustaka yang tersedia

| Kebutuhan | Pustaka JVM/Android | Status (per 5 Des 2026) |
|---|---|---|
| WebSocket | **OkHttp** (`okhttp3`) — `newWebSocket()` | Sangat matang, standar industri; sudah umum di proyek Android |
| WebSocket (alt.) | **Ktor Client** ( CIO / OkHttp engine) | Matang, coroutines-native; cocok bila proyek sudah memakai Ktor |
| HTTP REST | **OkHttp / Retrofit** | Matang |
| Protobuf | **`com.google.protobuf:protobuf-kotlin-lite` + `protobuf-javalite`** | Resmi Google, aktif (rilis terakhir 18 Sep 2026 di Maven Central). Direkomendasikan untuk Android. Alternatif: **Square Wire** (generate Kotlin) |
| Protobuf (alt.) | Codec tulisan tangan (±150 baris, port dari `PbWriter`/`pb_decode`) | Paling ringan; tidak perlu `protoc` karena skema hanya segelintir field |
| Noise protocol | **`signalapp/noise-java`** (fork `rweather/noise-java`, grup Maven `org.signal.forks`, MIT) | **Tersedia di Maven Central tapi nyaris tidak terawat**: 76 commit, 9 star, 0 release; upstream terakhir diperbarui Mar 2024. Berfungsi sebagai referensi, bukan dependensi yang bisa diandalkan jangka panjang |
| Noise protocol (alt.) | **`com.github.auties00:noise-java:1.2`** (2021, via JitPack/Maven) | Usang (2021); tidak disarankan |
| Noise protocol (alt.) | **Tulis sendiri di atas JCE / BouncyCastle** | Primitif tersedia penuh: X25519, AES-GCM, SHA-256, HKDF (BouncyCastle `bcprov-jdk18on`, terawat). Noise XX dari nol ≈ 300–500 baris + wajib diuji dengan test vector resmi noiseprotocol.org |
| Noise protocol (alt.) | **Port dari `lux-watch` / `muse-echo`** (proyek Kotlin Android open-source yang mengimplementasikan `Noise_XX_25519_AESGCM_SHA256` + HTTP-over-Noise Protobuf untuk perangkat Muse) | Bukti bahwa port Kotlin untuk protokol yang SAMA sudah ada dan berjalan di Android; tapi targetnya API gadget Meta, bukan endpoint hatch-VM — perlu verifikasi interoperabilitas, bukan copy-paste |
| Noise protocol (alt.) | **Rust `snow` via JNI/NDK** (fidelity tertinggi dengan ldjx7) | Paling akurat, tapi menambah toolchain NDK + JNI boundary + ukuran APK; kompleksitas build naik signifikan |
| Cookie per profil | **Android WebView `MULTI_PROFILE`** + `CookieManager` | Sudah dipakai Circle-Muse; ekspor cookie ke header string itu mudah |
| JSON streaming | **kotlinx.serialization / Moshi / Gson** | Matang |

**Ringkasan pustaka:** WebSocket, HTTP, Protobuf, dan cookie semuanya **tersedia dan matang**. Satu-satunya lubang adalah **Noise**: tidak ada pustaka Noise Kotlin/Android kelas produksi yang terawat di Maven Central. Ini adalah satu-satunya dependensi yang harus ditulis/dibawa sendiri.

### 10.2 Perkiraan tingkat kesulitan

| Modul | Kesulitan | Perkiraan usaha |
|---|---|---|
| REST `lease-vm`/`token` + `auth_check` | Rendah | 2–4 hari |
| Kuota via `fetchSubscriptionAction` + discovery | Rendah–Sedang | 3–5 hari (pola sudah dikenal tim dari v0.29+) |
| Codec Protobuf tulisan tangan | Rendah | 1–2 hari |
| Noise XX handshake + stateless transport + chunking | **Sedang–Tinggi** | 1–2 minggu termasuk test vector resmi + uji live |
| Multiplex stream + parser event + approval flow | Sedang | 1 minggu |
| Upload lampiran (`/fs/write` chunked) + media balasan | Sedang | 3–5 hari |
| Hardening: reconnect, backoff, proxy per akun, deteksi CVM, rate-limit | Sedang (berkelanjutan) | Berjalan terus |
| **Total untuk PoC satu akun kirim→terima→kuota** | | **≈ 3–5 minggu kerja fokus** (dengan catatan di §10.3) |

### 10.3 Tiga risiko terbesar

1. **API privat tanpa kontrak — Meta bisa mematikan channel ini sepihak, tanpa pemberitahuan.** Semua endpoint (`/api/hatch/*`, `/v1/noise`, `/chat/*`, `/fs/*`, Server Action `fetchSubscriptionAction`) tidak berdokumen dan tidak berversi. Bukti drift sudah ada di dalam repo: ID Server Action harus ditemukan ulang dari file JS (`discover_muse_sub_action_id`), dan ada fallback URL default karena gateway bisa berubah. Perubahan sekecil apapun — nama field Protobuf, path WS, header wajib baru, attestation — membuat channel mati total sampai seseorang me-reverse ulang dari WebView.
2. **Risiko akun: deteksi bot / pembatasan / pemblokiran.** Channel ini memakai cookie sesi pengguna + meniru header Chrome untuk mengakses endpoint internal. Dipakai oleh 10 akun dari satu perangkat/IP, pola trafiknya (polling kuota, keepalive, banyak VM lease) mudah dikenali sebagai otomatisasi. Konsekuensinya berjenjang: dipaksa login ulang, rate-limit, sampai pembatasan akun. ldjx7 memitigasi dengan proxy per akun + keepalive 15 menit + jeda 1,2 detik antar akun — mitigasi yang harus ditiru, bukan diabaikan. Catatan: ini juga wilayah abu-abu ToS Meta; tidak ada jalan "resmi" untuk channel ini.
3. **CVM (Confidential VM) bisa menutup pintu sepenuhnya.** ldjx7 sudah punya dua deteksi CVM (`notary_token` berawalan `delegation.` dan payload handshake mengandung `confidential`) yang keduanya berujung fallback WebView. Jika Meta memigrasikan semua VM ke CVM — yang memang arah produk mereka — maka channel Noise **tidak lagi bisa dipakai sama sekali**, dan seluruh investasi protokol menjadi sia-sia. Ini risiko eksistensial, bukan sekadar bug.

Risiko tambahan yang tidak kalah penting: **tidak ada test vector resmi untuk framing Meta** (chunking 65.489 byte, amplop ServiceRequest/ServiceFrame, nomor field) — kebenaran implementasi hanya bisa dibuktikan dengan uji live memakai akun + VM sungguhan, yang tidak bisa dilakukan dari VM studi ini (muse.ai diblokir dari VM; tidak ada login yang dilakukan).

### 10.4 Apakah fallback WebView tetap wajib?

**Ya, wajib — tanpa kecuali.** Alasannya:

- Login & refresh sesi hanya terjadi di WebView (protokol tidak punya alur login sendiri).
- CVM hanya bisa dilayani WebView.
- Setiap kegagalan protokol di ldjx7 bermuara ke WebView; menghapus fallback berarti satu perubahan Meta = aplikasi mati total.
- ldjx7 sendiri — proyek yang protokolnya sudah jadi — tetap menjadikan WebView mode default dan protokol sebagai opt-in per akun.

---

## 11. Verdict

### **LAYAK DENGAN CATATAN** — untuk tahap awal rebuild

Channel native ldjx7 **layak direproduksi secara teknis** (semua primitif tersedia di Android; bahkan sudah ada port Kotlin independen untuk protokol Noise yang sama), tetapi **tidak layak menjadi fondasi hari pertama rebuild**. Alasannya:

- Satu-satunya dependensi tanpa pengganti matang (Noise) harus ditulis/dibawa sendiri.
- Seluruh channel berdiri di atas API privat tanpa kontrak, dengan risiko CVM yang bisa mematikannya permanen.
- Kebenarannya belum bisa dibuktikan tanpa uji live di perangkat sungguhan.

### Alternatif yang masuk akal (rekomendasi)

1. **Rebuild v1 tetap WebView dulu** (fondasi yang sudah terbukti): multi-profile isolation per akun, cookie store per akun, dan perbaiki DOM-bridge yang rapuh — ganti polling `MutationObserver` dengan hook yang lebih terarah + JS bridge kecil yang eksplisit. Ini yang langsung memperbaiki bug v0.36.
2. **Riset protokol berjalan paralel sebagai modul terpisah** (`:muse-protocol`): port `protocol_muse.rs` ke Kotlin dengan test harness sendiri — unit test melawan test vector Noise resmi + recorded vectors dari ldjx7, lalu satu smoke test live di satu akun (login → kirim "OK" → terima → baca kuota), mengikuti pola `smoke test` yang sudah ada di `session_manager.rs` (~baris 23473).
3. **Promosikan protokol menjadi opt-in per akun (⚡) hanya setelah** bertahan ≥ 2 minggu live di perangkat nyata tanpa fallback paksa, dengan metrik fallback tercatat.
4. **Jangan pernah menghapus WebView.** Jadikan ia fallback permanen + satu-satunya jalan login & CVM, persis seperti desain ldjx7.

---

## 12. Yang tidak bisa dipastikan dari baca kode saja (kejujuran studi)

- Apakah endpoint `/api/hatch/lease-vm`, `/api/hatch/token`, dan `wss://hatch.metaaivm.com/v1/noise` **masih merespons seperti yang tertulis** hari ini — tidak ada request live yang dilakukan.
- Apakah `DEFAULT_MUSE_SUB_ACTION_ID` (`40e0249e…`) **masih berlaku** — repo ini sendiri menyiapkan discovery runtime karena ID ini bisa berubah.
- Apakah ada header/attestation tambahan yang kini diwajibkan Meta (mis. bukti CVM, `sec-ch-ua` versi Chrome baru) — header di kode ini membeku di Chrome 136.
- Apakah pola Noise persis sama di semua gateway region (`us-east.metaaivm.com` dll.) atau ada variasi prologue/payload.
- Apakah rate-limit Meta untuk pola ini sudah berubah sejak repo ini ditulis.
- Perilaku relay multi-akun (round-robin, cooldown) di ldjx7 tidak didalami karena tugas ini fokus pada channel Muse 1:1; relay grup memanggil `send_and_stream_reply()` yang sama per anggota (`session_manager.rs` ~baris 12259 & 23171).

## 13. Referensi file (peta cepat)

| Topik | File & lokasi |
|---|---|
| Konstanta & creds gateway | `src-tauri/src/protocol_muse.rs` baris 1–60 (`MUSE_ORIGIN`, `DEFAULT_MUSE_NOISE_WS`, `NOISE_PATTERN`, `MuseGatewayCreds`, cache 240 dtk) |
| Header browser | `protocol_muse.rs` `muse_headers()` (~baris 100) |
| Auth check | `protocol_muse.rs` `auth_check()` (~baris 145) |
| Kuota (Server Action) | `protocol_muse.rs` `fetch_account_status()`, `post_muse_sub_action()`, `discover_muse_sub_action_id()`, `map_muse_subscription_value()` (~baris 200–530) |
| Lease VM + token | `protocol_muse.rs` `fetch_gateway_creds()` (~baris 530–660) |
| Codec Protobuf | `protocol_muse.rs` `PbWriter`, `pb_decode()`, `pb_get()` (~baris 660–800) |
| Enkripsi request + chunking | `protocol_muse.rs` `encrypt_noise_request()` (~baris 800–850) |
| Koneksi + handshake Noise | `protocol_muse.rs` `connect_muse_noise()`, `MuseNoiseConn` (~baris 850–1000 & 1440–1560) |
| Parser event streaming | `protocol_muse.rs` `stream_muse_reply()`, `process_muse_event_line()` (~baris 1700–2080) |
| Kirim pesan | `protocol_muse.rs` `send_and_stream_reply()` (~baris 2080–2130) |
| Approval | `protocol_muse.rs` `fetch_pending_approval()`, `resolve_approval_and_resume()`, `build_muse_approval_request()` |
| Enum hasil | `src-tauri/src/protocol_client.rs` `ProtocolOutcome` (~baris 30) |
| Orkestrasi + fallback | `src-tauri/src/session_manager.rs` (~baris 11174 cookie, 11379 kuota, 12259 kirim, 23473 smoke test) |
| Provider Muse | `src-tauri/src/providers.rs` `builtin_provider_specs()` (muse.ai, allowed_hosts) |
| Dependensi | `src-tauri/Cargo.toml` (`snow 0.9`, `tokio-tungstenite 0.26`, `reqwest 0.13`) |
| Kredit upstream | `README.md` baris 293 (`qybaihe/botark`) |
