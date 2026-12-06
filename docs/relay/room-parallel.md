# Room Paralel Per-Domain — v1.0.13

Revisi disetujui user 6 Des 2026 11:09 WIB. Mengganti model round-robin
v1.0.9–v1.0.12 sebagai model utama room relay.

## Model baru

- **Satu round = satu siaran paralel.** Pesan admin dikirim ke SEMUA
  anggota sekaligus (atau hanya yang di-`@mention`); tiap anggota
  membuka koneksi native-nya sendiri secara konkuren (satu thread per
  anggota di `RelayEngine`, masing-masing lewat jalur stateless yang
  sudah ada) dan menjawab dari domainnya. TIDAK ADA urutan giliran,
  TIDAK ADA yang menunggu jawaban anggota lain. Satu anggota = satu
  balasan per round; `maxTurns` membatasi jumlah anggota yang
  dihubungi per round (bukan jumlah putaran).
- **Domain per anggota** (`RelayRoom.Domain`): Dhy → YouTube + FP
  PodClips; Myong → Shopee affiliate + Neo Fix; Elio → AI UGC +
  Shutterstock. Domain di-resolve dari NAMA TERDETEKSI akun (bukan
  slotId — slot adalah kursi tetap, nama penghuninya yang bergeser,
  R4b), disimpan sebagai `Member.role` saat room dibuat, dan dipakai
  sebagai brief domain di tiap prompt giliran (`memberPromptContext`
  + jalur rollover `buildTurnPrompt`).
- **Mode Review dan A2A Relay DIPARKIR** — tidak dibangun di versi ini.

## Buat room: auto-anggota

- Layar buat room kini hanya minta NAMA room. Semua akun yang sudah
  terdaftar dan sedang login OTOMATIS jadi anggota
  (`RelayRoomManager.autoMembers`); peran diisi domain dari nama
  terdeteksi. Langkah verifikasi identitas tetap ada
  (`previewAutoMembers` — tampilkan nama live per slot, user
  konfirmasi dulu).
- Checklist anggota + pemilih leader DIHAPUS dari `CreateRoomForm` —
  sekaligus menghilangkan kelas bug crash v1.0.10/11 (key LazyColumn
  ganda antara dua seksi akun). Form kini hanya punya SATU seksi akun
  (key tetap ber-namespace `member:<slotId>`).

## Tambah anggota

- Di dialog detail room: daftar akun login yang belum jadi anggota
  (`RelayRoomManager.addablePreviews`); ketuk untuk menambahkan
  (`RelayRoomManager.addMember`). Anggota baru langsung mendapat
  penanda lokal `local:<roomId>` + peran domainnya, dan bergabungnya
  dicatat sebagai entri sistem di transkrip.

## Tanpa leader, tanpa memori room

- Peran leader DIHAPUS dari model (`Room.leaderId` dihapus) dan UI.
  JSON room lama (v1.0.9–v1.0.12) yang masih membawa kunci `leaderId`
  tetap bisa dibuka: kunci itu DIABAIKAN saat parse — room "sosmed"
  yang sudah ada tetap bisa dibuka, anggotanya tetap.
- Memori room TIDAK LAGI dibaca/ditulis: tidak ada recall di prompt,
  tidak ada penanda `KEPUTUSAN:` yang dipindai dari balasan.
  Kelas `RoomMemory` / `RoomMemoryStore` dibiarkan apa adanya di repo
  dan file `relay/memories.json` yang sudah ada di disk TIDAK dihapus
  dan TIDAK dibaca. Konteks tiap agen jalan lewat chat-nya
  masing-masing (stateless relay + konteks di prompt).

## Streaming live multi-slot

- `LiveTurnStateHolder` kini menampung SATU giliran PER SLOT ANGGOTA
  (map roomId+slotId → giliran; flow daftar urut waktu mulai).
  `RoomChatScreen` merender satu kartu streaming per anggota yang
  sedang menulis, barengan, dan spanduk menyebut semua yang sedang
  menulis.
- `isTurnResolved` kini memakai nama tampil anggota: entri sistem
  kegagalan SATU anggota tidak boleh menyembunyikan kartu anggota
  LAIN yang masih streaming (hanya balasan anggota itu sendiri, atau
  entri sistem yang menyebut namanya, yang menyelesaikan kartunya).

## Stop round di mode paralel

- `stopRound` tetap efektif di batas giliran berikutnya, tapi semua
  giliran dimulai bersamaan — stop di tengah siaran praktis hanya
  mencegah giliran yang belum sempat dimulai; giliran yang sudah
  streaming diselesaikan dulu (klien native tidak menyediakan
  pembatalan streaming).

## Verifikasi

- Test baru/dirombak di `app/src/test/.../core/relay/`:
  `RelayRoomTest` (domain + JSON lama ber-`leaderId`),
  `RoomStoreManagerTest` (auto-anggota, tambah anggota, room lama),
  `RelayEngineTest` (paralel + bukti konkurensi level unit +
  `KEPUTUSAN:` tidak lagi dicatat),
  `LiveTurnTest` (multi-slot + resolusi per-anggota),
  `RelayFormKeysTest` (satu seksi, tanpa key ganda),
  `RoomMemoryTest` (store-level — manager sudah tidak memakai memori).
- CI: `testDebugUnitTest` + `assembleRelease` (GitHub Actions,
  dijalankan koordinator setelah merge — build lokal di VM ini
  mustahil, loopback Gradle diputus sandbox).
