# M3 — Kirim + Terima Satu Pesan via Noise (PoC Protokol Native)

Milestone 3 dari PoC relay native antar akun Muse Hub: koneksi
WebSocket Noise, handshake Noise XX (M1), framing Chunk + codec
Protobuf tulisan tangan, kirim `POST /chat/subscribe` +
`POST /chat/stream`, terima event streaming sampai selesai,
plus sinyal approval dan fungsi decide (Sentinel).

Status: **SELESAI — kode + unit test hermetic + CI hijau** (run
47525120268). Tidak ada APK
yang dirilis untuk M3. Tidak ada perubahan pada alur WebView /
Dashboard / Chat. M1/M2 tidak diubah kecuali `NativeOutcome`
bertambah satu varian (`NeedsApproval`, sudah diantisipasi dok
M2: "tanpa NeedsApproval — itu M3+").

> Acuan: `docs/ldjx7-feasibility.md` §4 (WS Noise + framing +
> amplop Protobuf), §5 (codec), §6 (kirim/terima + approval),
> plus `protocol_muse.rs` di `~/workspace/ldjx7-ref/` (studi saja,
> tidak diubah).

## Yang dibuat

### Implementasi — `app/src/main/java/com/masdien/musehub/core/native/`

| File | Isi |
|---|---|
| `NativeOutcome.kt` (diubah) | Tambah varian `NeedsApproval(partialText, approval)` — server minta izin di tengah streaming. Bukan error; pemanggil WAJIB tampilkan ke user, jangan auto-decide. |
| `NoiseWsUrl.kt` | `resolveNoiseWsUrl()` (gateway → `wss://<host>/v1/noise`, host harus `*.metaaivm.com` / `*.muse.ai` / `*.meta.ai`, selain itu default `wss://hatch.metaaivm.com/v1/noise`) + `buildNoiseWsUrl()` (query `vm_id`, `auth_token`, `notary_token` opsional, `app_id=hatch-web`, `request_id=<UUID v4>`). Timeout koneksi 12 dtk, Msg2 10 dtk. |
| `MuseProtobuf.kt` | Codec Protobuf tulisan tangan (port `PbWriter` / `pb_decode`): varint, tag, uint/bool/bytes/string; decode gagal → null. Amplop: `ServiceRequest` / `ServiceFrame` / `AppRequest` / `Response` / `BodyChunk` / `Reset` / `Chunk`, dengan aturan omit field 0/kosong ikut writer ldjx7 (`stream` selalu `true`). Konstanta `SERVICE_DAEMON = 0`, `SERVICE_SENTINEL = 1`. |
| `NoiseChunker.kt` | `MAX_NOISE_CHUNK = 65489`; `splitIntoChunks()`; `ChunkAssembler` (rakit ulang per chunk_id, tahan chunk tidak berurutan + duplikat; `total <= 1` langsung jadi). |
| `MuseNoiseConnection.kt` | `NoiseSocket` (abstraksi WS biner — bisa dipalsukan di test) + `OkHttpNoiseSocketFactory` / `OkHttpNoiseSocket` (OkHttp `newWebSocket`, `open()` menunggu onOpen sampai timeout koneksi) + `SubLineBuffer` (port `push_sub_bytes`) + `MuseNoiseConnection`: `sendRequest()` (amplop → chunk → enkripsi per chunk, nonce naik 1 per chunk), `readNextEvent()` (dekripsi → rakit chunk → decode amplop → `Response`/`BodyChunk`/`Reset`; frame gagal decode dilewati diam-diam tapi DIHITUNG di `skippedDecodeCount`), `unaryJson()` (request-response tunggal, body stream lain didorong ke baris subscribe), `fetchPendingApproval()` (`GET /approvals` Sentinel, 8 dtk), `decideApproval()` (`POST /approvals/{id}/decide`, 15 dtk). |
| `MuseApproval.kt` | `DirectApprovalRequest` / `DirectApprovalOption` (port `storage.rs` + `build_muse_approval_request`); `mapDecisionOption()` (label Indonesia); `normalizeDecision()` (`allow` → `allow_once`, `allow_always_scoped` → `allow_always`); `buildDecideBody()` (`approval_id`, `decision`, `notification_channel: "ui"`, `always_scope` + `allow_always_scope` bila perlu, `expected_message_revision` bila ada); `isValidApprovalId()`; `findPendingApprovalItems()` (berbagai bentuk body `GET /approvals`). |
| `MuseEventParser.kt` | State machine event (port `process_muse_event_line`, teks saja): `delta.message_start` (reset), `delta.text_append` (akumulasi mentah — spasi ujung delta dipertahankan), `delta.message_done` (fallback teks dari `transcript.messages[]` role assistant bila streaming kosong; settle +2 dtk bila tidak ada kerja tertunda), `agent.status` (idle/ready/done/... + message_done + teks → selesai; approv/permission/consent/confirm → cek approval), event lain (`tool.*` reset settle; nama/ payload approval → cek approval / bangun request dari payload). `hasPendingWork()` ikut ldjx7. Media + link transcript SENGAJA tidak dipakai (M3 teks saja). |
| `MuseReplyStreamer.kt` | Penggerak streaming (port `stream_muse_reply`): hard deadline 240 dtk, idle deadline 90 dtk diperpanjang ke 75 dtk tiap ada event, settle +2 dtk, probe approval tiap 2,5 dtk saat teks diam ≥2 dtk. Akhir: approval → `NeedsApproval`; ada teks → `Ok`; kosong → `FallbackWebView`. Jam + channel bisa disuntik (test memakai jam/channel palsu). Pengaman putaran tanpa henti bila channel palsu mengembalikan null tanpa jam bergerak. |
| `MuseNoiseClient.kt` | Orkestrasi: `connectNoise()` (2 percobaan WS — (1) gateway lease + kredensial cache, (2) URL default + kredensial baru; gagal WS → coba lagi, gagal handshake/CVM → Fallback langsung; soket ditutup bila handshake gagal) + `sendAndStreamReply(getCreds, prompt)` dan overload `(creds, prompt)` + `resolveApprovalAndResume()` (konek baru → subscribe → ack 2 dtk → decide → streaming dengan id diabaikan) + `buildChatStreamBody()` (via org.json). |

