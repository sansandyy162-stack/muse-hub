# Relay Room — R1: Model + Store (v1.0.9)

Status: **selesai, CI hijau** (lihat laporan R1). Modul baru terpisah
`app/src/main/java/com/masdien/musehub/core/relay/` — tidak mengubah
alur WebView / Dashboard / Chat yang sudah jalan.

## Desain yang disepakati user (jangan diubah)

- 1 room = 1 chat per akun, dibuat SEKALI saat room dimulai, diberi
  nama sesuai room; pesan pertama = brief room (topik, peran akun itu,
  daftar anggota); semua giliran lanjut di chat YANG SAMA; rollover
  hanya bila terlalu panjang, di-seed dengan RINGKASAN konteks (topik,
  keputusan, peran, posisi terakhir) — jangan pernah reset kosong;
  transkrip lengkap room disimpan di aplikasi.
- Header room DINAMIS: nama room buatan user, "N Akun Aktif" + avatar
  menyesuaikan anggota.

## Koreksi yang diterapkan di R1

### R4b — slotId adalah WADAH, bukan identitas (5 Des 2026)

Identitas akun = siapa pun yang login di WebView slot itu; slot bisa
bergeser (pola geser-satu: Dhy jatuh ke acc_elio, Elio ke acc_myon).
DisplayName saat ini bisa salah karena prioritas nama manual > nama
terdeteksi. Maka:

- `RelayRoom.Member` hanya menyimpan `slotId` (routing key) + `role`.
  **Tidak ada snapshot displayName/avatar** di model.
- Nama tampil di-resolve LIVE dari detectedName sesi
  (`DashboardStore.getAccountInfo(slotId).detectedName`) setiap kali
  render — `RelayRoom.Display.displayName(detectedName)`; bila belum
  terdeteksi tampilkan `"Mendeteksi…"` (jangan tebak dari nama default
  slot / nama manual).
- Alur buat room WAJIB lewat verifikasi identitas:
  `RelayRoomManager.previewMembers(...)` menampilkan nama terdeteksi
  per slot (+ peringatan bila belum terdeteksi) → user mengonfirmasi
  pemetaannya → `createRoom(..., identityConfirmed = true)`. Tanpa
  konfirmasi, room ditolak (`IllegalStateException`).
- JANGAN rename/migrasi slotId (nama proses + WebView data dir) —
  yang diperbaiki hanya lapisan tampil.

### R2 — TIDAK ADA chatId native (5 Des 2026)

Terverifikasi di kode: tidak ada endpoint /chat/create, tidak ada
field chatId di protokol native; kirim native hanya POST
/chat/subscribe + /chat/stream ke "chat aktif daemon" tanpa identitas
chat; node_id = UUID baru tiap kirim (ID PESAN, bukan ID chat). Maka:

- Model TIDAK menyimpan chatId. `RelayRoom.Room.threadsBySlot`
  menyimpan per slot: penanda lokal `"local:<roomId>"`
  (`RelayRoom.localMarker(roomId)`) — realitas room = transkrip lokal
  + konteks-di-prompt — atau URL thread WebView, HANYA bila terbukti
  pesan native mendarat di chat WebView itu (belum terbukti saat R1).
- **JANGAN PERNAH isi dengan node_id.** `RoomStore.setThread`
  menolak UUID telanjang / nilai apa pun selain penanda lokal room itu
  atau URL http(s).
- Yang dibutuhkan R2 per akun: slotId, brief/peran, riwayat pesan
  lokal (disisipkan ke prompt tiap giliran), opsional threadUrl —
  tersedia lewat `memberPromptContext(...)` + `room.threadFor(slotId)`.

## File

| File | Isi |
|---|---|
| `core/relay/RelayRoom.kt` | Model: `Room`, `Member`, `TranscriptEntry`, `RoundStatus`, `Display` (resolusi nama live), helper penanda lokal |
| `core/relay/RoomStore.kt` | Store JSON atomik `filesDir/relay/rooms.json` (pola `AtomicJsonStore` + `DashboardStore`) |
| `core/relay/RelayRoomManager.kt` | Alur domain: verifikasi identitas, `createRoom`, transkrip, thread, brief/ringkasan/konteks prompt |
| `core/relay/RelayRoomTest.kt` | Test model + Display + penanda (JVM) |
| `core/relay/RoomStoreManagerTest.kt` | Test store + manager (JVM, File temp) |

## API kunci untuk R2 (cara pakai singkat)

```kotlin
val manager = RelayRoomManager.forContext(context)

// 1. Verifikasi identitas (UI R3 WAJIB menampilkan ini dulu):
val preview = manager.previewMembers(listOf(
    RelayRoomManager.MemberInput("acc_dhy", "penulis naskah"),
    RelayRoomManager.MemberInput("acc_elio", "editor"),
))
// preview[i].displayName = nama terdeteksi live; preview[i].warning
// terisi bila nama belum terdeteksi.

// 2. Buat room (hanya sesudah user mengonfirmasi preview):
val room = manager.createRoom("Sosmed automation", inputs, identityConfirmed = true)
// room.threadsBySlot = {"acc_dhy": "local:<roomId>", ...}
// room.transcript[0] = brief admin (topik, peran, anggota).

// 3. Tiap giliran relay (R2): sisipkan konteks ini ke prompt akun itu
//    (tidak ada chatId native — INI realitas room bagi agen itu):
val prompt = manager.memberPromptContext(room, "acc_dhy", manager.detectedNamesFor(room))
manager.appendMessage(room.id, "acc_dhy", balasanAgen, round = 1)

// 4. Rollover (bila terlalu panjang): seed chat baru dengan ini:
val ringkasan = manager.buildRolloverSummary(room, manager.detectedNamesFor(room))

// 5. Nama tampil live untuk render header/kartu (R3):
manager.displayNameFor("acc_dhy") // "Dhy Asli" atau "Mendeteksi…"
// Header: room.name + room.activeLabel ("3 Akun Aktif").

// 6. threadUrl WebView — HANYA bila terbukti pesan native mendarat di sana:
manager.setThreadUrl(room.id, slotId, "https://…")
```

## Keputusan yang didokumentasikan

- Minimal **2 anggota** (room 1 anggota = chat biasa, bukan relay).
- Semua anggota harus slot dikenal + terdaftar + login.
- `RoomStore`: tulis atomik tmp+rename, baca toleran (file rusak =
  daftar kosong, entri rusak dilewati satu per satu, jangan crash);
  semua operasi `synchronized` (baca-modifikasi-tulis satu kunci).
- Penanda lokal tidak boleh diganti penanda room lain; threadUrl yang
  sudah ada tidak boleh diganti nilai lain (naik tingkat lokal → URL
  yang terbukti diizinkan).

## Tambahan R1b/R2b — leader + memori room (6 Des 2026)

Lihat detail di `docs/relay-room-memory.md`. Ringkasnya:

- `Room.leaderId` (nullable; room lama → `effectiveLeaderId()` =
  anggota pertama). `createRoom(..., leaderSlotId = ...)` — default
  anggota pertama; `RelayRoomManager.setLeader` mengganti leader kapan
  saja tanpa kehilangan memori.
- Memori room di file terpisah `filesDir/relay/memories.json`
  (`RoomMemoryStore`, pola yang sama dengan `RoomStore`); memori
  di-key by roomId. Hapus room ikut menghapus state memorinya.
- **Catatan untuk R3:** UI saat ini menyimpan leader sementara di
  `RoomLeaderPrefs` — API leader kini sudah ada (`createRoom` /
  `setLeader`); R3 bisa beralih dan menghapus `RoomLeaderPrefs`.
