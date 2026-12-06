# Relay Engine — R2: Mesin Relay Native (v1.0.9)

Status: **selesai, CI hijau** (lihat laporan R2). Modul
`app/src/main/java/com/masdien/musehub/core/relay/` — tidak mengubah
alur WebView / Dashboard / Chat yang sudah jalan.

## Desain yang dipakai (diputuskan di R2, jangan diubah sembarangan)

- **Stateless, tanpa chatId native** (temuan R2 di R1): tiap giliran =
  koneksi Noise baru → subscribe → kirim prompt (brief + ringkasan +
  transkrip terakhir + pesan admin) → terima balasan via streamer
  (message_done + settle) → tutup koneksi. Konteks menumpuk lewat
  prompt, bukan thread server-side. `threadsBySlot` tetap penanda
  lokal `"local:<roomId>"` — R2 tidak mengisinya dengan node_id.
- **Satu round dalam satu waktu (global).** Round kedua selagi ada
  round berjalan ditolak (`ALREADY_RUNNING`). Alasan: giliran
  sekuensial, klien native + cache kredensial tidak dirancang untuk
  dua round paralel, dan transkrip tidak boleh tercampur.
- **Satu "giliran" = satu balasan satu anggota.** `maxTurns` (default
  10, ikut perilaku lama) = jumlah maksimum balasan anggota per
  round. Dengan 3 anggota, 10 giliran = 3 putaran penuh + 1 giliran
  anggota pertama.
- **Stop = batas giliran berikutnya.** Klien native tidak menyediakan
  pembatalan streaming — giliran yang sedang berjalan diselesaikan
  dulu (balasannya tetap dicatat), lalu round berhenti.

## File

| File | Isi |
|---|---|
| `core/relay/RelayEngine.kt` | Logika round murni (JVM-testable): `RelayEngine`, `RelayMemberSender` (interface), `RelayTurnResult`, `RelayRoundResult`/`RelayRoundOutcome`, `RelayRoundListener` |
| `core/relay/NativeRelayMemberSender.kt` | Pengirim produksi lewat jalur native (cookie slot → `MuseAuthClient` → `MuseNoiseClient`) |
| `core/relay/RelayService.kt` | Foreground service: round tetap jalan di background + notifikasi berjalan + aksi Berhenti |
| `core/relay/RelayEngineTest.kt` | Unit test engine (JVM, pengirim di-mock) |
| `AndroidManifest.xml` | Service `RelayService` (`dataSync`) + izin `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` |

## API kunci untuk R3 (cara pakai singkat)

```kotlin
// Kirim pesan dari UI room (foreground) — langsung tampil di
// transkrip + masuk antrean, lalu penguras menjalankan round-nya:
// (v1.0.19 — RelayService.startRound SUDAH TIDAK ADA.)
RelayRoomManager.forContext(context).sendAdminMessage(roomId, adminMessage)
RelayService.drainQueue(context) // maxTurns = 10, FIFO, satu round dalam satu waktu
// Hentikan round yang berjalan (UI / aksi notifikasi):
RelayService.stopRound(context, roomId)

// Status + transkrip dibaca dari store yang sama (R1):
val manager = RelayRoomManager.forContext(context)
manager.getRoom(roomId)?.roundStatus // IDLE / RUNNING
manager.getRoom(room.id)?.transcript // tiap balasan + entri [Sistem]

// Pemakaian langsung (bukan dari UI — WAJIB di luar main thread):
val engine = RelayEngine.forContext(context)
val result = engine.startRound(roomId, "Lanjutkan rencananya.", maxTurns = 10)
// result.outcome: COMPLETED / STOPPED / ALREADY_RUNNING / ROOM_NOT_FOUND
```

## Keputusan yang didokumentasikan

- **TIDAK ADA fallback WebView per giliran.** Fallback WebView butuh
  interaksi UI per akun (buka ChatActivity slot itu, tunggu jawaban)
  — tidak layak di tengah round background yang sekuensial ke banyak
  akun. Bila native gagal untuk satu anggota, giliran itu dicatat
  sebagai entri sistem di transkrip (`[Sistem] Giliran <Nama> gagal:
  <alasan>. Round lanjut ke anggota berikutnya.`) dan round lanjut
  ke anggota berikutnya — round tidak crash.