### Alur kirim/terima

```
getCreds(forceRefresh=false) → kredensial M2
  → WS wss://<gateway>/v1/noise?vm_id&auth_token&app_id=hatch-web&request_id
    (gagal → percobaan 2: URL default + getCreds(true))
  → NoiseHandshake initiator: Msg1 → Msg2 (payload "confidential" → CVM → Fallback)
    → Msg3 → split() → StatelessTransport (nonce 0/0)
  → POST /chat/subscribe, stream 1, {"delta_stream": true}
  → POST /chat/stream, stream 2, {"items":[{"type":"text","text":prompt}],
      "node_id":"<uuid>","capabilities":["delta_stream"]}
  → event JSON lines: delta.text_append … delta.message_done (+settle 2 dtk)
    … agent.status idle → Ok(teks)
    … sinyal approval → NeedsApproval(partial_text, approval) — JANGAN auto-decide
    … kosong sampai deadline → FallbackWebView
```

## Divergensi yang didokumentasikan (bukan ditebak diam-diam)

1. **ServiceFrame di field 1 atau 2?** Writer ldjx7 menulis
   ServiceFrame di field **2** ServiceRequest, tapi reader-nya
   (`read_next_event`, baris 953) mengambil `pb_get(&sr, 1)`.
   Decoder M3 menerima KEDUANYA (field 2 didahulukan, lalu field
   1). Titik uji live M4 harus mencatat field mana yang tiba dari
   server sungguhan; bila sudah pasti, cabang yang salah boleh
   dihapus.
2. **Tidak ada `Log.*` di modul ini.** Pesan gagal decode hanya
   DIHITUNG (`skippedDecodeCount`), tanpa isi — sesuai brief
   ("catat di log debug non-secret, hitung saja"). Alasan teknis:
   `android.util.Log` di unit test JVM melempar (stub), seperti
   yang dialami M2 dengan org.json.
3. **Header WS:** `OkHttpNoiseSocketFactory` tidak mengirim header
   browser tambahan (Cookie/Origin/UA) — ldjx7 juga tidak (auth
   lewat query). Bila server live menolak, itu temuan M4.
4. **Teks saja:** media balasan, link markdown transcript, dan
   upload lampiran tidak diimplementasi (ditunda tahap lanjut,
   ikut brief M3).

## Unit test — `app/src/test/.../core/native/`

Hermetic (tanpa jaringan): soket palsu berbasis antrean,
server palsu di thread (handshake responder M1 sungguhan),
jam palsu, lookup approval stub. Semua token/cookie dummy.

