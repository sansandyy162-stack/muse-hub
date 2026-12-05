package com.masdien.musehub.core

/**
 * JS bridge download blob: — dipanen dari audit-harvest.md §5.2
 * (Circle-Muse v0.36, terbukti jalan).
 *
 * Di-inject di setiap `onPageFinished` ChatActivity dengan guard
 * `window.__museDownloadBridge` supaya sekali per dokumen.
 *
 * Isi:
 * 1. Catat anchor terakhir yang diklik (`window.__lastAnchor`
 *    {href, download}) — dipakai Kotlin untuk nama file asli saat
 *    download datang lewat `setDownloadListener`, bukan lewat klik
 *    yang ditangkap JS.
 * 2. Tangkap klik link blob: di capture phase, bila href diawali
 *    "blob:" → preventDefault + stopPropagation + panggil
 *    `window.__museFetchAndSend(href, filename)`.
 * 3. `__museFetchAndSend`: fetch(url, credentials include) → blob →
 *    FileReader.readAsDataURL → kirim base64 ke
 *    `window.MuseDownloadBridge.onFileData(base64, filename, mimeType)`
 *    atau `onFileError(pesan)` bila gagal.
 *
 * Link http/https biasa TIDAK disentuh script ini — tetap lewat
 * DownloadManager (lebih hemat memori untuk file besar).
 *
 * Batasan (audit §5.2): isi file lewat bridge (base64) — file yang
 * sangat besar (ratusan MB) bisa lambat; link blob: yang sudah dicabut
 * halamannya sebelum fetch jalan juga gagal.
 */
object DownloadJs {

    const val DOWNLOAD_BRIDGE_JS: String = """
(function() {
  if (window.__museDownloadBridge) return;
  window.__museDownloadBridge = true;

  // 1) Catat anchor terakhir yang diklik (untuk nama file asli).
  document.addEventListener('click', function(e) {
    var a = e.target.closest('a');
    if (a) window.__lastAnchor = { href: a.getAttribute('href') || '',
                                   download: a.getAttribute('download') || '' };
  }, true);

  // 2) Tangkap klik link blob (capture phase, sebelum handler lain).
  document.addEventListener('click', function(e) {
    var a = e.target.closest('a');
    if (!a) return;
    var href = a.getAttribute('href') || '';
    if (href.indexOf('blob:') !== 0) return;
    e.preventDefault(); e.stopPropagation();
    var filename = a.getAttribute('download') || 'download';
    window.__museFetchAndSend(href, filename);
  }, true);

  // 3) Ambil isi + kirim base64 ke aplikasi.
  window.__museFetchAndSend = function(url, filename) {
    fetch(url, { credentials: 'include' }).then(function(r) {
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.blob();
    }).then(function(blob) {
      var reader = new FileReader();
      reader.onloadend = function() {
        var base64 = String(reader.result || '').split(',')[1] || '';
        window.MuseDownloadBridge.onFileData(
          base64, filename, blob.type || 'application/octet-stream');
      };
      reader.onerror = function() {
        window.MuseDownloadBridge.onFileError('gagal membaca file');
      };
      reader.readAsDataURL(blob);
    }).catch(function(err) {
      window.MuseDownloadBridge.onFileError(String(err && err.message || err));
    });
  };
})();
"""
}
