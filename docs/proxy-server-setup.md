# Panduan pasang server proxy sendiri (untuk fitur proxy Muse Hub)

Fitur proxy di Muse Hub (v1.0.36+) **tidak menyediakan server proxy** —
aplikasi hanya menyambungkan semua akun ke proxy HTTP CONNECT milikmu
sendiri, supaya lokasi IP keluar berubah ke lokasi server itu.
Panduan ini memasang proxy-nya di VPS Ubuntu memakai **tinyproxy**
(kecil, sederhana, mendukung CONNECT untuk HTTPS/WSS + autentikasi
username/password).

Yang kamu butuhkan:

- VPS Ubuntu (22.04/24.04) dengan akses `sudo`, IP publik.
  Lokasi VPS = lokasi IP yang akan terlihat. Pilih region yang kamu mau.
- 5 menit.

> **Keamanan dulu, baca ini:** proxy yang terbuka ke internet akan
> dipindai dan dicoba dipakai orang lain. Wajib pakai password kuat
> yang unik (jangan password yang dipakai di tempat lain). Koneksi
> HP → proxy itu HTTP biasa: username/password terkirim sebagai
> Basic auth (base64, **bukan enkripsi**) dan bisa diintip di jaringan
> yang tidak tepercaya di antara HP dan server. Isi HTTPS di dalam
> tunnel tetap terenkripsi seperti biasa. Kalau IP rumahmu statis,
> batasi `Allow` hanya ke IP itu (langkah 2) — itu perlindungan
> terbaik. Jangan pernah membagikan kredensial proxy ini ke siapa pun,
> dan jangan memakai contoh di panduan ini apa adanya.

## 1. Install tinyproxy

```bash
sudo apt update
sudo apt install -y tinyproxy
```

## 2. Konfigurasi

Edit `/etc/tinyproxy/tinyproxy.conf`:

```bash
sudo nano /etc/tinyproxy/tinyproxy.conf
```

Pastikan baris-baris berikut ada (tambah/ubah seperlunya). Ganti
`USERNAME_KAMU` dan `PASSWORD_KUAT_KAMU` dengan pilihanmu sendiri:

```ini
Port 8888
Timeout 600
MaxClients 50

# Autentikasi wajib — tanpa ini proxy-mu terbuka untuk semua orang.
BasicAuth USERNAME_KAMU PASSWORD_KUAT_KAMU

# Siapa yang boleh menyambung.
# Pilihan A (terbaik, IP rumah statis): hanya IP-mu.
#   Allow 203.0.113.55
# Pilihan B (IP rumah dinamis): semua boleh menyambung, tapi tetap
# wajib lolos BasicAuth di atas.
Allow 0.0.0.0/0

# Port tujuan CONNECT yang diizinkan. 443 cukup untuk Muse
# (HTTPS + WebSocket) dan tes IP. Tambah baris ConnectPort lain
# hanya bila benar-benar perlu.
ConnectPort 443
ConnectPort 563

# Jangan umumkan bahwa ini proxy.
DisableViaHeader Yes
```

Catatan:

- Konfigurasi bawaan tinyproxy berisi `Allow 127.0.0.1` — baris itu
  boleh tetap ada, tapi tanpa baris `Allow` tambahan di atas, HP-mu
  dari internet akan ditolak.
- Bila ada baris `Listen` yang aktif, pastikan tidak mengikat hanya
  ke localhost. Bawaan-nya ter-komentar (dengar di semua interface) —
  biarkan begitu.
- `BasicAuth` boleh ditulis beberapa kali untuk beberapa user.

## 3. Restart + nyalakan saat boot

```bash
sudo systemctl enable tinyproxy
sudo systemctl restart tinyproxy
sudo systemctl status tinyproxy --no-pager
```

## 4. Buka port di firewall

Bila memakai `ufw`:

```bash
sudo ufw allow 8888/tcp
```

Bila VPS memakai firewall/security-group dari provider (AWS, GCP,
Oracle, dll.), buka juga port `8888/tcp` di panel provider —
`ufw` saja tidak cukup di sana.

## 5. Tes dari luar server

Dari komputer/HP lain (bukan dari server itu sendiri):

```bash
curl -x http://USERNAME_KAMU:PASSWORD_KUAT_KAMU@IP_SERVER_KAMU:8888 https://api.ipify.org
```

Hasil yang benar: IP servermu tercetak. Tes juga password salah —
harus ditolak (`407 Proxy Authentication Required`):

```bash
curl -v -x http://USERNAME_KAMU:password-salah@IP_SERVER_KAMU:8888 https://api.ipify.org
```

Kalau tes pertama gagal, cek berurutan: `systemctl status tinyproxy`,
port terbuka (`ss -tlnp | grep 8888` di server), firewall provider,
dan baris `Allow` di konfigurasi.

## 6. Isi di Muse Hub

Di aplikasi: **Setting → Proxy (ganti lokasi IP)**:

- **Pakai proxy:** nyalakan
- **Host:** IP/domain servermu (tanpa `http://`, tanpa port)
- **Port:** `8888`
- **Username / Password:** sama seperti `BasicAuth` di atas
- Ketuk **Simpan**, lalu **Tes IP keluar** — harus menampilkan IP
  servermu beserta kota/negara server. Bandingkan dengan tes saat
  proxy nonaktif (IP asli) untuk memastikan lokasi berubah.
- Tab akun yang sedang terbuka: tutup & buka ulang supaya berlaku
  penuh.

Selama proxy aktif, Muse Hub tidak akan diam-diam memakai koneksi
langsung: kalau server proxy mati atau password salah, tab akun
menampilkan error yang jelas — bukan jalan terus pakai IP asli.

## Perawatan

- Ganti password berkala, apalagi bila pernah tersambung dari
  jaringan publik. Edit `BasicAuth`, restart tinyproxy, perbarui
  juga di Setting Muse Hub.
- Pantau log sesekali untuk percobaan masuk asing:
  `sudo journalctl -u tinyproxy --since today`
- Proxy ini untuk pemakaianmu sendiri. Membagikannya (apalagi
  menjual akses) membuat IP servermu bertanggung jawab atas lalu
  lintas orang lain.
