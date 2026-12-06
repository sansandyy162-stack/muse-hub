# Peran admin + topik room (v1.0.18)

Perintah user 6 Des 2026 16:39 WIB: v1.0.17 masih meng-hardcode peran
tiap agen (pemetaan nama→domain di `RelayRoom.Domain.domainFor`).
Peran tidak boleh ditebak dari nama akun lagi.

## Yang berubah

- **Pemetaan nama→domain DIHAPUS TOTAL** (`RelayRoom.Domain` beserta
  `domainFor`/`effectiveRole` lama). Tidak ada lagi logika yang
  menebak peran dari nama terdeteksi. Grep bukti:
  `YouTube + FP PodClips`, `Shopee affiliate + Neo Fix`,
  `AI UGC + Shutterstock`, `domainFor` — nol hasil di
  `app/src/main/java`. Satu-satunya sisa string itu ada di
  `RelayRoomTest` sebagai DATA legacy di test migrasi (bukan logika).
- **Peran per anggota ditentukan admin** — teks bebas, boleh kosong,
  disimpan sebagai `Member.role` di `relay/rooms.json`:
  - Saat buat room: field peran per akun + field topik room
    (opsional) di form buat room (`CreateRoomScreen`).
  - Kapan saja: detail room (ikon info) → "Ubah peran & topik" →
    edit peran tiap anggota + topik → "Simpan peran & topik"
    (`updateMemberRole` / `updateTopic` di `RelayRoomManager`).
  - Tambah anggota belakangan: `addMember(roomId, slotId, role = "")`.
- **Topik room** (`Room.topic`, maks 500 karakter, opsional) —
  konteks bersama yang masuk brief, ringkasan rollover, dan konteks
  prompt tiap giliran.
- **Engine relay** (`memberPromptContext`, cabang rollover
  `buildTurnPrompt`, `buildBriefText`, `buildRolloverSummary`):
  peran tersimpan dipakai apa adanya; peran kosong → brief GENERIK
  ("Kamu belum punya peran tetap di room ini — jawab dari konteks
  percakapan dan topik room."), tanpa kata "Domainmu:" dan tanpa
  tebakan apa pun. @mention + label "Ditujukan ke" tidak berubah
  (keyed by slotId).
- **UI**: kartu anggota menampilkan peran tersimpan bila ada; bila
  kosong, tidak ada label peran di kartu transkrip/streaming, dan
  detail room menampilkan "tanpa peran tetap".

## Migrasi room lama (sosmed, Muse Hub, Agent Hub)

Room v1.0.13–v1.0.17 tidak membawa kunci `rolesAdminSet` di JSON.
Peran yang tersimpan di file lama adalah hasil tebakan sistem
(pemetaan nama→domain), jadi **DIABAIKAN saat parse**
(`Room.fromJson`: `rolesAdminSet == false` → semua peran jadi "").
Room + transkrip tetap utuh dan tetap bisa dibuka; anggota jadi
tanpa peran (generik) sampai admin mengisinya dari detail room.
Room yang dibuat/diubah di v1.0.18+ membawa `rolesAdminSet = true`
dan perannya dipakai apa adanya.

Catatan jujur: brief PERTAMA di transkrip room lama masih memuat
teks domain lama (rekaman historis saat room dibuat) — tidak
diubah; yang berubah adalah brief/prompt giliran berikutnya.

## Test

- `RelayRoomTest`: peran hanya dari yang tersimpan; room lama tanpa
  penanda → peran dikosongkan, transkrip utuh; room baru round-trip
  peran + topik.
- `RoomStoreManagerTest`: autoMembers berperang kosong; createRoom
  dengan peran + topik tersimpan dan terbaca kembali;
  updateMemberRole/updateTopic round-trip (termasuk mengosongkan
  peran dan room/slot tidak ada → null); prompt berisi peran admin +
  topik, prompt tanpa peran jadi generik tanpa "Domainmu:".
- `RelayEngineTest`: prompt giliran membawa peran admin + topik;
  prompt tanpa peran jadi generik.
- `MemberConnectionTest`: data test memakai peran netral
  (penulis naskah / editor video / riset produk).
- Harness JVM lokal (kotlinc dari dist Gradle + stub Android
  minimal di /tmp): kompilasi bersih, **74 test OK** (5 class test
  relay). `RoomDeletionTest` tidak masuk harness (menarik
  RelayService) — dicover CI.