| File | Yang diuji |
|---|---|
| `MuseProtobufTest.kt` (24 test) | Round-trip varint (0..MAX, -1L sebagai u64 max), tolak varint/bytes terpotong, field 0, wire tak dikenal; lewati wire 1/5; bool 0/1; AppRequest POST+body (header lengkap), GET tanpa body (tanpa content-type), GET+body & POST kosong (dengan content-type), body kosong di-omit, `stream` selalu tertulis; header round-trip; ServiceFrame Response/BodyChunk/Reset; ServiceRequest service 0 di-omit, Sentinel round-trip, fallback field 1; Response default status 200; BodyChunk/Reset; Chunk u64 max + default decode; decode invalid → null. |
| `NoiseWsUrlTest.kt` (11 test) | Gateway https → wss + `/v1/noise`; path+query lama dibuang; port dipertahankan; path sudah benar; host huruf besar; host `.muse.ai` / `.meta.ai`; host invalid (internal, IP, kosong, evil) → default; query lengkap (dummy token) + `app_id=hatch-web`; tanpa notary (param hilang); `useDefault` abaikan gateway; nilai query di-encode persen. |
| `NoiseChunkerTest.kt` (10 test) | 1 chunk kecil; payload kosong → 1 chunk kosong; batas persis 65489 / +1; rakit 150.000 byte (3 chunk) berurutan, tidak berurutan, duplikat diabaikan, dua pesan interleave; `total=1` langsung jadi; index di luar range diabaikan; chunk encode/decode. |
| `MuseApprovalTest.kt` (12 test) | Pemetaan opsi (termasuk `allow_always_scoped`, unknown passthrough, destructive); normalisasi keputusan; validasi ID; `buildRequest` (judul+deskripsi, default opsi, opsi objek+scope, ringkasan fallback); body decide minimal + `allow_always`/`deny_always` + revisi; bentuk array `GET /approvals` (top-level, `data.*`, array, kosong, bukan JSON); `NeedsApproval` membawa partialText. |
| `MuseEventParserTest.kt` (18 test) | Akumulasi `text_append` (spasi dipertahankan); baris bukan JSON diabaikan; `message_done` + transcript fallback (streaming kosong), transcript tidak digandakan (streaming terisi), tanpa settle bila `stop_reason: tool_use`; `agent.status` idle tanpa message_done → belum selesai; idle/ready/done setelah message_done → selesai; status non-idle mereset settle; sinyal approval → `NeedsApproval` (bukan selesai/crash), tanpa approval pending → lanjut; `message_done` + lookup hit → approval; event `approval_id` di payload → request dibangun; event terminal approval diabaikan; event `tool.*` reset settle; `message_start` reset state; `hasPendingWork`; klasifikasi idle/approval. |
| `MuseReplyStreamerTest.kt` (8 test) | Happy path (append → done → idle); settle +2 dtk (jam maju 3 dtk saat baca timeout); kosong sampai idle deadline → `FallbackWebView`; event tiap 50 dtk melewati 90 dtk (idle extension, dibatasi hard 240 dtk); sinyal approval → `NeedsApproval`; teks parsial saat deadline → `Ok` parsial; channel putus + kosong → fallback; body Response didorong ke baris subscribe. |
| `MuseNoiseIntegrationTest.kt` (8 test) | End-to-end loopback: handshake M1 + framing + subscribe/stream (assert verb/path/body, `node_id` terisi, `capabilities: ["delta_stream"]`) + balasan "Halo dari Muse" (baris JSON dipecah dua BodyChunk); Msg2 mengandung "confidential" → CVM Fallback; retry WS (gagal → URL default + kredensial baru, urutan `forceRefresh` false→true); kedua percobaan gagal → Fallback; `NeedsAuth` dari kredensial diteruskan tanpa buka soket; frame tak ter-decode dilewati + `skippedDecodeCount == 1`; `decideApproval` sukses (assert Sentinel, path, body `allow_once` + `ui`) dan 403 → `NeedsAuth`. |

Total baru M3: **91 test** (35 lama M1+M2 → 126 total).

## Bukti

- CI GitHub Actions (workflow `build-apk.yml`, langkah
  `testDebugUnitTest`): run **47525120268 HIJAU** —
  `testDebugUnitTest` (126/126 test: 91 M3 + 35 M1+M2) +
  `assembleRelease`. Commit `c9cef1b` (main).