- **Approval: default TOLAK otomatis (`deny`), TIDAK PERNAH
  auto-setuju.** Aksi yang tidak diminta admin tidak boleh disetujui
  mesin. Alur: kirim `deny` lewat `resolveApprovalAndResumeDetailed`,
  lanjutkan streaming untuk menerima balasan lanjutan model. Bila
  balasan lanjutan berhasil → balasan dicatat + entri sistem bahwa
  ada izin yang ditolak otomatis. Bila muncul approval KEDUA atau
  resume gagal → giliran dicatat `ApprovalDenied` (maks 1 auto-deny
  per giliran; tidak ada loop deny tanpa batas).
- **Background = foreground service (`dataSync`), BUKAN WorkManager.**
  Repo tidak memakai WorkManager sama sekali; round adalah pekerjaan
  yang diminta user dari UI (bukan tugas terjadwal); notifikasi
  berjalan memberi user tombol Berhenti; WorkManager expedited juga
  punya batas ~10 menit sementara satu round (10 giliran × ~90 dtk
  streaming) bisa jauh lebih lama. Service hidup di proses utama
  (bukan `:acc_*`) supaya engine + RoomStore dipakai bersama UI,
  dan cookie tiap akun dibaca dari file WebView `:acc_*` — pola yang
  sama seperti layar diagnostik Native PoC. Round hanya dimulai dari
  UI foreground (Android 12+ membatasi start foreground service dari
  background).
- **@mention:** pesan admin yang menyebut `@NamaAnggota` (nama tampil
  live / nama terdeteksi / nama depan / slotId, tanpa memperhatikan
  huruf besar-kecil) hanya dikirim ke anggota itu. Mention yang tidak
  cocok dengan siapa pun = broadcast ke semua anggota. Anggota yang
  namanya belum terdeteksi (`"Mendeteksi…"`) tidak bisa di-mention
  dengan nama — sebut slotId-nya.
- **Rollover:** bila total panjang transkrip > 12.000 karakter,
  prompt giliran memakai ringkasan rollover
  (`buildRolloverSummary`) + 5 entri terakhir, bukan riwayat penuh —
  konteks tidak pernah di-reset kosong. **R1b:** ringkasan rollover
  kini memuat juga fakta memori aktif (pin dulu, lalu keputusan
  terbaru) — lihat `docs/relay-room-memory.md`.
- **Tidak ada secret di log/laporan:** pesan kegagalan hanya berisi
  pesan outcome native (sudah diredaksi di modul native — tanpa
  token/cookie/URL lengkap).
- **R1b — recall memori + heuristik keputusan v1:** prompt giliran
  membawa recall memori room — leader dapat brief lengkap, anggota
  lain brief terbatas peran (`memberPromptContext`). Bila balasan
  LEADER mengandung baris `KEPUTUSAN: ...`, baris itu dicatat sebagai
  fakta keputusan ke memori room; tanpa penanda itu tidak ada yang
  auto-dicatat; kegagalan pencatatan tidak membunuh round. Detail di
  `docs/relay-room-memory.md`.

## Yang siap dipakai R3 (UI)

- `RelayRoomManager.sendAdminMessage(roomId, …)` + `RelayService.drainQueue(context)` — satu-satunya
  jalan masuk yang dibutuhkan UI (v1.0.19 — `RelayService.startRound` sudah tidak ada).
- `RelayRoomManager.getRoom(roomId)?.roundStatus` — status round
  (RUNNING/IDLE) untuk indikator di header room; transkrip dibaca
  ulang dari store tiap giliran selesai (tiap balasan + entri
  `[Sistem]` langsung tertulis di `rooms.json`).
- Nama tampil kartu pesan: `manager.displayNameFor(slotId)` (live,
  R4b) — sender entri transkrip adalah slotId anggota / `"admin"`.
- Batasan yang perlu disampaikan di UI: satu round dalam satu waktu;
  stop berlaku di batas giliran berikutnya (giliran yang sedang
  streaming selesai dulu); bila sistem membunuh service di tengah
  round, status room tetap RUNNING sampai round baru dimulai (tidak
  ada pemulihan otomatis round yang terpotong).
