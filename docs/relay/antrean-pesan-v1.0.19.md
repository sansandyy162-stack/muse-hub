# Antrean pesan (v1.0.19)

Perintah user 6 Des 2026 16:58 WIB: "klo agen belum selesai jawab
gw ga bisa kirim pesan lagi. Jgn batasi gw buat kirim pesan nya."
Dikonfirmasi "Gas, bangun v1.0.19" 6 Des 2026 17:04 WIB.

## Perilaku lama (v1.0.16, DIHAPUS)

Tombol kirim dibatasi saat ada round yang berjalan — kirim ditunda
dengan pemberitahuan singkat "Balasan anggota masih berjalan —
tunggu sebentar, lalu kirim lagi." (`RoomDisplay.SendState`
`OwnRoundRunning` / `OtherRoundRunning` + `blockedExplanation`).

## Perilaku baru

- **Tombol kirim AKTIF kapan saja selama ada teks** — tidak peduli
  ada round berjalan di room ini maupun di room lain, dan tidak
  peduli status round (RUNNING/stale/belum ditentukan selesai).
  `RoomDisplay.sendState` kini hanya soal isi pesan
  (Ready / EmptyMessage).
- **Kirim = tampil + antre.** `RelayRoomManager.sendAdminMessage`
  mencatat pesan ke transkrip (langsung tampil sebagai bubble admin)
  DAN mengantrekannya dalam SATU tulis
  (`RoomStore.appendAndEnqueue`) — tidak ada jendela di tengah jalan
  di mana pesan sudah tampil tapi belum terantre.
- **Penguras antrean.** `MessageQueueDrainer` (murni JVM):
  ambil pesan antrean tertua di SEMUA room (FIFO global, tertua dulu
  — `RoomStore.takeOldestPending`), jalankan sebagai satu round
  penuh (`RelayEngine.startRound` dengan `recordAdminMessage =
  false`, karena pesannya sudah dicatat saat dikirim). Satu round
  dalam satu waktu (keputusan R2) tetap dijaga: round berikutnya
  baru dimulai setelah round sebelumnya selesai.
  - COMPLETED → lanjut ke pesan antrean berikutnya.
  - ROOM_NOT_FOUND (room dihapus di tengah jalan) → lanjut ke
    antrean room lain.
  - ALREADY_RUNNING (balapan start ganda) → pesan dikembalikan ke
    DEPAN antrean room-nya, lalu berhenti.
  - STOPPED (user menekan Berhenti) → BERHENTI menguras, sisakan
    antrean apa adanya. Pesan yang round-nya dihentikan TIDAK
    dikembalikan (user yang menghentikan — jangan langsung dijawab
    lagi); pesan itu tetap ada di transkrip sebagai pesan admin
    tanpa balasan.
- **Persisten.** Antrean tersimpan di `rooms.json` per room
  (`RelayRoom.PendingMessage`: id + teks + `queuedAt`) — tidak hilang
  bila aplikasi ditutup/dibunuh di tengah antrean.
- **Pemicu penguras** (`RelayService.drainQueue`, idempotent —
  tidak melakukan apa-apa bila worker sudah berjalan):
  1. Setiap kirim pesan (dari layar room).
  2. Layar room memeriksa berkala (tiap refresh 2 detik): bila
     room IDLE + service tidak berjalan + ada antrean.
  3. Aplikasi dibuka lagi (`MainActivity.onResume` — hanya bila
     `hasAnyPending()`, supaya tidak ada service foreground yang
     dinyalakan tanpa alasan).
- **Tidak mengganggu round berjalan:** round baru hanya dimulai
  setelah round berjalan selesai; giliran yang sudah jalan tidak
  pernah diinterupsi. Status/penanda round v1.0.16 tetap seperti
  sekarang — hanya saja tidak lagi mengunci tombol kirim.

## Model & store

- `RelayRoom.PendingMessage` (id `pend_…`, teks, `queuedAt`) +
  `Room.pendingMessages` (JSON key `"pendingMessages"`, room lama
  tanpa kunci itu = antrean kosong).
- `RoomStore`: `appendAndEnqueue`, `takeOldestPending` (FIFO global),
  `requeueFront`, `hasPending`, `hasAnyPending` — semua
  `@Synchronized` seperti operasi store lainnya.
- `RelayEngine.startRound` mendapat parameter
  `recordAdminMessage: Boolean = true` (default = jalan lama);
  jalan antrean memanggil dengan `false`.

## Test

- `MessageQueueTest` (7 test): kirim masuk transkrip+antrean;
  pesan kosong ditolak / room tidak ada null; persistensi lewat
  baca ulang store + JSON round-trip (termasuk room lama tanpa
  kunci antrean); drain FIFO berurutan lintas room tanpa duplikat
  pesan admin; antrean kosong tidak menjalankan round; room
  dihapus lanjut ke room lain; round berjalan → pesan dikembalikan
  ke depan antrean; round dihentikan → sisakan antrean berikutnya.
- `RelayEngineTest`: `recordAdminMessage=false` tidak mencatat
  pesan dua kali; default tetap mencatat sekali.
- `RoomDisplayTest`: `sendState` hanya soal isi pesan — status
  round tidak pernah memblokir.