- Lokal: tidak bisa dijalankan — VM ini tidak punya Java/Android
  SDK dan `muse.ai` diblokir dari VM, jadi CI adalah satu-satunya
  verifikasi build+test.

### Riwayat CI (jujur)

- Run 47524506056 (commit `df0c04e`): **MERAH** —
  `compileDebugKotlin`: dua `companion object` di
  `MuseNoiseClient`, `ByteString.of(bytes)` tanpa spread, dan
  `break`/`continue` di dalam lambda inline `run {}`
  (eksperimental). Perbaikan (commit `9065046`): gabung
  companion, `ByteString.of(*bytes)`, tanpa break/continue di
  lambda inline.
- Run 47524790951 (commit `9065046`): **MERAH** —
  `compileDebugUnitTestKotlin`: `MuseProtobufTest.kt:63`
  `buildAppRequestHeaders("POST", "{}")` — argumen String,
  yang diminta ByteArray. Perbaikan (commit `c9cef1b`):
  `"{}".toByteArray(Charsets.UTF_8)`.
- Run 47525120268 (commit `c9cef1b`): **HIJAU** —
  `testDebugUnitTest` 126/126 + `assembleRelease`.

## Yang BUTUH tes live di HP (untuk M4 — layar "Native PoC")

Tidak satu pun byte sungguhan yang bisa diverifikasi dari VM
ini. Titik uji live, berurutan:

1. **Koneksi WS sungguhan**: `connectNoise()` dengan kredensial
   M2 sungguhan → soket terbuka ke `wss://<gateway>/v1/noise`
   (catat host gateway + apakah percobaan 1 berhasil atau jatuh
   ke URL default; bila 403/penolakan saat connect, curigai
   header WS — catat statusnya).
2. **Handshake sungguhan**: Msg1 → Msg2 → Msg3 dengan server
   Muse → transport terbentuk (bukan error decrypt). Bila Msg2
   gagal decrypt, curigai prologue/pola Noise atau CVM.
3. **CVM**: bila payload Msg2 mengandung "confidential" atau
   notary diawali `delegation.` → hasil harus `FallbackWebView`
   (bukan crash) — catat apakah VM itu memang CVM.
4. **Kirim "OK" → terima balasan**: `sendAndStreamReply("OK")`
   → harus `Ok(teks)` dengan teks balasan Muse yang masuk akal
   (bukan gema). Catat: apakah subscribe ack tiba, apakah event
   `delta.text_append` mengalir, berapa lama sampai balasan
   pertama.
5. **message_done + settle**: setelah balasan lengkap, apakah
   `delta.message_done` tiba dan streamer selesai dalam ~2 dtk
   (settle) atau menunggu sampai `agent.status: idle`? Catat
   urutan event yang benar-benar tiba.
6. **Field ServiceFrame**: catat (dari `skippedDecodeCount` dan
   keberhasilan decode) apakah server mengirim ServiceFrame di
   field 1 atau 2 — ini memutuskan divergensi §1 di atas.
7. **Approval bila muncul**: bila Muse meminta izin di tengah
   balasan → hasil harus `NeedsApproval` dengan `partialText`
   terisi; tampilkan ke user; putuskan `allow_once` → lanjut
   streaming (`resolveApprovalAndResume`) dan balasan selesai.
   JANGAN auto-decide di tes.
8. **Timeout live**: matikan data/Wi-Fi di tengah streaming →
   harus berakhir `FallbackWebView` (bukan hang / crash).
9. **Balasan kosong**: bila server tidak membalas sampai idle
   deadline → `FallbackWebView`, bukan `Ok("")`.
10. **Header/URL**: bila server menolak WS padahal kredensial M2
    valid, catat apakah perlu header tambahan (Origin /
    User-Agent) — jangan ditebak, buktikan dari respons.

## Langkah berikutnya (M4)

Layar diagnostik "Native PoC" di aplikasi (drawer): tombol
jalankan tiap titik uji di atas satu per satu, tampilkan hasil
(`Ok` / `NeedsAuth` / `NeedsApproval` / `FallbackWebView`) +
teks balasan + `skippedDecodeCount` + durasi tiap langkah;
JANGAN tampilkan token/cookie/URL lengkap (tampilkan hanya
host + 4 karakter terakhir token bila perlu). Setelah M4 hijau
live, barulah diputuskan promosi ke opt-in per akun.
