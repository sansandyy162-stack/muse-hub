package com.masdien.musehub.core

/**
 * `NOTIFY_JS` — mesin deteksi "Muse selesai menjawab" di halaman muse.ai.
 *
 * Dipanen dari audit `docs/audit-harvest.md` §3.1 (Circle-Muse v0.17–v0.36).
 * Terbukti jalan live di HP user sejak v0.19 ("Notif beneran muncul pas
 * live", 2 Des 2026).
 *
 * KOREKSI terhadap komentar file lama ([NotificationDetector.kt] tahap 1):
 * larangan DOM-bridge di proyek ini berlaku untuk RELAY
 * (RelayLogic / RELAY_JS), BUKAN untuk deteksi notifikasi. Deteksi
 * "selesai menjawab" via script ini adalah pola yang DIPANEN — bukan
 * pola yang dilarang. File ini TIDAK berisi kode relay apa pun.
 *
 * Prinsip yang membuatnya tahan lama (pelajaran v0.15/v0.16 yang gagal
 * total karena menebak struktur DOM): sinyal utama adalah PERTUMBUHAN
 * TEKS halaman itu sendiri, bukan selector yang kaku. Selector hanya
 * dipakai untuk dua hal yang toleran terhadap perubahan DOM:
 * tombol Stop (generik, banyak bahasa) dan cuplikan balasan terakhir.
 *
 * Cara pakai (dilakukan pemilik WebView, mis. ChatActivity / ChatScreen):
 * 1. Daftarkan bridge dulu: `NotifyBridge(...).inject(webView)`.
 * 2. Di `onPageFinished`, evaluasi [NOTIFY_JS] di WebView itu.
 * Guard `window.__museNotifyBridge` membuat script aktif sekali per
 * dokumen; listener menempel di `document` jadi tetap jalan walau
 * muse.ai pindah halaman ala SPA.
 *
 * Pengawas ganda (keduanya SELALU jalan):
 * - UTAMA: MutationObserver di document.body (childList + subtree +
 *   characterData), throttle max 1x per 500 ms.
 * - JARING PENGAMAN: `setInterval(check, 1500)` — tetap jalan walau
 *   MutationObserver gagal dipasang atau berhenti memicu.
 *
 * Semua selector / akses DOM dibungkus try/catch — satu selector gagal
 * tidak boleh mematikan seluruh `check()`.
 */
object NotifyJs {

