# File hasil agen di room relay (v1.0.19)

Perintah user 6 Des 2026 17:11 WIB: "Semua hasil file yg dihasilkan
oleh agen2 muse bakal dikirim juga di ruang Agent Hub nya" — setiap
file yang dihasilkan agen Muse dalam sebuah giliran relay JUGA
muncul di room sebagai kartu file yang bisa diunduh/dibuka admin
dari dalam room, tanpa harus membuka tab tiap akun. File tetap masuk
menu File Download seperti biasa bila tersimpan di folder unduhan
Muse Hub.

## Batas yang terbukti dari kode

Balasan native HANYA teks (`delta.text_append` / `delta.message_done`
di `MuseEventParser` — tidak ada event attachment/file di protokol).
Maka file HANYA bisa dideteksi dari dua sumber yang bisa dibuktikan:

### (a) Tautan file di teks balasan — `TurnFileDetector.extractFileLinks`

Tautan http(s) di balasan (markdown `[label](url)` + URL telanjang)
yang bentuknya tautan file: path diakhiri ekstensi file yang dikenal
(pdf/docx/xlsx/zip/apk/png/mp4/… — lihat `FILE_EXTENSIONS`), atau
mengandung `/download`. Tautan halaman biasa (tanpa ekstensi, tanpa
penanda unduh) BUKAN file. `blob:` / `data:` / skema non-http(s)
dikecualikan (tidak bisa diunduh dari aplikasi).

CATATAN JUJUR: bentuk tautan file dari Muse belum pernah dilihat
langsung di balasan live (belum ada sampel) — aturan ini memakai pola
umum (nama file di path / endpoint unduh). Bila balasan live memakai
bentuk tautan lain, kirim sampel teks balasannya supaya aturan ini
diperluas.

### (b) File baru di folder unduhan — `TurnFileDetector.snapshot/detect`

Folder "Muse Hub" di Downloads dipotret sebelum tiap giliran dan
dibandingkan sesudahnya; file yang baru muncul / berubah selama
giliran itu (masih ada di disk, ukuran > 0) dilampirkan sebagai kartu
lokal. Satu instance detektor dipakai satu round (dibuat
`RelayEngine` per `startRound`, dipakai bersama semua giliran
paralel): satu file lokal hanya diklaim SATU giliran.

Giliran native sendiri TIDAK mengunduh apa pun — sumber ini praktis
hanya terpicu bila ada yang mendarat di folder itu selama giliran
berjalan (mis. admin mengunduh dari tab WebView di saat yang sama).

## Alur

- `RelayEngine.runTurn`: potret folder sebelum `sendTurn`; setelah
  hasil giliran, `detect(teks, potret)` → kartu dilampirkan ke entri
  transkrip giliran itu (`RelayRoomManager.appendMessage(..., files)`).
  Giliran gagal tidak menghasilkan kartu. Giliran ApprovalDenied
  memakai teks parsialnya.
- Model: `RelayRoom.AttachedFile` (nama + ukuran? + `localPath` /
  `downloadUrl`) di `TranscriptEntry.files` (JSON key `"files"`,
  entri lama tanpa kunci itu = tanpa kartu).
- UI: `RoomChatScreen.MemberCard` merender kartu di bawah teks
  giliran (nama + ukuran / "Tautan unduh"). Kartu streaming live
  TIDAK membawa kartu file — kartu muncul di entri final begitu
  giliran selesai.
- Ketuk kartu:
  - Lokal → `RealFileRepository.openFile("file:<path>")`; bila id
    itu tidak cocok dengan entri hasil scan (API 29+: MediaStore
    memakai id `"ms:<rowId>"`), fallback ke entri hasil scan
    dengan nama yang sama.
  - Jarak jauh → unduh dulu ke folder "Muse Hub"
    (`DownloadSaver.downloadUrlToDownloads`, streaming, maks
    200 MB) — jadi ikut masuk menu File Download — lalu openFile
    dengan nama AKHIR hasil unduhan (bisa berbeda dari nama yang
    diminta bila nama sudah dipakai — File API meng-uniquify,
    MediaStore bisa menambah suffix). Selama mengunduh kartu
    menampilkan spinner + "Mengunduh…".
- Nama kartu: label markdown bila mirip nama file; label tanpa
  ekstensi tapi masuk akal + URL punya ekstensi dikenal → digabung
  ("Data" + .pdf → "Data.pdf"); sisanya segmen terakhir path URL.

## Yang TIDAK dilakukan

- Tidak ada file yang dikarang: tanpa tautan file di balasan dan
  tanpa file baru di folder, giliran tidak punya kartu sama sekali.
- Tidak ada perubahan perilaku lain: antrean pesan (scope utama
  v1.0.19), peran admin v1.0.18, auto-update v1.0.17 tidak disentuh.

## Test

- `TurnFileDetectorTest` (11 test): tautan markdown/telanjang,
  halaman biasa bukan file, blob dikecualikan, /download tanpa
  ekstensi, dedupe, file baru di folder, file lama tidak terlampir,
  klaim satu giliran, detector tanpa folder, gabungan tautan+lokal.
- `RelayEngineTest`: balasan bertautan → kartu terlampir di entri;
  balasan tanpa file → tanpa kartu; giliran gagal → tanpa kartu;
  file muncul di folder selama giliran → kartu lokal terlampir.
- `RoomStoreManagerTest`: `appendMessage` dengan kartu file
  round-trip JSON.
- `RoomDisplayTest`: `mapTranscript` membawa kartu ke MemberMessage.
