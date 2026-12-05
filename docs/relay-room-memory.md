# Memori Room + Leader — R1b/R2b (v1.0.9)

Status: **selesai (kode + unit test), commit + CI MENUNGGU konfirmasi user**
— lihat laporan R1b/R2b. Modul `app/src/main/java/com/masdien/musehub/core/relay/`
— tidak mengubah alur WebView / Dashboard / Chat yang sudah jalan.
**R1c (6 Des 2026):** leader wajib dipilih eksplisit — `createRoom`
tanpa `leaderSlotId` kini DITOLAK (tidak ada default ke anggota
pertama); `effectiveLeaderId()` hanya jalur migrasi room lama.
Pemanggilan `createRoom` lama TANPA leader tidak lagi jalan.

## Keputusan arsitektur user (6 Des 2026, jangan diubah)

1. **Penyimpanan memori = DI APLIKASI (source of truth).** Hanya aplikasi
   yang melihat SEMUA pesan dari SEMUA anggota (tiap anggota hanya melihat
   chat room-nya sendiri), dan memori tidak boleh hilang kalau akun leader
   logout/diganti.
2. **Pengelola memori = akun LEADER** — peran per-room yang dipilih user
   saat buat room (bisa akun mana saja; bisa diganti
   kapan saja TANPA kehilangan memori). Leader yang merangkum, memutuskan
   mana yang jadi fakta/keputusan; chat room leader menerima brief
   lengkap (recall) dari memori room; anggota lain menerima brief sesuai
   peran + topik berjalan. Keputusan baru dicatat ke memori room (atas
   usulan leader atau dari pesan yang ditandai keputusan).
3. **Rollover:** saat chat (leader/anggota) kepanjangan, aplikasi buat
   ringkasan dari memori room + transkrip dan seed ke chat baru.

## Desain yang dipinjam dari Ingatan (studi desain saja)

Referensi `~/workspace/ingatan0-mem-ref/` dibaca sebagai DESAIN saja
(README, `docs/DESIGN.md`, `docs/RETRACTION.md`, `docs/ARCHITECTURE.md`) —
tidak ada kode Ingatan yang dijalankan, diinstal, atau dikopi ke repo ini.
Yang dipakai:

| Ingatan | Memori room |
|---|---|
| Fakta punya kategori (`fact`/`rule`/`procedure`/`preference`) | `RoomMemory.MemoryCategory` — sama persis |
| Fakta `volatile` punya tanggal tinjau (bawaan 30 hari); lewat tanggal = tampil di "check first", bukan sebagai kebenaran | `reviewDate` (bawaan dibuat + 30 hari); fakta lewat tinjau tetap aktif tapi ditandai `[PERLU DITINJAU — ...]` di recall |
| `pinned` diprioritaskan di brief/recall | Sama — pin tampil paling dulu + terlihat semua anggota |
| `retract` = fakta yang tidak pernah benar; barisnya TETAP sebagai tombstone (`retracted_at` + alasan), tidak ikut recall | Sama — `retractedAt` + `retractReason`; tidak ikut recall, tetap tersimpan, terlihat lewat `listMemories(includeRetracted = true)` |
| `remember` ulang teks yang di-retract DITOLAK (pencocokan EKSAK teks + tier + kategori — bukan fuzzy, supaya koreksi nilai tetap bisa dicatat) | Sama — `findRetracted` (normalisasi huruf kecil/spasi/tanda baca akhir); penulisan ditolak dengan menyebut kapan + kenapa ditarik |
| Audit log append-only (setiap perubahan tercatat, bisa dibaca/diff/undo) | Audit log per room (`CREATED`/`PINNED`/`UNPINNED`/`RETRACTED`/`LEADER_CHANGED` — kapan, oleh siapa/sumber apa). v1 belum ada `undo`/`forget` — lihat "Yang belum ada" |

## File

| File | Isi |
|---|---|
| `core/relay/RoomMemory.kt` | Model: `Fact` (id, teks, kategori, createdAt, reviewDate, pinned, retractedAt + retractReason, source, createdBy, tags), `AuditEntry`, `AuditAction`, `MemoryCategory`, normalisasi teks tombstone, aturan scoping brief anggota |
| `core/relay/RoomMemoryStore.kt` | Store JSON atomik `filesDir/relay/memories.json` (pola `AtomicJsonStore` + `RoomStore`) |
| `core/relay/RelayRoom.kt` | `Room.leaderId` + `effectiveLeaderId()` (migrasi room lama) |
| `core/relay/RelayRoomManager.kt` | Leader (`createRoom(..., leaderSlotId)`, `setLeader`), memori (`recordMemory`/`recordDecision`/`retractMemory`/`setMemoryPinned`/`listMemories`/`listMemoryAudit`), recall (`buildLeaderRecall`/`buildMemberRecall`), rollover + konteks prompt bermemori |
| `core/relay/RelayEngine.kt` | Heuristik keputusan v1: baris `KEPUTUSAN: ...` di balasan leader dicatat ke memori |
| `core/relay/RoomMemoryTest.kt` | Unit test memori + leader + hook engine (JVM) |