    const val NOTIFY_JS: String = """
(function () {
  // Guard: sekali per dokumen.
  if (window.__museNotifyBridge) return;
  window.__museNotifyBridge = true;

  // State machine (audit §3.1).
  var generating = false, stopSeen = false, lastLen = 0;
  var stableChecks = 0, growthChecks = 0, initialized = false;
  var startedNotified = false;
  var lastObserverRun = 0;

  // Kata kunci tombol Stop — dicocokkan longgar (substring, tanpa
  // memperhatikan huruf besar/kecil) di aria-label / title, supaya
  // tahan terhadap perubahan label dan bahasa antarmuka.
  var STOP_WORDS = [
    'stop', 'berhenti', 'hentikan', 'batalkan',
    'detener', 'parar', 'arrêter', 'arreter', 'stoppen',
    'interrompi', 'ferma', '停止', '정지', 'stop generating'
  ];
  // Teks tombol yang persis (audit §3.1) — jalur ketat.
  var STOP_EXACT = [
    'stop', 'berhenti', 'hentikan', 'stop generating', 'batalkan'
  ];

  function lower(s) {
    try { return String(s || '').toLowerCase(); } catch (e) { return ''; }
  }

  function hasStopWord(text) {
    var t = lower(text);
    if (!t) return false;
    for (var i = 0; i < STOP_WORDS.length; i++) {
      if (t.indexOf(STOP_WORDS[i]) !== -1) return true;
    }
    return false;
  }

  // Panjang innerText dari <main>, fallback ke document.body.
  function rootTextLen() {
    try {
      var root = null;
      try { root = document.querySelector('main'); } catch (e) { root = null; }
      if (!root) {
        try { root = document.body; } catch (e) { root = null; }
      }
      if (!root) return 0;
      var t = '';
      try { t = root.innerText || ''; } catch (e) { t = ''; }
      return t.length;
    } catch (e) {
      return 0;
    }
  }

  // Ada tombol Stop yang terlihat? Tiga jalur, dari ketat ke longgar —
  // satu jalur gagal tidak menggugurkan yang lain.
  function stopPresent() {
    // 1) Elemen apa pun yang aria-label / title-nya mengandung kata Stop.
    try {
      var labelled = document.querySelectorAll('[aria-label], [title]');
      for (var i = 0; i < labelled.length; i++) {
        var el = labelled[i];
        var label = '';
        try { label = el.getAttribute('aria-label') || el.getAttribute('title') || ''; } catch (e) { label = ''; }
        if (hasStopWord(label)) return true;
      }
    } catch (e) { /* lanjut ke jalur berikut */ }
    // 2) Tombol yang teksnya persis stop / berhenti / hentikan / batalkan.
    // 3) Cadangan longgar: tombol yang teksnya MENGANDUNG 'stop'.
    try {
      var buttons = document.querySelectorAll('button');
      for (var j = 0; j < buttons.length; j++) {
        var txt = '';
        try { txt = (buttons[j].innerText || buttons[j].textContent || '').trim().toLowerCase(); } catch (e) { txt = ''; }
        if (!txt) continue;
        for (var k = 0; k < STOP_EXACT.length; k++) {
          if (txt === STOP_EXACT[k]) return true;
        }
        if (txt.indexOf('stop') !== -1) return true;
      }
    } catch (e) { /* stopPresent gagal total -> dianggap tidak ada Stop */ }
    return false;
  }

  // Teks balasan asisten TERAKHIR yang panjangnya > 10 karakter.
  // Hanya untuk cuplikan notifikasi — kalau tidak ketemu, string kosong
  // dan notifikasi tetap tampil dengan teks default (audit §3.1).
  function lastReplyText() {
    var selectors = [
      '[data-message-author-role="assistant"]',
      '[data-role="assistant"]',
      '[class*="assistant"]'
    ];
    for (var i = 0; i < selectors.length; i++) {
      var nodes = null;
      try { nodes = document.querySelectorAll(selectors[i]); } catch (e) { nodes = null; }
      if (!nodes || nodes.length === 0) continue;
      for (var j = nodes.length - 1; j >= 0; j--) {
        var t = '';
        try { t = (nodes[j].innerText || '').trim(); } catch (e) { t = ''; }
        if (t.length > 10) return t;
      }
    }
    return '';
  }

  function notifyStarted() {
    if (startedNotified) return;
    startedNotified = true;
    try {
      if (window.MuseNotifyBridge && window.MuseNotifyBridge.onReplyStarted) {
        window.MuseNotifyBridge.onReplyStarted();
      }
    } catch (e) { /* bridge belum terdaftar -> abaikan */ }
  }

  function finish() {
    var snippet = '';
    try { snippet = lastReplyText().slice(0, 140); } catch (e) { snippet = ''; }
    generating = false;
    stopSeen = false;
    stableChecks = 0;
    growthChecks = 0;
    startedNotified = false;
    try {
      if (window.MuseNotifyBridge && window.MuseNotifyBridge.onReplyFinished) {
        window.MuseNotifyBridge.onReplyFinished(snippet);
      }
    } catch (e) { /* bridge belum terdaftar -> abaikan */ }
  }

  function check() {
    var len = rootTextLen();

    // Cek pertama: catat panjang teks awal saja.
    if (!initialized) {
      initialized = true;
      lastLen = len;
      return;
    }

    var stop = false;
    try { stop = stopPresent(); } catch (e) { stop = false; }

    if (stop) {
      // Tombol Stop terlihat -> Muse sedang menjawab.
      generating = true;
      stopSeen = true;
      notifyStarted();
    } else if (generating && stopSeen) {
      // Tombol Stop hilang setelah sempat terlihat -> selesai, langsung.
      lastLen = len;
      finish();
      return;
    }

    if (len > lastLen) {
      var growth = len - lastLen;
      lastLen = len;
      stableChecks = 0;
      if (growth > 20) {
        growthChecks++;
        if (growthChecks >= 2) {
          // Tumbuh > 20 karakter dalam 2 cek berurutan -> streaming
          // tanpa tombol Stop ikut tertangkap; render malas / perubahan
          // kecil tidak dikira balasan baru.
          generating = true;
          notifyStarted();
        }
      } else {
        growthChecks = 0;
      }
    } else if (len < lastLen) {
      // Teks menyusut -> navigasi / render ulang: reset stabilisasi.
      lastLen = len;
      stableChecks = 0;
      growthChecks = 0;
    } else {
      growthChecks = 0;
      if (generating) {
        stableChecks++;
        // Teks stabil 2 cek (~3 detik pada interval 1,5 dtk) -> selesai.
        if (stableChecks >= 2) {
          finish();
          return;
        }
      }
    }
  }

  function checkThrottled() {
    var now = Date.now();
    if (now - lastObserverRun < 500) return;
    lastObserverRun = now;
    try { check(); } catch (e) { /* satu tick gagal -> tick berikut tetap jalan */ }
  }

  // Pengawas UTAMA: MutationObserver (throttle max 1x per 500 ms supaya
  // innerText tidak dihitung tiap mutasi).
  try {
    if (document.body && typeof MutationObserver !== 'undefined') {
      new MutationObserver(checkThrottled).observe(document.body, {
        childList: true, subtree: true, characterData: true
      });
    }
  } catch (e) { /* observer gagal -> interval di bawah tetap jalan */ }

  // JARING PENGAMAN: polling tiap 1,5 detik, SELALU jalan — tidak
  // bergantung pada MutationObserver.
  setInterval(function () {
    try { check(); } catch (e) { /* satu tick gagal -> tick berikut tetap jalan */ }
  }, 1500);
})();
"""
}
