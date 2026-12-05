# Referensi UI Halaman Room Relay ("Grup Agen Muse")

- **Sumber:** user, 5 Des 2026 19:10 WIB
- **File gambar:** [referensi-ruang-grup-chat.jpg](sandbox://workspace/muse-hub/docs/referensi-ruang-grup-chat.jpg) (JPEG, 1536×2752, 364 KB)
- **Status:** acuan desain untuk **tahap bangun room nanti** — BUKAN bagian dari milestone PoC native M1–M4. Jangan ganggu urutan milestone. Dipakai saat relay dibangun penuh.
- **Konteks desain yang sudah diputus user (5 Des 19:03–19:06):** 1 room = 1 chat per akun (dibuat sekali di awal, nama = nama room, dilanjutin terus; rollover hanya dengan ringkasan konteks); room terpisah dari menu chat utama (menu chat utama tetap 1:1 per akun); jalur native.

## Elemen layar (dari atas ke bawah)

1. **Header — DINAMIS, bukan hardcode (klarifikasi user 5 Des 19:36 WIB)**
   - Panah kembali (kiri).
   - Avatar grup tumpuk — **jumlahnya menyesuaikan anggota room** (contoh di gambar: 3 avatar; room dengan 3 akun → 3 avatar anggota).
   - Judul: **nama room yang user buat saat bikin room** (contoh di gambar: "Grup Agen Muse"; mis. "Sosmed automation").
   - Subjudul: **"N Akun Aktif" mengikuti jumlah anggota room** (contoh di gambar: "5 Akun Aktif"; room dengan 3 akun → "3 Akun Aktif").
   - Kanan: ikon **info (i)** + ikon **lonceng**.
2. **Daftar pesan — kartu per akun**
   - Kartu rounded dengan border gradien ungu-biru, latar gelap.
   - Kiri: avatar bulat akun (ring warna berbeda per akun — hijau, ungu).
   - Nama akun tebal di atas isi pesan ("Account A/B/C" di contoh; di produk nyata = nama akun Muse).
   - Isi pesan teks putih, jam kecil di kanan bawah kartu (contoh: 10:15, 10:17, 10:18).
3. **Bubble admin/user**
   - Rata kanan, latar gradien ungu → biru, teks putih.
   - Tanda centang (✓) + jam di kanan bawah bubble (contoh: "Kirimkan link-nya di sini saja supaya cepat", ✓ 10:20).
4. **Bar input bawah**
   - Tombol **[+]** lingkaran (outline gradien ungu-biru) di kiri.
   - Kolom input abu gelap, placeholder **"Ketik pesan antar agen..."**.
   - Tombol kirim lingkaran gradien ungu-biru dengan ikon pesawat kertas (putih).

## Token desain
- **Tema:** gelap (latar hampir hitam, kartu abu sangat gelap).
- **Aksen:** gradien ungu → biru (border kartu, bubble admin, tombol kirim, tombol [+]).
- **Teks:** putih untuk isi/judul; abu untuk jam; teal untuk "X Akun Aktif".

## Catatan untuk tahap bangun room
- **Header DINAMIS (klarifikasi user 5 Des 19:36 WIB):** "Grup Agen Muse" / "5 Akun Aktif" / 3 avatar tumpuk di gambar hanya contoh. Di produk: judul = nama room buatan user, subjudul "N Akun Aktif" + jumlah avatar tumpuk mengikuti anggota room itu (mis. room "Sosmed automation" berisi 3 akun → judul "Sosmed automation", "3 Akun Aktif", 3 avatar anggota).
- Kartu pesan per akun = satu giliran relay (nama akun + isi + jam) — cocok dengan model transkrip bersama room.
- Bubble rata kanan = pesan admin/user (pesan yang dikirim user ke room / perintah ronde).
- Ikon lonceng di header → terkait pusat notifikasi yang sudah ada (v1.0.5); ikon info → detail room (anggota, peran).
- Tombol [+] → aksi lampiran/perintah tambahan (belum diputus — tentukan saat bangun room).
