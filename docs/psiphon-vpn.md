# VPN Psiphon bawaan (v1.0.37)

Setting > **VPN (Psiphon)**: tunnel Psiphon di dalam Muse Hub untuk
ganti lokasi IP (mis. United States). Hanya lalu lintas Muse Hub
yang lewat tunnel — WebView semua tab akun + jalur native (REST,
WebSocket Noise, avatar, download, update). Aplikasi lain di HP
tidak terpengaruh.

## Cara kerja

Library resmi Psiphon Android (`ca.psiphon:psiphontunnel`, GPL-3.0,
lihat `NOTICE.md`) tidak menyediakan `VpnService`/tun2socks; pola
resmi sample TunneledWebView adalah proxy HTTP lokal di dalam
aplikasi. Muse Hub mengikuti pola itu:

1. `PsiphonVpnService` (foreground service, proses utama) menjalankan
   tunnel dan menerima port proxy HTTP lokal dari Psiphon.
2. Keadaan VPN ditulis ke file bersama (`filesDir/vpn/state.json`)
   dan di-broadcast ke proses akun.
3. `ProxyRuntime` mengarahkan WebView (ProxyController per proses)
   dan jalur native ke proxy lokal Psiphon itu.

Anti-bocor: selama VPN dinyalakan user, rute selalu proxy lokal
Psiphon — atau port mati bila tunnel belum listening/mati, sehingga
tab diblokir/error terlihat dan IP asli tidak bocor diam-diam.
Pengecualian yang tidak bisa dijamin mode ini: WebRTC di WebView
tidak memakai proxy (bisa membocorkan IP asli ke situs yang memakai
WebRTC) dan timezone HP tetap terbaca situs lewat API i18n.

VPN dan proxy manual (v1.0.36) saling eksklusif: menyambungkan VPN
mematikan proxy manual; proxy manual tidak bisa dinyalakan selama
VPN menyala.

Default mati: tanpa menyalakan VPN, perilaku aplikasi persis
seperti v1.0.36. Tidak ada izin VPN sistem yang diminta (mode proxy
lokal), jadi tidak berebut dengan aplikasi VPN lain di HP.

## Syarat config Psiphon Inc. (WAJIB sebelum bisa menyambung)

Psiphon tidak mempublikasikan config yang bisa disalin. Setiap
integrator menerima config sendiri dari Psiphon Inc. — hubungi
**sponsor@psiphon.ca** dan minta config integrasi Psiphon Tunnel
Core untuk aplikasi Android. Yang akan diberikan:

- `PropagationChannelId`
- `SponsorId`
- `RemoteServerListURLs` (JSON array URL daftar server)
- `RemoteServerListSignaturePublicKey`
- (mungkin) embedded server entries

Isi nilai-nilai itu di Setting > VPN (Psiphon) > **Config Psiphon**,
simpan, pilih negara (mis. United States), lalu **Sambungkan VPN**.
Config tersimpan hanya di HP (folder privat aplikasi), tidak
di-commit ke repo dan tidak dicatat ke log. Jangan memakai ID
contoh dari sample/dokumentasi — tunnel tidak akan menyambung
dengan benar dan itu menyalahi ketentuan Psiphon.

## Tes di HP

1. Install APK v1.0.37 (timpa versi lama, sesi akun tetap).
2. Setting > VPN (Psiphon) > Config Psiphon: isi config resmi,
   Simpan config.
3. Pilih **United States (Amerika)**, ketuk **Sambungkan VPN**.
   Status berubah menyambungkan → terhubung + negara keluar;
   notifikasi persisten muncul dengan tombol Putuskan.
4. Buka tab akun: muse.ai harus termuat lewat tunnel. Cek IP
   keluar dari tab itu (mis. buka situs penampil IP) — harus IP
   Amerika milik jaringan Psiphon (dipakai bersama pengguna lain).
5. Ketuk **Putuskan VPN**: status terputus, koneksi kembali langsung.
6. VPN mati: nyalakan proxy manual lama (v1.0.36) dan pastikan
   tetap jalan seperti sebelumnya.