## Lokasi file memori (keputusan)

Memori disimpan di file **TERPISAH** `filesDir/relay/memories.json`
(bukan di dalam `rooms.json`):

- `rooms.json` adalah rekaman R1/R3 (room + transkrip) yang sudah stabil
  dan sering dibaca UI; memori + audit log ditulis dengan frekuensi
  sendiri (record/pin/retract/ganti leader) — file terpisah mencegah
  tulis memori menimpa transkrip dan sebaliknya, dan menjaga ukuran
  kedua file tetap terkendali (transkrip bisa panjang, audit log terus
  bertambah).
- Memori di-key by **roomId** (bukan leader) — ganti leader tidak
  memindahkan apa pun; hapus room menghapus state memorinya
  (`deleteRoomState`, dipanggil `RelayRoomManager.deleteRoom`).
- Format: satu objek JSON `{ roomId: { "memories": [...], "audit": [...] } }`.
- Pola R1: tulis atomik tmp+rename, baca toleran (file rusak = state
  kosong, entri room/fakta/audit rusak dilewati satu per satu, jangan
  crash); semua operasi `synchronized`.

## Migrasi

- Room lama **tanpa `leaderId`** → `Room.effectiveLeaderId()` = anggota
  pertama (dipakai manager + engine); tidak ada migrasi paksa file.
  Ini JALUR MIGRASI saja (R1c) — BUKAN default produk: room baru
  SELALU punya `leaderId` eksplisit, dan UI tidak pernah
  menampilkannya sebagai pilihan default / pre-select.
  `setLeader` di room lama tetap jalan dan menulis `leaderId` eksplisit.
- Room lama **tanpa memori** → daftar kosong (file `memories.json`
  belum ada = state kosong).

## API kunci (cara pakai singkat)

```kotlin
val manager = RelayRoomManager.forContext(context)

// 1. Buat room dengan leader (leader WAJIB dipilih eksplisit —
//    R1c: tanpa leader / leader bukan anggota = ditolak
//    IllegalArgumentException; TIDAK ADA default ke anggota pertama):
val room = manager.createRoom(
    "Sosmed automation", inputs, identityConfirmed = true,
    leaderSlotId = "acc_dhy",
)
// room.leaderId = "acc_dhy"; room lama: manager.leaderSlotId(room).

// 2. Ganti leader kapan saja — memori dipertahankan:
manager.setLeader(room.id, "acc_elio")
// Bukan anggota = IllegalArgumentException; room tidak ada = null.

// 3. Catat fakta / keputusan (leader atau user/admin):
manager.recordMemory(
    room.id, "Template caption memakai Montserrat Bold",
    category = RoomMemory.MemoryCategory.RULE,
    source = "usulan leader", createdBy = "acc_dhy",
    tags = listOf(RoomMemory.topicTag("caption")),
)
manager.recordDecision(
    room.id, "Pakai judul 'Pulang Kampung' untuk V41",
    createdBy = "acc_dhy",   // sumber bawaan "pesan ditandai keputusan"
)
// Teks yang pernah di-retract (sama persis + kategori sama) ditolak
// IllegalArgumentException yang menyebut tanggal + alasan retract.

// 4. Retract / pin (alasan retract wajib; retract dua kali ditolak):
manager.retractMemory(room.id, factId, "Ternyata salah")
manager.setMemoryPinned(room.id, factId, true)

// 5. Baca memori + audit:
manager.listMemories(room.id)                          // hanya aktif
manager.listMemories(room.id, includeRetracted = true) // termasuk tombstone
manager.listMemoryAudit(room.id)  // CREATED/PINNED/UNPINNED/RETRACTED/LEADER_CHANGED

// 6. Recall (dipakai engine otomatis tiap giliran — lihat bawah):
manager.buildLeaderRecall(room)              // semua fakta aktif, pin dulu
manager.buildMemberRecall(room, "acc_elio")  // terbatas peran (lihat scoping)
```

## Recall: brief leader (lengkap) vs anggota (terbatas)

Urutan recall di kedua brief: **pin dulu (terbaru dulu) → keputusan
terbaru → fakta lain terbaru**. Fakta yang di-retract tidak pernah ikut.
Fakta lewat tanggal tinjau tetap tampil dengan tanda
`[PERLU DITINJAU — lewat tanggal tinjau YYYY-MM-DD]`.

**Aturan scoping brief anggota** (`RoomMemory.isVisibleToMember` —
sederhana, v1):

1. **Pin** → terlihat SEMUA anggota.
2. **Keputusan** (tag `keputusan`) → terlihat SEMUA anggota (keputusan
   leader harus diketahui semua anggota).
