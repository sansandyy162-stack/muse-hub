# Relay Room — R3: UI Room (v1.0.9)

Status: **selesai, CI hijau** (lihat laporan R3). Modul UI baru
`app/src/main/java/com/masdien/musehub/ui/relay/` + entri navigasi
di `MainActivity` — tidak mengubah alur WebView / Dashboard / Chat
yang sudah jalan (hanya menambah entri drawer "Ruang Relay" + 3 rute
baru). Versi TIDAK di-bump (tetap 1.0.8).

## Desain yang dipakai (referensi user, docs/ROOM-UI-REFERENCE.md)

- Header DINAMIS: panah kembali, avatar grup tumpuk (jumlah =
  anggota room), judul = nama room buatan user, subjudul "N Akun
  Aktif" mengikuti anggota, kanan ikon info (i) + lonceng.
- Daftar pesan: kartu per akun (avatar bulat + nama tebal + isi + jam
  kanan bawah), border gradien ungu-biru; bubble admin/user rata
  kanan gradien ungu → biru + centang + jam; entri `[Sistem]` teks
  kecil di tengah.
- Bar bawah: tombol [+] lingkaran outline gradien, kolom input abu
  gelap placeholder "Ketik pesan antar agen...", tombol kirim
  lingkaran gradien ungu-biru (pesawat kertas).
- Tema: skema aplikasi (dark neon default + light proper) — permukaan
  + teks ikut `MaterialTheme`, BUKAN hardcode gelap.

## File

| File | Isi |
|---|---|
| `ui/relay/RoomDisplay.kt` | Logika tampilan MURNI JVM: label header, cuplikan daftar, pemetaan transkrip → kartu/bubble/sistem, status kirim, deteksi round basi, resolve leader |
| `ui/relay/RelayServiceCheck.kt` | Cek `RelayService` berjalan via ActivityManager (service milik sendiri) |
| `ui/relay/RoomListScreen.kt` | Daftar room (nama, "N Akun Aktif", cuplikan + jam, lencana "Round berjalan") + FAB buat room |
| `ui/relay/CreateRoomScreen.kt` | Buat room: form → verifikasi identitas → konfirmasi |
| `ui/relay/RoomChatScreen.kt` | Layar chat room (header dinamis, pesan, input, spanduk status, detail room) |
| `ui/relay/RoomDisplayTest.kt` | Unit test logika tampilan (JVM) |
| `ui/navigation/Routes.kt` | Rute `ROOMS`, `ROOM_CREATE`, `ROOM_CHAT` (`room/{roomId}`) |
| `MainActivity.kt` | Entri drawer "Ruang Relay" + 3 rute NavHost |

## Alur pakai

1. Drawer → **Ruang Relay** → daftar room (kosong = ajakan buat room).
2. **Buat room** → isi nama + centang minimal 2 akun yang sedang
   login + peran tiap anggota + **pilih LEADER room secara eksplisit**
   (radio di antara anggota yang dicentang — TIDAK ADA yang terpilih
   otomatis; tombol lanjut/buat nonaktif sampai user mengetuk memilih
   leader) → "Lanjut — verifikasi identitas" → layar verifikasi menampilkan nama terdeteksi LIVE per
   slot (+ peringatan kuning bila belum terdeteksi) + leader yang
   dipilih → "Ya, buat room ini". Tanpa konfirmasi,
   `createRoom(identityConfirmed = true)` tidak pernah dipanggil
   (manager menolak). Sesudah dibuat, langsung masuk layar chat room itu.
3. **Kirim pesan** → ketik pesan (boleh `@NamaAnggota` untuk
   mengarahkan giliran ke satu anggota, R2) → kirim → pesan langsung
   tampil di transkrip + masuk antrean, lalu penguras menjalankan
   round-nya (`RelayRoomManager.sendAdminMessage` +
   `RelayService.drainQueue`, maxTurns = 10, v1.0.19); balasan + entri
   `[Sistem]` muncul di layar karena transkrip dibaca ulang dari
   store tiap 2 detik.
4. **Berhenti round** → tombol "Berhenti" di spanduk status (atau
   menu [+] → "Hentikan round"). Stop berlaku di batas giliran
   berikutnya — giliran yang sedang streaming diselesaikan dulu
   (balasannya tetap dicatat).
