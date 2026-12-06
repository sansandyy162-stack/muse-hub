# Swipe-kiri-untuk-balas (v1.0.21, ala WhatsApp)

## Perintah user (6 Des 20:23 WIB)
"Utk reply. Buble chat bisa di geser ke kiri kaya WA."

## Perilaku
- Geser bubble (kartu agen maupun bubble admin) ke **kiri** melewati
  ambang 80dp → masuk mode balas — SAMA PERSIS seperti tekan lama →
  [Balas] (kutipan "↩ Nama: …" di atas composer; round berikutnya
  hanya dijawab agen yang dibalas; balasan ke pesan admin = broadcast).
- Saat digeser: bubble mengikuti jari (maks 120dp); affordance ikon
  balas dalam lingkaran muncul di belakang bubble (kanan) — memudar +
  membesar + bergeser mengikuti progres geseran.
- Lepas sebelum ambang → bubble beranimasi kembali, tidak memicu
  apa-apa. Lepas melewati ambang → mode balas aktif + bubble kembali.

## Yang TIDAK berubah / tidak bisa
- Tekan lama → menu [Salin] / [Balas] tetap jalan (satu jalur balas:
  `startReply` di `RoomChatScreen.kt` dipakai tekan-lama dan swipe).
- Scroll vertikal tetap mulus: gestur hanya mendeteksi arah
  horizontal; gerakan vertikal melewati slop membatalkan deteksi dan
  diserahkan ke scroll LazyColumn. Ketuk tautan (biru, bisa diklik)
  tetap jalan — ketuk bukan geser, tidak dikonsumsi gestur.
- Layout bubble wrap-content v1.0.20 tidak berubah; antrean pesan +
  targeting balasan v1.0.19/v1.0.20 tidak berubah.
- Pesan sistem TIDAK bisa di-swipe-balas (perintah user).
- Kartu streaming live TIDAK bisa di-swipe-balas: giliran yang sedang
  streaming belum punya entri transkrip (tidak ada entryId untuk
  dikutip/ditarget). Begitu giliran selesai, entri final masuk
  transkrip (≤2 dtk) dan kartunya bisa di-swipe seperti biasa.

## Implementasi
- `core/relay/SwipeReplyLogic.kt` — logika murni (tanpa Android /
  Compose): `clampOffset` (hanya ke kiri, maks 120dp),
  `shouldTriggerReply` (offset ≤ −80dp), `progress` (0..1).
  Diuji `SwipeReplyLogicTest` (14 test).
- `ui/relay/SwipeToReply.kt` — `rememberSwipeReplyState()` (offset di
  `Animatable` untuk animasi kembali), `Modifier.swipeLeftToReply`
  (`detectHorizontalDragGestures` pada bubble — pointer input parent
  jalan dulu sebelum `combinedClickable` anak, jadi geser membatalkan
  long-press dan sebaliknya diam memicu long-press), dan
  `SwipeReplyAffordance` (ikon `Icons.AutoMirrored.Filled.Reply`).
  Akumulasi geser disimpan di variabel lokal blok pointerInput
  (sinkron, tanpa race baca `offset.value` antar event). Animasi
  kembali di-launch dari `rememberCoroutineScope()` kartu —
  `PointerInputScope` BUKAN `CoroutineScope` (pelajaran dari CI
  pertama yang merah karena `scope.launch` di dalam blok pointerInput
  tidak resolve).
- `ui/relay/RoomChatScreen.kt` — `MemberCard` + `AdminBubble` memakai
  state swipe + affordance + gestur; `startReply` diekstrak sebagai
  satu-satunya jalur masuk mode balas.

## Verifikasi
- Harness JVM lokal (`/tmp/v1021-harness`): kompilasi bersih,
  182 test OK (168 lama + 14 baru).
- UI Compose hanya dibuktikan CI GitHub Actions (pelajaran v1.0.18).
