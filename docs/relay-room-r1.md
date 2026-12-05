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

Identitas akun = siapa pun yang login di WebView slot itu; slot
adalah KURSI TETAP (klarifikasi 6 Des 2026 00:43 WIB — desain kursi
tetap, bukan bug pemetaan): label kursi (acc_dhy/acc_elio/acc_myon/
acc_04..acc_10) adalah nama lama dari masa sesi dibuat, bukan
identitas penghuni sekarang. JANGAN PERNAH memindah sesi antar kursi,
me-rename, atau memigrasi slotId — itu merusak login.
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

// 2. Buat room (hanya sesudah user mengonfirmasi preview; leader
//    WAJIB dipilih eksplisit — R1c: tanpa leader ditolak, tidak ada
//    leader default):
val room = manager.createRoom(
    "Sosmed automation", inputs, identityConfirmed = true,
    leaderSlotId = "acc_dhy",
)
// room.threadsBySlot = {"acc_dhy": "local:<roomId>", ...}
// room.transcript[0] = brief admin (topik, peran, anggota).

// 3. Tiap giliran relay (R2): sisipkan konteks ini ke prompt akun itu
//    (tidak ada chatId native — INI realitas room bagi agen itu):
val prompt = manager.memberPromptContext(room, "acc_dhy", manager.detectedNamesFor(room))
manager.appendMessage(room.id, "acc_dhy", balasanAgen, round = 1)

// 4. Rollover (bila terlalu panjang): seed chat baru dengan ini:
val ringkasan = manager.buildRolloverSummary(room, manager.detectedNamesFor(room))

// 5. Nama tampil live untuk render header/kartu (R3):
manager.displayNameFor("acc_dhy") // nama terdeteksi live, atau "Mendeteksi…"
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

## Tambahan R1c — generisitas, tanpa leader/akun default (6 Des 2026)

Klarifikasi user 6 Des 2026 00:42 WIB: TIDAK ADA akun default /
leader default — leader room dan semua identitas generik.

- **Leader wajib eksplisit:** `createRoom(..., leaderSlotId: String)`
  — parameter kini non-null dan wajib; tanpa leader / leader bukan
  anggota = `IllegalArgumentException` ("Leader room wajib dipilih
  eksplisit..."). Default diam-diam ke anggota pertama DIHAPUS.
  `Room.effectiveLeaderId()` (fallback anggota pertama) dipertahankan
  HANYA sebagai jalur migrasi room lama sebelum R1b (tanpa leaderId)
  — bukan default produk; UI tidak pernah menampilkannya sebagai
  pilihan default / pre-select.
- **Kursi tetap (klarifikasi 6 Des 2026 00:43 WIB):** slot adalah
  kursi tetap; label kursi (acc_dhy/acc_elio/acc_myon/acc_04..acc_10)
  adalah nama lama, bukan identitas penghuni sekarang. JANGAN PERNAH
  memindah sesi antar kursi, me-rename, atau memigrasi slotId.
- **Identitas = slotId (audit R1c, terverifikasi):** transkrip
  (`sender` = slotId / "admin"), audit log (`actor` = slotId /
  "admin"), routing giliran, recall/rollover, memori (`createdBy` =
  slotId, keyed by roomId) — semuanya keyed by slotId / roomId, tidak
  ada yang menyimpan / mencari anggota berdasarkan nama tampil.
  Nama tampil hanya label live dari sesi, di-resolve segar tiap render
  / prompt; brief room menampilkan slotId di samping nama live hanya
  sebagai routing key (supaya `@slotId` bisa dipakai di mention).
- **Mention hanya transien:** `parseMentionTargets` me-resolusi nama
  ketikan → slotId segar tiap round dari nama terdeteksi live; hasil
  tidak pernah disimpan sebagai identitas. Nama yang ambigu (dua
  anggota punya nama tampil / nama depan yang sama) TIDAK cocok lewat
  nama → round jadi broadcast; sebut nama lengkap yang unik atau
  slotId untuk menarget satu anggota. Anggota yang namanya belum
  terdeteksi tetap bisa di-mention lewat `@slotId`.
- **Di luar modul relay (wilayah R4, jangan disentuh di sini):**
  `AccountRegistry` (label slot / `defaultName`) dan `NotifyBridge`
  (map hardcode slot→nama) masih memakai nama; perbaikan label kursi
  yang menyesatkan (mis. tampilkan "Slot N" di Monitor/diagnostik)
  juga wilayah R4.

## Tambahan R1b/R2b — leader + memori room (6 Des 2026)

Lihat detail di `docs/relay-room-memory.md`. Ringkasnya:

- `Room.leaderId` (nullable; room lama → `effectiveLeaderId()` =
  anggota pertama — JALUR MIGRASI saja, bukan default produk, R1c).
  `createRoom(..., leaderSlotId = ...)` — leader WAJIB dipilih
  eksplisit, tanpa leader / leader bukan anggota = ditolak
  (`IllegalArgumentException`); TIDAK ADA default ke anggota
  pertama. `RelayRoomManager.setLeader` mengganti leader kapan
  saja tanpa kehilangan memori.
- Memori room di file terpisah `filesDir/relay/memories.json`
  (`RoomMemoryStore`, pola yang sama dengan `RoomStore`); memori
  di-key by roomId. Hapus room ikut menghapus state memorinya.
- **Catatan untuk R3:** UI saat ini menyimpan leader sementara di
  `RoomLeaderPrefs` — API leader kini sudah ada (`createRoom` /
  `setLeader`); R3 bisa beralih dan menghapus `RoomLeaderPrefs`.