3. **Umum** → fakta TANPA tag peran terlihat SEMUA anggota (termasuk
   yang hanya bertag topik — topik itu topik room).
4. **Peran cocok** → fakta bertag `peran:<peran>` HANYA terlihat anggota
   yang perannya cocok (huruf kecil, dipangkas). Fakta bertag peran
   anggota lain disembunyikan.

Leader TIDAK kena scoping — leader selalu dapat recall lengkap.
Tag dibuat lewat `RoomMemory.roleTag(peran)` / `RoomMemory.topicTag(topik)`.

**Integrasi ke prompt giliran** (`RelayRoomManager.memberPromptContext`,
dipakai `RelayEngine.buildTurnPrompt`): slot leader mendapat bagian
"Memori room (brief lengkap — semua fakta aktif)" + satu baris instruksi
leader ("Kamu adalah LEADER room ini... tulis baris `KEPUTUSAN: ...`");
anggota lain mendapat "Memori room (brief sesuai peranmu)". Bila belum
ada memori, bagian ini dilewati (kompatibel room lama / manager tanpa
memoryStore).

## Heuristik keputusan v1 (engine — eksplisit saja)

Format penanda: **baris yang diawali `KEPUTUSAN:`** (tanpa memperhatikan
huruf besar-kecil) di **balasan LEADER** — contoh:

```
Setuju dengan rencananya.
KEPUTUSAN: Judul V41 adalah 'Pulang Kampung'.
```

`RelayEngine` (di cabang `Replied` saja, hanya bila pengirim = leader)
mencatat tiap baris itu via `recordDecision` (sumber
`"KEPUTUSAN: dari balasan leader"`). Yang TIDAK terjadi:

- Balasan anggota BUKAN leader tidak dipindai — penanda di sana diabaikan.
- Teks bebas tanpa penanda TIDAK PERNAH auto-dicatat.
- Kegagalan pencatatan (mis. teks pernah di-retract / tombstone) TIDAK
  membunuh round — baris itu dilewati, round lanjut.

Jalur pencatatan lain tetap API eksplisit `recordDecision` (user/leader
menandai pesan sebagai keputusan).

## Rollover (diperluas R1b)

`buildRolloverSummary` kini = **fakta memori aktif (recall lengkap
leader: pin dulu, lalu keputusan terbaru) + topik, anggota + peran
(nama live), leader, status ronde, + transkrip terakhir** (maks 20
entri, 300 karakter/entri). Saat transkrip melewati ambang R2
(12.000 karakter), `RelayEngine.buildTurnPrompt` memakai ringkasan ini
sebagai seed giliran berikutnya (itulah "chat baru" di jalur stateless)
— konteks tidak pernah di-reset kosong, dan memori selalu ikut.

## Yang siap dipakai R3 (UI)

- `createRoom(..., leaderSlotId = ...)` — panggil dengan leader yang
  dipilih user di layar buat room. **Selesai di R3 (e814450):** UI
  kini mewajibkan pilihan leader eksplisit (tanpa default /
  pre-select) dan `RoomLeaderPrefs` sudah dihapus — pemanggil WAJIB
  meneruskan `leaderSlotId` non-null, kalau tidak `createRoom`
  menolak.
- `manager.setLeader(roomId, slotBaru)` — layar ganti leader di room.
- `manager.recordMemory / recordDecision / retractMemory /
  setMemoryPinned / listMemories / listMemoryAudit` — layar kelola
  memori room (daftar fakta, pin, retract + alasan, riwayat audit).
- `manager.leaderSlotId(room)` / `room.isLeader(slotId)` — lencana
  leader di header/kartu anggota (nama tampil tetap resolve live R4b).
- Batasan untuk UI: pencatatan keputusan dari chat leader HANYA lewat
  baris `KEPUTUSAN: ...` atau tombol "tandai keputusan" → `recordDecision`;
  jangan auto-catat balasan bebas. Retract butuh alasan teks (wajib).

## Yang belum ada (sengaja, v1)

- **Tidak ada `undo` audit / `un-retract`.** Pernyataan yang ditarik
  hanya bisa "kembali" dengan rumusan berbeda (tombstone eksak). Bila
  user butuh pemulihan, itu keputusan tersendiri.
- **Tidak ada `forget` (hapus permanen).** Hapus room ikut menghapus
  state memorinya; hapus satu fakta permanen belum ada.
- **Tidak ada pencarian/semantik di recall** (ala Ingatan FTS5): recall
  v1 = semua fakta aktif yang terlihat, diurutkan pin → keputusan →
  terbaru. Bila memori membengkak, itu pekerjaan berikutnya.
- **Tidak ada supersede/confirm.** Fakta usang ditandai "PERLU DITINJAU"
  saja; penggantian dilakukan dengan mencatat fakta baru (+ retract
  yang lama bila memang tidak pernah benar).
