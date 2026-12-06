# Tampilan Streaming Live — v1.0.12

## Masalah
Satu giliran relay memakan ~60–90 detik (koneksi native baru + model
generate jawaban penuh) dan giliran berjalan berurutan — kartu anggota
baru muncul saat giliran SELESAI, jadi jeda ~2 menit antar kartu terasa
kosong (tes live room "sosmed", 6 Des 2026 08:37–08:48 WIB).

## Perbaikan
- Kartu anggota muncul begitu giliran dimulai, teks parsial ter-update
  live (kata-per-kata) + label "Mengetik…" beranimasi; saat giliran
  selesai, kartu berubah jadi entri final (teks lengkap + "Selesai").
- Spanduk status menyebut siapa yang sedang menulis
  ("Round berjalan — Dhy sedang menulis…").
- Scroll mengikuti teks yang mengalir hanya bila pengguna sudah di
  bawah; bila ia membaca pesan lama, scroll tidak direbut.

## Desain (jangan diubah tanpa alasan)
- State live di `core/relay/LiveTurn.kt` (`LiveTurnStateHolder`,
  StateFlow in-memory proses utama) — BUKAN di RoomStore: teks parsial
  berubah berkali-kali per detik; menulisnya ke file tiap delta akan
  menghantam disk dan berkelahi dengan polling refresh 2 detik.
- `RelayService` mengisi holder dari callback listener engine
  (`onTurnStarted` → `onTurnProgress` → `onTurnFinished`).
  `onTurnProgress` sebelumnya tidak diteruskan ke mana pun.
- `RoomChatScreen` merender kartu live SEBAGAI TAMBAHAN setelah item
  transkrip (key `"live:<roomId>:<turn>"` — tidak bentrok dengan item
  transkrip). Kartu disembunyikan saat entri final sudah masuk
  transkrip (`LiveTurnStateHolder.isTurnResolved`, perbandingan
  timestamp ketat `>` supaya pesan admin pembuka round tidak
  terhitung) atau saat status round basi. Kartu FINISHED yang lebih
  tua dari 10 detik disembunyikan sebagai pengaman.
- Giliran gagal: engine mencatatnya sebagai entri sistem
  ("[Sistem] Giliran X gagal") — kartu live hilang dan catatan sistem
  itu yang tampil. Kartu tidak pernah kosong: teks masih kosong
  menampilkan placeholder "Mengetik…".
- Berhenti di tengah streaming: `stopRound` hanya efektif di batas
  giliran berikutnya (desain R2 — klien native tidak menyediakan
  pembatalan streaming), jadi giliran yang sedang berjalan tetap
  diselesaikan dan entrinya tetap dicatat.

## Verifikasi
- Test baru `core/relay/LiveTurnTest.kt` (transisi holder +
  deteksi entri final + kartu FINISHED basi).
- CI: testDebugUnitTest + assembleRelease (GitHub Actions).