5. **Info (i)** → dialog detail room (anggota + peran, nama live) +
   **ganti leader**: ketuk radio anggota lain — pergantian dicatat
   sebagai entri `[Sistem]` di transkrip ("Leader room diganti ke
   … Memori room tetap tersimpan di aplikasi.").
   **Lonceng** → pusat notifikasi yang sudah ada (v1.0.5).

## Leader room + memori (keputusan user 6 Des 2026, 00:25 WIB + generisitas 00:42 WIB)

- Tiap room punya akun LEADER — peran per-room yang dipilih user
  saat buat room (bisa akun mana saja), bisa diganti kapan saja
  dari detail room tanpa kehilangan memori.
- Memori room disimpan di aplikasi (source of truth) — bukan di
  chat akun mana pun.
- **GENERIK (6 Des 00:42 WIB): TIDAK ADA leader default, TIDAK ADA
  akun default.** Nama akun di setup user ini bukan patokan —
  pengguna lain punya akun lain. Pemilihan leader di layar buat room
  HARUS eksplisit: tidak ada radio yang terpilih otomatis, tombol
  "Lanjut — verifikasi identitas" dan "Ya, buat room ini" tetap
  nonaktif sampai user mengetuk memilih satu anggota sebagai leader;
  bila leader yang dipilih batal dicentang, pilihan leader kembali
  kosong (tidak diganti otomatis ke anggota lain). Aturan validasi
  ada di `RoomDisplay.leaderIsValid` (pilihan user + masih anggota
  yang dicentang) + guard ganda di `onConfirm` sebelum
  `createRoom` dipanggil. Nama tampil anggota hanya label dari sesi
  (resolve live via `displayNameFor`) — identitas dipegang slotId,
  jadi tampilan bekerja untuk akun dengan nama apa pun.
- **LABEL KURSI NETRAL (kesimpulan verifikasi R4, 6 Des 00:43 WIB):
  suffix slot mentah (acc_dhy / acc_elio / acc_myon) TIDAK PERNAH
  tampil sebagai identitas anggota di layar mana pun.** Kursi tetap,
  penghuninya yang bergeser (Myong↔acc_dhy, Dhy↔acc_elio,
  Elio↔acc_myon adalah DESAIN, bukan bug). Anggota ditampilkan
  dengan nama tampil live (detectedName) + avatar saja. Bila info
  kursi perlu ditunjukkan (kartu anggota di layar buat room, kartu
  preview, detail room), pakai label netral "Slot N" (1-based, urut
  registry slot tetap) via `RoomDisplay.slotLabels` /
  `slotLabel`. Pesan peringatan/validasi dari manager yang menyebut
  slot mentah ("slot acc_dhy …") dinetralkan sebelum tampil via
  `RoomDisplay.neutralizeSlotRefs`. Identitas anggota dipegang
  slotId DI BALIK LAYAR; nama hanya label. Diterapkan di layar
  daftar room (sudah bersih — tidak pernah menampilkan slot),
  buat room (form + pemilih leader + preview + pesan error), dan
  chat room (detail room).
- **STATUS WIRING:** leader dikirim eksplisit sebagai
  `createRoom(..., leaderSlotId = <pilihan user, non-null>)` —
  siap untuk perubahan API generisitas yang akan MEWAJIBKAN
  `leaderSlotId` (tanpa leader ditolak): pemanggilan R3 sudah
  non-null, jadi tidak perlu diubah lagi saat signature itu mendarat.
  Saat ini (6 Des 00:44 WIB) signature di main masih
  `leaderSlotId: String? = null` — worker generisitas sedang
  mengubahnya paralel; R3 tidak mengubah file `core/relay/`.
- **Wiring ke API memori R1b (commit c13f6b2):** penyimpanan leader
  sementara `RoomLeaderPrefs` SUDAH DIHAPUS.
  - Buat room: leader pilihan user dikirim ke
    `createRoom(..., leaderSlotId = …)` — tersimpan sebagai
    `Room.leaderId` (audit awal LEADER_CHANGED tercatat).
  - Layar chat room: leader dibaca dari model
    (`room.effectiveLeaderId()` — room lama tanpa leaderId =
    anggota pertama).
  - Ganti leader: `manager.setLeader(roomId, slotBaru)` — memori
    di-key by roomId jadi tidak ikut pindah/hilang; pergantian
    tercatat di audit log memori (LEADER_CHANGED) + tetap dicatat
    juga sebagai entri `[Sistem]` di transkrip supaya terlihat di
    layar chat.
- Layar kelola memori (daftar fakta, pin, retract + alasan, riwayat
  audit) BELUM dibangun — API-nya tersedia
  (`listMemories`/`setMemoryPinned`/`retractMemory`/`listMemoryAudit`)
  dan siap dipakai R4/R5.

## Keputusan yang didokumentasikan

- **Tombol [+] = menu aksi room** (bukan lampiran file — belum
  diputus): "Lihat anggota" (buka detail room), "Hentikan round"
  (aktif hanya saat round berjalan), "Reset status round" (hanya
  muncul bila status basi, lihat bawah). Lampiran file TIDAK dibangun.
- **Satu round dalam satu waktu (global, R2):** bila round berjalan
  di room LAIN, tombol kirim di room ini nonaktif + spanduk
  menjelaskan room mana yang sedang berjalan ("satu round dalam
  satu waktu. Tunggu selesai atau hentikan dulu.").
- **Status RUNNING basi:** room RUNNING tapi `RelayService` tidak
  berjalan (sistem membunuh service di tengah round — tidak ada
  pemulihan otomatis, R2). UI menampilkan spanduk jujur ("Status
  round tertinggal di RUNNING, tapi service relay tidak berjalan —
  round terpotong … dan tidak bisa dilanjutkan.") + tombol "Reset
  status round" (juga di menu [+]) yang mengembalikan status ke IDLE
  via `setRoundStatus` dan mencatatnya sebagai entri `[Sistem]` di
  transkrip. Reset HANYA ditawarkan bila service memang tidak
  berjalan — round yang sungguhan berjalan tidak bisa di-reset
  dari UI. Deteksi service: `ActivityManager.getRunningServices`
  (deprecated, tapi untuk service milik aplikasi sendiri tetap benar).
- **Nama tampil selalu live** (`RelayRoomManager.displayNameFor` /
  `detectedNamesFor`): kartu pesan + header + detail room resolve
  nama dari detectedName sesi tiap refresh; slot yang belum
  terdeteksi tampil "Mendeteksi…" (R4b — jangan tebak dari slotId).
- **Polling 2 detik** untuk transkrip + status (bukan observer):
  store R1/R2 tidak punya aliran perubahan; polling di `LaunchedEffect`
  yang ikut mati saat layar ditinggalkan. Auto-scroll ke pesan
  terbaru tiap transkrip bertambah.
- **Build lokal di VM ini MUSTAHIL** (loopback Java diputus sandbox
  — daemon Gradle mati dengan "first result from the daemon was
  empty"; pola yang sama seperti keputusan v1.0.6): verifikasi
  compile + test HANYA lewat GitHub Actions (workflow yang sama,
  `testDebugUnitTest` + `assembleRelease`).

## Yang siap dipakai R4/R5

- Seluruh permukaan UI room: daftar, buat (dengan verifikasi
  identitas + pemilih leader), chat, kirim/berhenti/reset, detail
  room + ganti leader — leader kini tersimpan di model Room via API
  memori R1b (`createRoom(leaderSlotId)`, `setLeader`,
  `room.effectiveLeaderId()`).
- `RoomDisplay` murni JVM — R4 bisa menambah pemetaan tampilan
  (mis. status giliran per anggota) tanpa menyentuh Compose.
- API memori siap dipakai R4/R5 untuk layar kelola memori room
  (daftar fakta, pin, retract + alasan, riwayat audit):
  `listMemories` / `setMemoryPinned` / `retractMemory` /
  `listMemoryAudit` / `recordDecision` — layar ini BELUM dibangun.
- Sisa yang masih butuh tes live di HP (belum bisa dibuktikan dari
  VM): tampilan kartu/bubble di kedua tema, auto-scroll saat round
  berjalan panjang, spanduk round basi + reset (butuh service
  dibunuh sistem di tengah round), dan alur buat room dengan akun
  yang namanya belum terdeteksi.
