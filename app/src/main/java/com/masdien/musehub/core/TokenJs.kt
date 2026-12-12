package com.masdien.musehub.core

/**
 * TOKEN_JS — baca token Muse dari dalam WebView akun yang sedang login.
 *
 * Dipanen dari Circle-Muse v0.28–v0.36 (audit-harvest.md §2, §7.2).
 * Jalur utama (v1.0.30): Turbopack in-page — pindai
 * `globalThis.TURBOPACK` di halaman yang sudah login, panggil aksi
 * kuota dari konteks halaman (port IN_PAGE_QUOTA_JS Windows v1.0.29).
 * Server Action POST lama (`fetchSubscriptionAction` ke `/` + header
 * `Next-Action`) MATI di server — HTTP 409 "Server Action unavailable",
 * terbukti Windows v1.0.25–v1.0.28; POST kini hanya cadangan sesudah
 * in-page gagal.
 * v1.0.31: reload segar (bypass cache) sebelum cek bila halaman basi
 * atau pemanggilan action terakhir ditolak "not found" (orkestrasi di
 * TokenBridge; JS minta reload lewat `onTokenRequestFreshReload`) +
 * resolusi ID dari chunk SEGAR (`cache: 'reload'`, bukan force-cache)
 * + fallback DOM baca teks halaman pengaturan
 * (`parseSettingsQuotaText`, tanpa klik) + diagnostik umur halaman,
 * tag bundle, info reload, dan ID action yang dipakai.
 * v1.0.32: ID fallback lama v1.0.21 (`406cd444...`, terakhir berhasil
 * baca 7 Des) dicoba EKSPLISIT — in-page sebagai kandidat kedua
 * sesudah default 40e0249e yang mati, dan POST sebagai kandidat kedua
 * sesudah ID hasil resolusi runtime. Pemindaian 0 nama action
 * dilaporkan eksplisit (`pemindaian: 0 nama action`) + jejak semua ID
 * yang dicoba (`dicoba: id=hasil`). DOM 4 fase diperkuat: pindai
 * langsung teks halaman dulu (tanpa klik), pindaian terakhir sebelum
 * menyerah di tiap fase, dan tahap `dom_ok`. Setiap nilai yang
 * disimpan mencatat asalnya (`__museQuotaOrigin`: in-page / post /
 * dom) — dikirim ke bridge sebagai argumen ke-6 `onTokenFound`.
 * v1.0.33: Server Action DEFINITIF mati — screenshot v1.0.32
 * (10 Des 19:53): pemindaian 0 nama action + `sa_try_406cd444` juga
 * HTTP 409 + DOM mentok `dom_phase_0` dua kali. Perbaikan: diagnosis
 * fase DOM 0 yang sebenarnya (`domPhase0Probe`: URL segmen pertama,
 * judul, hitungan tiap selector entry + tombol + nav + dialog +
 * panjang body) dilaporkan ke jejak; fase 0 memindai ulang teks
 * halaman tiap tick (teks /settings bisa muncul belakangan saat
 * hydrate) + kandidat entry `a[href*="/settings"]` dan
 * `[data-testid*="setting"]`; fase 1–3 melaporkan probe ringkas saat
 * deadline; Kotlin menavigasi WebView ke /settings bila fase 0 gagal
 * (sekali per cek, hanya bila tab tidak aktif) dan mengembalikan tab
 * sesudah cek — JS melewati SA bila flag `__museSkipSaCheck` disetel
 * Kotlin sesudah halaman /settings dimuat. Pindaian RSC inline
 * (self.__next_f) SENGAJA tidak dikejar: payload inline ter-escape
 * sebagai string, jadi parseRscText (dibangun untuk stream RSC mentah
 * dari POST) tidak berlaku langsung — tanpa bukti live, jangan tebak.
 * Jalur cadangan: DOM 4 fase, hanya bila in-page + POST gagal.
 *
 * Perilaku yang dijaga dari audit:
 * - `rawFetch` = `window.__museRawFetch`, fetch asli yang disimpan
 *   SEBELUM `window.fetch` dibungkus (§2.1). Server Action HARUS pakai
 *   fetch asli, bukan yang terbungkus.
 * - `actionId` dicari runtime dari bundle `/_next/static/` (max 12,
 *   pola hex 40–42 karakter sebelum `"fetchSubscriptionAction"`);
 *   fallback hardcode `406cd44441421b58cea8309747129141947de9f499` (§2.2).
 *   ⚠️ ID hardcode bisa basi saat muse.ai redeploy — resolusi runtime
 *   yang utama; hasil di-cache di `window.__museSubActionId`.
 * - Auto-sync senyap sekali per halaman, ~1,5 dtk setelah load, guard
 *   `window.__museInitialSyncScheduled` (§2.1). Auto-sync TIDAK pernah
 *   memunculkan toast — itu diputuskan di sisi Kotlin (TokenBridge).
 * - Dua panggilan bersamaan (auto-sync + "Cek token" manual) berbagi
 *   satu promise (`window.__museQuotaFetching` /
 *   `window.__museQuotaPromise`).
 * - Intersepsi `window.fetch` pass-through penuh: request tidak diubah /
 *   diblokir; hanya respons `/api/session` yang di-clone dan dibaca —
 *   401 = sesi kedaluwarsa (§2.5).
 * - Deteksi nama dari `document.title` regex `/Chat\s*[—\-]\s*(.+)$/i`
 *   + observer langsung di elemen `<title>` + cek berkala 400 ms
 *   (BUG 8 v0.35: MutationObserver body TIDAK melihat perubahan title
 *   karena title ada di `<head>`).
 * - Deteksi avatar heuristik skor §7.2; kandidat skor LEBIH TINGGI
 *   boleh menggantikan yang sudah dikirim (BUG 10 v0.35).
 *
 * Kontrak bridge yang dipakai JS ini:
 * - `MuseTokenBridge.onTokenFound(remainingPct, resetText, extraText,
 *   isUsagePage, planName, origin)` — origin v1.0.32: 'in-page' /
 *   'post' / 'dom', asal nilai yang disimpan (dialog menampilkan
 *   sumbernya) / `.onTokenStage(stage)` /
 *   `.onTokenCheckSucceeded()` / `.onTokenDomFallback()` /
 *   `.onTokenDiagnostic(diagText)` (TokenBridge; diagnostik in-page
 *   v1.0.30 — teks ringkas nama action + tahap + alasan, tanpa nilai)
 *   / `.onTokenCheckStarted()` (v1.0.32 — reset jejak per cek) /
 *   `.onTokenRequestFreshReload()` (v1.0.31 — minta reload segar).
 * - `MuseAccountBridge.onSessionStatus(vmState, vmName, expired)` /
 *   `.onDetectedName(name)` / `.onAvatarFound(url)` — bridge ini
 *   BELUM ada di Muse Hub saat file ini ditulis; semua pemanggilan
 *   dijaga `typeof ... === 'function'` supaya TOKEN_JS tidak crash
 *   bila bridge belum didaftarkan (TODO: pekerja MuseAccountBridge).
 *
 * Tampilan token ikut keputusan user 5 Des 2026: free = SISA dalam %
 * (`remainingPct`), extra = PEMAKAIAN dari total (`extraUsedPct` +
 * `extraText` mis. `"1% used (29B tokens left)"`).
 *
 * TIDAK ada kode relay di sini — relay v1 TIDAK ada (WebView-first).
 */
object TokenJs {

    const val TOKEN_JS: String = """
(function() {
  if (window.__museTokenJsInstalled) return;
  window.__museTokenJsInstalled = true;
  // v1.0.31: cap waktu install — cadangan umur halaman bila
  // performance.timeOrigin tidak tersedia.
  window.__museTokenJsInstalledAt = Date.now();

  var FALLBACK_SUB_ACTION_ID = '406cd44441421b58cea8309747129141947de9f499';
  var SA_TIMEOUT_MS = 15000;

  function callTokenBridge(name, args) {
    try {
      var b = window.MuseTokenBridge;
      if (b && typeof b[name] === 'function') b[name].apply(b, args);
    } catch (e) {}
  }
  function stage(s) { callTokenBridge('onTokenStage', [s]); }
  function callAccountBridge(name, args) {
    try {
      var b = window.MuseAccountBridge;
      if (b && typeof b[name] === 'function') b[name].apply(b, args);
    } catch (e) {}
  }

  // ------------------------------------------------------------------
  // fetch asli + pembungkus pass-through untuk /api/session (§2.5)
  // ------------------------------------------------------------------
  if (!window.__museRawFetch) {
    try { window.__museRawFetch = window.fetch.bind(window); } catch (e) {}
  }
  var rawFetch = window.__museRawFetch;

  if (!window.__museFetchWrapped && rawFetch) {
    window.__museFetchWrapped = true;
    try {
      window.fetch = function() {
        var url = '';
        try {
          var a0 = arguments[0];
          url = (typeof a0 === 'string') ? a0 : (a0 && a0.url ? a0.url : '');
        } catch (e) {}
        var p = rawFetch.apply(window, arguments);
        if (url.indexOf('/api/session') !== -1) {
          p.then(function(res) {
            try {
              res.clone().json().then(function(d) {
                var expired = (res.status === 401);
                var vmState = (d && (d.vm_state || d.vmState)) || (d && d.status) || '';
                var vmName = (d && (d.vm_name || d.vmName)) || '';
                callAccountBridge('onSessionStatus', [String(vmState), String(vmName), !!expired]);
                // v1.0.35 (bug 6): email sesi live — sumber terpercaya
                // untuk identitas slot (kartu dashboard sebelumnya hanya
                // menampilkan email yang diketik manual saat tambah akun
                // dan tidak pernah diperbarui dari sesi).
                var email = (d && (d.email || d.user_email)) ||
                  (d && d.user && d.user.email) ||
                  (d && d.account && d.account.email) || '';
                if (email) callAccountBridge('onDetectedEmail', [String(email), 'session']);
              }).catch(function() {
                if (res.status === 401) callAccountBridge('onSessionStatus', ['', '', true]);
              });
            } catch (e) {}
          }).catch(function() {});
        }
        return p;
      };
    } catch (e) {}
  }

  // ------------------------------------------------------------------
  // Util kecil
  // ------------------------------------------------------------------
  function qAll(sel) {
    try { return Array.prototype.slice.call(document.querySelectorAll(sel)); }
    catch (e) { return []; }
  }
  function firstVisible(list) {
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!el) continue;
      try {
        var r = el.getBoundingClientRect();
        if (r.width > 0 && r.height > 0) return el;
      } catch (e) {}
    }
    return null;
  }

  // ------------------------------------------------------------------
  // Umur halaman + tag bundle (diagnostik v1.0.31)
  // ------------------------------------------------------------------
  // Umur halaman sejak navigasi — dari performance.timeOrigin bila
  // ada, cadangan waktu install TOKEN_JS. Dipakai diagnostik untuk
  // membedakan bundle basi (halaman dimuat berhari-hari lalu) dari
  // action yang memang sudah dihapus server.
  function pageAgeText() {
    var t0 = 0;
    try {
      if (typeof performance !== 'undefined' && performance.timeOrigin) t0 = performance.timeOrigin;
    } catch (e) {}
    if (!t0) t0 = window.__museTokenJsInstalledAt || Date.now();
    var ms = Date.now() - t0;
    if (ms < 0) ms = 0;
    if (ms < 60000) return 'baru saja';
    var mnt = Math.floor(ms / 60000);
    if (mnt < 60) return mnt + ' mnt';
    var jam = Math.floor(mnt / 60);
    if (jam < 48) return jam + ' jam';
    return Math.floor(jam / 24) + ' hari';
  }
  // Tag file chunk pertama — sidik jari bundle yang dimuat halaman
  // ini (berubah tiap deploy; bandingkan sebelum/sesudah reload).
  function bundleTag() {
    try {
      var s = document.querySelector('script[src*="/_next/static/chunks/"]');
      if (!s || !s.src) return '';
      var file = String(s.src).split('/').pop().split('?')[0];
      return file.slice(0, 24);
    } catch (e) { return ''; }
  }

  // ------------------------------------------------------------------
  // Resolusi actionId Server Action saat runtime (§2.2)
  // ------------------------------------------------------------------
  function resolveSubscriptionActionId() {
    if (window.__museSubActionId) return Promise.resolve(window.__museSubActionId);
    if (!rawFetch) {
      window.__museSubActionId = FALLBACK_SUB_ACTION_ID;
      return Promise.resolve(FALLBACK_SUB_ACTION_ID);
    }
    var scripts = qAll('script[src*="/_next/static/"]').slice(0, 12);
    var chain = Promise.resolve(null);
    scripts.forEach(function(s) {
      chain = chain.then(function(found) {
        if (found) return found;
        // v1.0.31: 'reload' (bukan force-cache) — ID harus dibaca dari
        // chunk SEGAR, bukan cache HTTP yang bisa basi berhari-hari.
        return rawFetch(s.src, { cache: 'reload' }).then(function(r) {
          return r.text();
        }).then(function(txt) {
          var m = txt.match(/["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"/);
          if (m) { window.__museSubActionId = m[1]; return m[1]; }
          return null;
        }).catch(function() { return null; });
      });
    });
    return chain.then(function(found) {
      if (found) return found;
      window.__museSubActionId = FALLBACK_SUB_ACTION_ID;
      return FALLBACK_SUB_ACTION_ID;
    });
  }

  // ------------------------------------------------------------------
  // Parse respons RSC (§2.3)
  // ------------------------------------------------------------------
  function findSubscriptionIn(node, depth) {
    if (!node || typeof node !== 'object' || depth > 4) return null;
    if (node.subscription && typeof node.subscription === 'object') return node.subscription;
    for (var k in node) {
      if (!Object.prototype.hasOwnProperty.call(node, k)) continue;
      var v = findSubscriptionIn(node[k], depth + 1);
      if (v) return v;
    }
    return null;
  }
  function extractBalancedJson(text, startIdx) {
    var depth = 0, inStr = false, esc = false;
    for (var i = startIdx; i < text.length; i++) {
      var c = text[i];
      if (inStr) {
        if (esc) esc = false;
        else if (c === '\\') esc = true;
        else if (c === '"') inStr = false;
      } else {
        if (c === '"') inStr = true;
        else if (c === '{') depth++;
        else if (c === '}') {
          depth--;
          if (depth === 0) return text.slice(startIdx, i + 1);
        }
      }
    }
    return null;
  }
  function parseRscText(text) {
    if (!text || text.indexOf('subscription') === -1) return null;
    var lines = text.split('\n');
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      var colon = line.indexOf(':');
      var body = (colon >= 0 && colon <= 4) ? line.slice(colon + 1) : line;
      try {
        var parsed = JSON.parse(body);
        var sub = findSubscriptionIn(parsed, 0);
        if (sub) return sub;
      } catch (e) {}
    }
    try {
      var keyIdx = text.indexOf('"subscription":');
      if (keyIdx !== -1) {
        var braceIdx = text.indexOf('{', keyIdx);
        if (braceIdx !== -1) {
          var json = extractBalancedJson(text, braceIdx);
          if (json) return JSON.parse(json);
        }
      }
    } catch (e) {}
    return null;
  }
  function pctFromLabel(label) {
    if (typeof label !== 'string') return null;
    var m = label.match(/(\d+(?:\.\d+)?)\s*%/);
    if (!m) return null;
    var v = Math.round(parseFloat(m[1]));
    return (v >= 0 && v <= 100) ? v : null;
  }
  function parseSubscriptionObject(sub) {
    if (!sub || typeof sub !== 'object') return null;
    var usage = sub.usage || {};
    var weeklyPct = null;
    if (typeof usage.percentUsed === 'number') weeklyPct = Math.round(usage.percentUsed);
    if (weeklyPct === null) weeklyPct = pctFromLabel(sub.usageRowValueLabel);
    if (weeklyPct === null) weeklyPct = pctFromLabel(usage.usageRowValueLabel);
    if (weeklyPct !== null && (weeklyPct < 0 || weeklyPct > 100)) weeklyPct = null;

    var resetText = '';
    if (typeof sub.statusSubtitle === 'string') resetText = sub.statusSubtitle;
    else if (typeof usage.resetsAt === 'number') {
      try {
        var d = new Date(usage.resetsAt * 1000);
        resetText = 'Reset ' + d.toLocaleDateString() + ' ' +
          d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
      } catch (e) {}
    }
    var plan = '';
    var rawPlan = sub.usageRowLabel || (sub.tier && sub.tier.name) || '';
    if (typeof rawPlan === 'string' && rawPlan) {
      plan = rawPlan.replace(/\s+plan\s*$/i, '');
      plan = plan.charAt(0).toUpperCase() + plan.slice(1);
    }
    // --- Token tambahan: cari label dari beberapa nama field yang
    // mungkin (bentuk respons SA bisa berubah), lalu normalisasi ke
    // bentuk kanonik "X% used (YT tokens left)" bila bisa dihitung.
    // Bug v1.0.0: label live tidak selalu mengandung '%' sehingga
    // pemakaian tidak pernah ter-parse di Kotlin.
    var additionalText = '';
    var topupLabelCandidates = [
      sub.topupRowValueLabel, usage.topupRowValueLabel,
      sub.topUpRowValueLabel, usage.topUpRowValueLabel,
      sub.topupUsageRowValueLabel, usage.topupUsageRowValueLabel,
      sub.additionalUsageRowValueLabel, usage.additionalUsageRowValueLabel,
      sub.additionalTokensRowValueLabel, usage.additionalTokensRowValueLabel,
      sub.extraRowValueLabel, usage.extraRowValueLabel,
      sub.topupRowLabel, usage.topupRowLabel,
      sub.topupUsageLabel, usage.topupUsageLabel,
      sub.additionalTokensLabel, usage.additionalTokensLabel,
      sub.extraTokensLabel, usage.extraTokensLabel,
      sub.topupPercentLabel, usage.topupPercentLabel
    ];
    // Utamakan label yang mengandung angka (nilai), bukan sekadar nama
    // baris ("Top-up tokens") — v1.0.5.
    for (var ti = 0; ti < topupLabelCandidates.length; ti++) {
      var cand = topupLabelCandidates[ti];
      if (typeof cand === 'string' && cand && /\d/.test(cand)) {
        additionalText = cand;
        break;
      }
    }
    if (!additionalText) {
      for (var tj = 0; tj < topupLabelCandidates.length; tj++) {
        var cand2 = topupLabelCandidates[tj];
        if (typeof cand2 === 'string' && cand2) { additionalText = cand2; break; }
      }
    }
    var addPct = pctFromLabel(additionalText);
    // Jumlah token dari angka maupun string bersufiks ("29B", "1.5B",
    // "500M", "12000") — total/saldo bisa berbentuk string di respons.
    function tokensAmount(v) {
      if (typeof v === 'number' && isFinite(v)) return v;
      if (typeof v !== 'string') return null;
      var m = v.replace(/,/g, '').match(/(\d+(?:\.\d+)?)\s*([KMB])?/i);
      if (!m) return null;
      var n = parseFloat(m[1]);
      var suf = (m[2] || '').toUpperCase();
      if (suf === 'B') n *= 1e9;
      else if (suf === 'M') n *= 1e6;
      else if (suf === 'K') n *= 1e3;
      return n;
    }
    function tokensShortLabel(v) {
      if (typeof v === 'string' && v) return v.replace(/,/g, '').trim();
      if (typeof v === 'number' && isFinite(v)) {
        if (v >= 1e9) return (Math.round(v / 1e8) / 10) + 'B';
        if (v >= 1e6) return (Math.round(v / 1e5) / 10) + 'M';
        return String(Math.round(v));
      }
      return '';
    }
    // v1.0.5: pindai dalam objek subscription — nama field topup di
    // respons live bisa berbeda dari yang dipanen (mis. bersarang di
    // sub.topup / usage.additionalTokens, atau bernama
    // "topUpRowValueLabel"). Kumpulkan label berangka + angka
    // total/saldo/persen dari kunci yang mengandung topup/additional/extra.
    function scanTopup(obj, depth, out) {
      if (!obj || typeof obj !== 'object' || depth > 3) return;
      for (var k in obj) {
        if (!Object.prototype.hasOwnProperty.call(obj, k)) continue;
        var v = obj[k];
        var kl = String(k).toLowerCase();
        var isTop = /top.?up|additional|extra/.test(kl);
        if (isTop) {
          if (typeof v === 'string' && v) out.labels.push(v);
          else if (typeof v === 'number' && isFinite(v)) {
            if (/total/.test(kl)) out.total = v;
            else if (/balance|remaining|left/.test(kl)) out.balance = v;
            else if (/used|percent/.test(kl)) out.usedPct = v;
          } else if (v && typeof v === 'object') {
            scanTopup(v, depth + 1, out);
          }
        } else if (v && typeof v === 'object') {
          scanTopup(v, depth + 1, out);
        }
      }
    }
    if (addPct === null) {
      var topTotal = tokensAmount(usage.topupTotal);
      if (topTotal === null) topTotal = tokensAmount(sub.topupTotal);
      if (topTotal === null) topTotal = tokensAmount(usage.topupTotalTokens);
      if (topTotal === null) topTotal = tokensAmount(sub.topupTotalTokens);
      if (topTotal === null) topTotal = tokensAmount(usage.additionalTotal);
      if (topTotal === null) topTotal = tokensAmount(sub.additionalTotal);
      var topBal = tokensAmount(usage.topupBalance);
      if (topBal === null) topBal = tokensAmount(sub.topupBalance);
      if (topBal === null) topBal = tokensAmount(usage.topupRemaining);
      if (topBal === null) topBal = tokensAmount(sub.topupRemaining);
      if (topBal === null) topBal = tokensAmount(usage.additionalBalance);
      if (topBal === null) topBal = tokensAmount(sub.additionalBalance);
      // Pindai dalam bila field langsung tidak ada / tidak cukup.
      if (topTotal === null || topBal === null || !additionalText) {
        var found = { labels: [], total: null, balance: null, usedPct: null };
        scanTopup(sub, 0, found);
        if (!additionalText) {
          for (var li = 0; li < found.labels.length; li++) {
            if (/\d/.test(found.labels[li])) { additionalText = found.labels[li]; break; }
          }
          if (!additionalText && found.labels.length) additionalText = found.labels[0];
          addPct = pctFromLabel(additionalText);
        }
        if (topTotal === null && found.total !== null) topTotal = found.total;
        if (topBal === null && found.balance !== null) topBal = found.balance;
        if (addPct === null && found.usedPct !== null) {
          var up = Math.round(found.usedPct);
          if (up >= 0 && up <= 100) addPct = up;
        }
      }
      if (addPct === null && topTotal !== null && topTotal > 0 && topBal !== null && topBal >= 0) {
        addPct = Math.round(100 * (1 - topBal / topTotal));
        if (addPct < 0) addPct = 0;
        if (addPct > 100) addPct = 100;
        additionalText = addPct + '% used (' + tokensShortLabel(topBal) + ' tokens left)';
      }
    }
    // Label mentah "29B tokens left" (tanpa %) tetap dibawa apa adanya
    // — Kotlin mem-parse totalnya; pemakaian jadi null ("belum terbaca")
    // bila tidak bisa dihitung, bukan 0% palsu.
    var unlimited = !!(usage.unlimited || sub.unlimited ||
      (typeof sub.usageRowValueLabel === 'string' && /unlimited/i.test(sub.usageRowValueLabel)) ||
      (typeof additionalText === 'string' && /unlimited/i.test(additionalText)));
    if (weeklyPct === null && addPct === null && !unlimited) return null;
    var remainingPct = (weeklyPct === null) ? -1 : (100 - weeklyPct);
    if (unlimited) {
      remainingPct = 100;
      if (!additionalText) additionalText = 'Tanpa batas';
    }
    return {
      remainingPct: remainingPct, resetText: resetText, plan: plan,
      additionalText: additionalText, extraUsedPct: addPct, unlimited: unlimited
    };
  }

  // ------------------------------------------------------------------
  // Jalur in-page Turbopack (v1.0.30) — port IN_PAGE_QUOTA_JS Windows.
  // Server Action POST mati di server (HTTP 409 "Server Action
  // unavailable", terbukti Windows v1.0.25–v1.0.28 untuk akun Elio):
  // baca kuota dari DALAM halaman yang sudah login — pindai
  // globalThis.TURBOPACK, panggil aksi kuota dari konteks halaman.
  // Hasil tidak pernah keluar dari JS kecuali nilai token ter-parse
  // lewat bridge (sama seperti jalur POST); diagnostik hanya nama
  // action + tahap + alasan — TIDAK PERNAH menyalin nilai cookie,
  // token, atau isi hasil (payload ini juga tidak membaca penyimpanan
  // web apa pun).
  // ------------------------------------------------------------------
  var INPAGE_TIMEOUT_MS = 10000;
  var INPAGE_DEFAULT_ACTION_ID = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';

  // v1.0.32: jejak ID action yang dicoba (8 hex pertama + hasil) —
  // supaya diagnostik menunjukkan SEMUA kandidat, bukan hanya ID
  // terakhir. Diisi jalur in-page + POST; dibaca inPageDiagText.
  // Asal nilai yang disimpan: 'in-page' / 'post' / 'dom' — dikirim
  // ke bridge sebagai argumen ke-6 onTokenFound (deliverToken).
  var TRIED_IDS = [];
  function noteTriedId(id, result) {
    try {
      var shortId = String(id || '').slice(0, 8) || '?';
      var entry = shortId + '=' + result;
      if (TRIED_IDS.indexOf(entry) === -1) TRIED_IDS.push(entry);
      if (TRIED_IDS.length > 6) TRIED_IDS = TRIED_IDS.slice(-6);
    } catch (e) {}
  }

  function inPageDiagText(stage, names, via, err) {
    var t = 'in-page: ' + stage;
    if (via) t += ' via=' + via;
    if (names && names.length) t += ' | aksi: ' + names.slice(0, 8).join(', ');
    // v1.0.32: jumlah nama action dari pemindaian — 0 pun dilaporkan
    // eksplisit, supaya "pemindaian tidak menemukan apa pun" terlihat
    // (bukti screenshot v1.0.31: reload sudah terjadi tapi ID tetap
    // 40e0249e = pemindaian tidak pernah menemukan action).
    t += ' | pemindaian: ' + ((names && names.length) || 0) + ' nama action';
    if (TRIED_IDS.length) t += ' | dicoba: ' + TRIED_IDS.join(', ');
    // v1.0.31: ID action yang dipakai (8 hex pertama — cukup untuk
    // membedakan ID sebelum/sesudah reload), umur halaman, tag bundle,
    // dan info reload dari Kotlin (window.__museReloadInfo).
    var uid = window.__museUsedActionId || '';
    if (uid) t += ' | id=' + String(uid).slice(0, 8);
    t += ' | umur: ' + pageAgeText();
    var bt = bundleTag();
    if (bt) t += ' | bundle: ' + bt;
    var ri = window.__museReloadInfo || '';
    if (ri) t += ' | ' + String(ri).slice(0, 160);
    if (err) t += ' | ' + String(err).slice(0, 200);
    return t;
  }
  function reportInPageDiag(diagStage, names, via, err) {
    try {
      var txt = inPageDiagText(diagStage, names, via, err);
      window.__museInPageDiag = txt;
      callTokenBridge('onTokenDiagnostic', [txt]);
    } catch (e) {}
    try { stage('inpage_' + diagStage); } catch (e2) {}
  }

  // Cari node langganan dalam hasil pemanggilan in-page — cerminkan
  // pickQuotaNode Windows: hasil callServer/preload adalah objek
  // langganan itu SENDIRI (punya `usage` ber-state), bukan selalu
  // terbungkus `{subscription: ...}` seperti teks RSC (di sanalah
  // findSubscriptionIn lama bekerja).
  function findInPageSubNode(v, depth) {
    if (!v || typeof v !== 'object' || depth > 4) return null;
    if (v.subscription && typeof v.subscription === 'object') return v.subscription;
    var u = v.usage;
    if (u && typeof u === 'object' && (('state' in u) || ('percentUsed' in u) ||
        ('percent_used' in u) || ('quotaStatus' in u) || ('quota_status' in u))) return v;
    if (Array.isArray(v)) {
      for (var i = 0; i < v.length; i++) { var r = findInPageSubNode(v[i], depth + 1); if (r) return r; }
    } else {
      for (var k in v) {
        if (!Object.prototype.hasOwnProperty.call(v, k)) continue;
        var r2 = findInPageSubNode(v[k], depth + 1);
        if (r2) return r2;
      }
    }
    return null;
  }

  // Pindai runtime Turbopack halaman + panggil aksi kuota dari konteks
  // halaman. Resolve: objek token ter-parse (bentuk yang sama dengan
  // parseSubscriptionObject). Reject: Error('inpage_<tahap>').
  function fetchQuotaInPage() {
    return new Promise(function(resolve, reject) {
      var done = false;
      var timer = setTimeout(function() { fail('timeout', [], '', 'melebihi 10 dtk'); }, INPAGE_TIMEOUT_MS);
      function fail(stage, names, via, err) {
        if (done) return; done = true;
        clearTimeout(timer);
        // v1.0.32: bila timeout saat pemanggilan berjalan, catat ID
        // yang sedang dicoba sebagai 'timeout' (jejak, bukan kosong).
        if (stage === 'timeout' && window.__museUsedActionId) noteTriedId(window.__museUsedActionId, 'timeout');
        // v1.0.31: pemanggilan ditolak "not found" = ID action di
        // bundle halaman ini tidak dikenal server — minta Kotlin
        // reload segar (bypass cache) lalu cek ulang otomatis.
        // Kotlin menjaga supaya reload hanya 1x per cek + tidak saat
        // tab sedang aktif.
        if (stage === 'call_failed' && /was not found on the server|failed-to-find-server-action/i.test(err || '')) {
          try { window.__museActionNotFound = true; } catch (e2) {}
          callTokenBridge('onTokenRequestFreshReload', []);
        }
        reportInPageDiag(stage, names || [], via || '', err || '');
        reject(new Error('inpage_' + stage));
      }
      function ok(parsed, names, via) {
        if (done) return; done = true;
        clearTimeout(timer);
        // v1.0.32: nilai ini berasal dari jalur in-page.
        window.__museQuotaOrigin = 'in-page';
        reportInPageDiag('ok', names || [], via || '', '');
        resolve(parsed);
      }
      (async function() {
        try {
          var host = location.hostname || '';
          if (host !== 'muse.ai' && host.slice(-8) !== '.muse.ai') { fail('wrong_host', [], '', host.slice(0, 80)); return; }
          var names = [];
          var actionList = [];
          var subId = null, subModId = null, preloadModId = null;
          function noteName(nm) {
            if (typeof nm !== 'string') return;
            if (nm.length < 4 || nm.length > 80) return;
            if (!/Action$/.test(nm)) return;
            if (names.indexOf(nm) === -1 && names.length < 8) names.push(nm);
          }
          function noteAction(id, nm) {
            noteName(nm);
            if (!id || !nm) return;
            for (var ai = 0; ai < actionList.length; ai++) { if (actionList[ai].id === id) return; }
            actionList.push({ id: id, name: nm });
            if (nm === 'fetchSubscriptionAction' && !subId) subId = id;
          }
          function scanText(txt, prevNum) {
            if (!txt || typeof txt !== 'string') return;
            if (txt.indexOf('createServerReference') === -1 && txt.indexOf('preloadHatchSettingsData') === -1) return;
            var re = /createServerReference\)\("([0-9a-f]{32,64})"[^)]*"([^"]+)"\)/g;
            var m;
            while ((m = re.exec(txt)) !== null) {
              noteAction(m[1], m[2]);
              if (m[2] === 'fetchSubscriptionAction' && typeof prevNum === 'number') subModId = prevNum;
            }
            var idx = 0;
            while (true) {
              var pos = txt.indexOf('createServerReference', idx);
              if (pos === -1) break;
              idx = pos + 1;
              var win = txt.slice(pos, pos + 400);
              var q = /"([^"]{4,80})"/g; var qm;
              while ((qm = q.exec(win)) !== null) {
                var cand = qm[1];
                if (/^[0-9a-f]{32,64}$/.test(cand)) continue;
                noteName(cand);
                if (cand === 'fetchSubscriptionAction' && !subId) {
                  var before = win.slice(0, qm.index);
                  var hm = before.match(/"([0-9a-f]{32,64})"/);
                  if (hm) { subId = hm[1]; noteAction(hm[1], cand); }
                }
              }
            }
            if (txt.indexOf('preloadHatchSettingsData') !== -1) {
              var mp = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
              if (mp) preloadModId = parseInt(mp[1], 10);
            }
          }
          function scanFn(fn, prevNum) {
            var src = '';
            try { src = Function.prototype.toString.call(fn); } catch (e) { return; }
            scanText(src, prevNum);
          }
          function scanChunk(chunk) {
            if (!Array.isArray(chunk)) return;
            for (var i = 0; i < chunk.length; i++) {
              var item = chunk[i];
              if (Array.isArray(item)) { scanChunk(item); continue; }
              if (typeof item === 'function') scanFn(item, (i > 0 && typeof chunk[i - 1] === 'number') ? chunk[i - 1] : null);
            }
          }
          var tp = globalThis.TURBOPACK;
          var tpIsArray = Array.isArray(tp);
          if (tpIsArray) {
            tp.forEach(scanChunk);
            await new Promise(function(res) { setTimeout(res, 1200); });
            tp = globalThis.TURBOPACK;
            tpIsArray = Array.isArray(tp);
          }
          if (!tpIsArray && tp && tp.c && typeof tp.c.values === 'function') {
            try {
              var it = tp.c.values();
              for (var mod of it) {
                if (!mod || !mod.exports) continue;
                var vals = Object.values(mod.exports);
                for (var vi = 0; vi < vals.length; vi++) {
                  if (typeof vals[vi] === 'function') scanFn(vals[vi], null);
                }
              }
            } catch (e) {}
          }
          if (!tp) { fail('no_turbopack', names, '', ''); return; }
          var ctx = null;
          try {
            if (!tpIsArray && tp && typeof tp.push === 'function') {
              tp.push(['__musehub_init__', 999999991, function(c) { window.__musehubTp = c; }]);
              tp.push(['__musehub_run__', { otherChunks: [], runtimeModuleIds: [999999991] }]);
              ctx = window.__musehubTp || null;
            }
          } catch (e) {}
          if (!subId && !subModId && !preloadModId) {
            try {
              var scripts = Array.prototype.slice.call(document.querySelectorAll('script[src*="/_next/static/"]')).slice(0, 24);
              for (var si = 0; si < scripts.length; si++) {
                var srcUrl = scripts[si].src;
                if (!srcUrl) continue;
                try {
                  // v1.0.31: 'reload' (bukan force-cache) — pindai chunk
                  // SEGAR, bukan cache HTTP yang bisa basi berhari-hari.
                  var txt = await rawFetch(srcUrl, { cache: 'reload' }).then(function(r) { return r.text(); });
                  scanText(txt, null);
                  if (subId || preloadModId) break;
                } catch (e) {}
              }
            } catch (e) {}
          }
          var res = null, called = false, callErr = '', via = '';
          function tryCall(fn, arg) {
            return fn(arg).then(function(r) { res = r; called = true; })
              .catch(function(e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); });
          }
          if (ctx && subModId !== null && typeof ctx.i === 'function') {
            try {
              var mod = ctx.i(subModId);
              var fn = mod && (mod.f || mod.default || Object.values(mod).find(function(x) { return typeof x === 'function'; }));
              if (typeof fn === 'function') {
                // v1.0.31: catat ID saat DICOBA — supaya diagnostik
                // gagal pun memuat ID yang dicoba, bukan kosong.
                if (subId) window.__museUsedActionId = subId;
                await tryCall(fn, { includeAgreement: true });
                // v1.0.32: jejak hasil pemanggilan modul.
                if (subId) noteTriedId(subId, called ? 'ok' : 'gagal');
                if (called) { via = 'module'; }
              }
            } catch (e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); }
          }
          if (!called && ctx && preloadModId !== null && typeof ctx.A === 'function') {
            try {
              var preMod = await ctx.A(preloadModId).catch(function() { return null; });
              if (preMod && typeof preMod.preloadHatchSettingsData === 'function') {
                var preRes = await Promise.resolve(preMod.preloadHatchSettingsData()).catch(function() { return null; });
                if (preRes) { res = preRes; called = true; via = 'preload'; }
              }
            } catch (e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); }
          }
          if (!called && ctx && ctx.c && typeof ctx.c.values === 'function') {
            var callServerFn = null;
            try {
              for (var m of ctx.c.values()) {
                if (m && m.exports && typeof m.exports.callServer === 'function') { callServerFn = m.exports.callServer; break; }
              }
            } catch (e) {}
            if (callServerFn) {
              // Urutan: fetchSubscriptionAction dulu, lalu aksi lain
              // yang namanya mengandung subscription/quota/usage —
              // aksi kuota bisa berganti nama (terbukti 0x di bundle).
              var tryIds = [];
              if (subId) tryIds.push(subId);
              for (var ai2 = 0; ai2 < actionList.length; ai2++) {
                var a = actionList[ai2];
                if (tryIds.indexOf(a.id) !== -1) continue;
                if (/subscription|quota|usage/i.test(a.name)) tryIds.push(a.id);
              }
              // v1.0.32: ID default mati (40e0249e, port Windows)
              // JANGAN jadi satu-satunya kandidat tanpa jejak; bila
              // pemindaian tidak menemukan action apa pun, coba
              // default + ID fallback lama v1.0.21 (406cd444) — ID
              // yang terakhir berhasil membaca token (7 Des).
              if (tryIds.length === 0) tryIds.push(INPAGE_DEFAULT_ACTION_ID);
              if (tryIds.indexOf(FALLBACK_SUB_ACTION_ID) === -1) tryIds.push(FALLBACK_SUB_ACTION_ID);
              for (var ti = 0; ti < tryIds.length; ti++) {
                var id = tryIds[ti];
                // v1.0.31: catat ID saat DICOBA (lihat jalur module).
                window.__museUsedActionId = id;
                await tryCall(function(arg) { return callServerFn(id, [arg]); }, { includeAgreement: true });
                if (!called) { noteTriedId(id, 'gagal'); continue; }
                var nodeCheck = null;
                try { nodeCheck = findInPageSubNode(res, 0); } catch (e3) {}
                if (nodeCheck) { noteTriedId(id, 'ok'); via = 'callserver'; break; }
                noteTriedId(id, 'tanpa-data');
                called = false; res = null; callErr = '';
              }
            }
          }
          if (!called) {
            fail(!ctx ? 'no_runtime' : (callErr ? 'call_failed' : (names.length === 0 ? 'no_action' : 'no_call_path')), names, '', callErr);
            return;
          }
          var sub = null;
          try { sub = findInPageSubNode(res, 0); } catch (e) {}
          if (!sub) { fail('no_quota_node', names, via, ''); return; }
          var parsed = parseSubscriptionObject(sub);
          if (!parsed) { fail('no_quota_node', names, via, ''); return; }
          ok(parsed, names, via);
        } catch (e) {
          fail('eval_error', [], '', String((e && (e.message || e)) || e).slice(0, 200));
        }
      })();
    });
  }

  // ------------------------------------------------------------------
  // Jalur cadangan: fetchSubscriptionAction POST (§2.1) — dipakai
  // hanya bila in-page gagal. Server Action ini MATI di server
  // (HTTP 409), jadi jangan jadikan jalur utama lagi.
  // v1.0.32: POST mencoba RANTAI kandidat — ID hasil resolusi
  // runtime dulu, lalu ID fallback lama v1.0.21 (406cd444). Satu ID
  // mati (40e0249e) tidak boleh menghentikan seluruh rantai.
  // ------------------------------------------------------------------
  function postWithId(actionId) {
    // v1.0.32: jejak ID yang dicoba lewat POST (tahap sa_try_*).
    stage('sa_try_' + String(actionId).slice(0, 8));
    var ctrl = null, timer = null;
    var fetchP;
    try {
      if (typeof AbortController !== 'undefined') {
        ctrl = new AbortController();
        timer = setTimeout(function() { try { ctrl.abort(); } catch (e) {} }, SA_TIMEOUT_MS);
      }
      fetchP = rawFetch('/', {
        method: 'POST',
        credentials: 'include',
        headers: {
          'Accept': 'text/x-component',
          'Content-Type': 'text/plain;charset=UTF-8',
          'Next-Action': actionId
        },
        body: JSON.stringify([{ includeAgreement: false }]),
        signal: ctrl ? ctrl.signal : undefined
      });
    } catch (e) {
      fetchP = Promise.reject(e);
    }
    var timeoutP = new Promise(function(_, rej) {
      setTimeout(function() { rej(new Error('sa_timeout')); }, SA_TIMEOUT_MS);
    });
    return Promise.race([fetchP, timeoutP]).then(function(res) {
      if (timer) clearTimeout(timer);
      if (!res || !res.ok) {
        noteTriedId(actionId, 'post-gagal');
        stage('sa_http_' + (res ? res.status : 0));
        throw new Error('sa_http');
      }
      return res.text();
    }).then(function(text) {
      var sub = parseRscText(text);
      if (!sub) { noteTriedId(actionId, 'post-tanpa-data'); stage('sa_no_subscription'); throw new Error('sa_no_subscription'); }
      var parsed = parseSubscriptionObject(sub);
      if (!parsed) { noteTriedId(actionId, 'post-tanpa-data'); stage('sa_no_subscription'); throw new Error('sa_no_subscription'); }
      // v1.0.32: nilai ini berasal dari jalur POST.
      window.__museQuotaOrigin = 'post';
      noteTriedId(actionId, 'post-ok');
      stage('sa_ok');
      return parsed;
    }).catch(function(err) {
      if (timer) clearTimeout(timer);
      if (err && err.message === 'sa_timeout') stage('sa_timeout');
      else if (err && err.name === 'AbortError') stage('sa_timeout');
      else if (err && err.message && err.message.indexOf('sa_') !== 0) stage('sa_fetch_error');
      throw err;
    });
  }
  function fetchQuotaPost() {
    return resolveSubscriptionActionId().then(function(actionId) {
      var ids = [];
      if (actionId) ids.push(actionId);
      if (ids.indexOf(FALLBACK_SUB_ACTION_ID) === -1) ids.push(FALLBACK_SUB_ACTION_ID);
      var chain = Promise.reject(new Error('sa_no_id'));
      ids.forEach(function(id) {
        chain = chain.catch(function() { return postWithId(id); });
      });
      return chain;
    });
  }

  // Orkestrator (v1.0.30): in-page dulu (POST mati di server, 409),
  // gagal -> POST lama, gagal -> DOM (di pemanggil). Dua panggilan
  // bersamaan (auto-sync + "Cek token" manual) berbagi satu promise.
  function fetchQuota() {
    if (window.__museQuotaFetching && window.__museQuotaPromise) return window.__museQuotaPromise;
    window.__museQuotaFetching = true;
    // v1.0.32: cek baru dimulai — Kotlin mereset jejak diagnostik
    // (kecuali retry sesudah reload segar, yang satu cek logis).
    callTokenBridge('onTokenCheckStarted', []);
    var p;
    if (window.__museSkipSaCheck) {
      // v1.0.33: halaman /settings sesudah navigasi Kotlin — Server
      // Action sudah terbukti mati untuk kedua ID (409), jangan buang
      // 10 dtk timeout in-page + rantai POST; langsung ke DOM
      // (pemanggil menangkap reject ini lalu startDomCheck).
      stage('sa_skipped_settings');
      p = Promise.reject(new Error('sa_skipped'));
    } else {
      p = fetchQuotaInPage().catch(function() { return fetchQuotaPost(); });
    }
    window.__museQuotaPromise = p.then(function(v) {
      window.__museQuotaFetching = false;
      return v;
    }, function(e) {
      window.__museQuotaFetching = false;
      throw e;
    });
    return window.__museQuotaPromise;
  }

  function isUsageDialogOpen() {
    try {
      var els = document.querySelectorAll('h1,h2,h3,[role="dialog"],[role="heading"]');
      for (var i = 0; i < els.length; i++) {
        var t = (els[i].innerText || els[i].textContent || '').trim().toLowerCase();
        if (t === 'usage' || t.indexOf('usage') === 0) {
          var r = els[i].getBoundingClientRect ? els[i].getBoundingClientRect() : null;
          if (!r || (r.width > 0 && r.height > 0)) return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function deliverToken(parsed, isUsagePage, origin) {
    // Kalau SA berhasil SETELAH mesin DOM mendahului: hentikan mesin DOM
    // + tutup menu yang sempat terbuka (§2.1).
    if (window.__museDomRunning) { stopDomCheck(); dismissUi(); }
    // v1.0.32: asal nilai (in-page / post / dom) dikirim ke bridge
    // sebagai argumen ke-6 — dialog diagnostik menampilkan sumbernya.
    var org = origin || window.__museQuotaOrigin || '';
    callTokenBridge('onTokenFound', [
      parsed.remainingPct, parsed.resetText || '',
      parsed.additionalText || '', !!isUsagePage, parsed.plan || '', org
    ]);
    callTokenBridge('onTokenCheckSucceeded', []);
  }

  // ------------------------------------------------------------------
  // Jalur cadangan: DOM 4 fase (§2.4) — HANYA bila SA gagal.
  // Paling rapuh terhadap perubahan DOM muse.ai; jangka panjang
  // diganti protokol native. Total terburuk ~29 dtk, masih di dalam
  // watchdog Kotlin 45 dtk.
  // ------------------------------------------------------------------
  var domTimer = null, domDeadline = 0, domPhase = -1;

  function clearDomTimer() {
    if (domTimer) { clearInterval(domTimer); domTimer = null; }
  }
  function stopDomCheck() {
    window.__museDomRunning = false;
    clearDomTimer();
    domPhase = -1;
  }
  function dismissUi() {
    try {
      var opts = { key: 'Escape', bubbles: true, cancelable: true };
      document.dispatchEvent(new KeyboardEvent('keydown', opts));
      document.dispatchEvent(new KeyboardEvent('keyup', opts));
      document.dispatchEvent(new KeyboardEvent('keydown', opts));
      document.dispatchEvent(new KeyboardEvent('keyup', opts));
    } catch (e) {}
  }
  // Satu klik dua cara: el.click() dulu, kalau error kirim event mouse
  // sintetis di titik tengah elemen (WebView Android tidak punya CDP).
  function press(el) {
    try { el.click(); return true; } catch (e) {}
    try {
      var r = el.getBoundingClientRect();
      var x = r.left + r.width / 2, y = r.top + r.height / 2;
      var opts = { bubbles: true, cancelable: true, clientX: x, clientY: y };
      el.dispatchEvent(new MouseEvent('mousedown', opts));
      el.dispatchEvent(new MouseEvent('mouseup', opts));
      el.dispatchEvent(new MouseEvent('click', opts));
      return true;
    } catch (e2) { return false; }
  }
  function findByText(tags, texts) {
    var els = qAll(tags);
    for (var i = 0; i < els.length; i++) {
      var t = (els[i].innerText || els[i].textContent || '').trim();
      for (var j = 0; j < texts.length; j++) {
        if (t.toLowerCase() === texts[j].toLowerCase()) {
          try {
            var r = els[i].getBoundingClientRect();
            if (r.width > 0 && r.height > 0) return els[i];
          } catch (e) { return els[i]; }
        }
      }
    }
    return null;
  }
  function parseUsageDialogText() {
    try {
      var dlg = null;
      var heads = qAll('[role="dialog"], h1, h2, h3');
      for (var i = 0; i < heads.length; i++) {
        var ht = (heads[i].innerText || heads[i].textContent || '').trim().toLowerCase();
        if (ht === 'usage' || ht.indexOf('usage') === 0) { dlg = heads[i]; break; }
      }
      var scope = dlg;
      if (!scope) return null;
      while (scope && scope !== document.body) {
        var txt = scope.innerText || scope.textContent || '';
        if (/used/i.test(txt) && /\d+\s*%/.test(txt)) break;
        scope = scope.parentElement;
      }
      var text = (scope && (scope.innerText || scope.textContent)) || '';
      var used = text.match(/(\d+(?:\.\d+)?)\s*%\s*used/i);
      if (!used) return null;
      var usedPct = Math.round(parseFloat(used[1]));
      if (usedPct < 0 || usedPct > 100) return null;
      var reset = text.match(/resets?\s+on\s+([^\n\r]{1,80})/i);
      return {
        remainingPct: 100 - usedPct,
        resetText: reset ? ('Reset ' + reset[1].trim()) : '',
        plan: '', additionalText: '', extraUsedPct: null, unlimited: false
      };
    } catch (e) { return null; }
  }
  // v1.0.31: baca angka kuota dari teks halaman pengaturan (tanpa
  // klik). Ketat: butuh kata 'usage' + 'token' + pola 'X% used' dalam
  // satu jendela teks — tanpa itu kembalikan null (belum terbaca),
  // BUKAN angka tebakan. Urutan "% used" pertama dianggap pemakaian
  // mingguan (sama seperti parseUsageDialogText), yang kedua label
  // tambahan. Diekspos ke window hanya untuk test mock.
  function parseSettingsQuotaText(text) {
    if (!text || typeof text !== 'string') return null;
    var low = text.toLowerCase();
    var uIdx = low.indexOf('usage');
    if (uIdx === -1) uIdx = low.indexOf('penggunaan');
    if (uIdx === -1) return null;
    var win = text.slice(Math.max(0, uIdx - 100), uIdx + 800);
    if (!/token/i.test(win)) return null;
    var used = win.match(/(\d+(?:\.\d+)?)\s*%\s*used/i);
    if (!used) return null;
    var usedPct = Math.round(parseFloat(used[1]));
    if (usedPct < 0 || usedPct > 100) return null;
    var reset = win.match(/resets?\s+on\s+([^\n\r]{1,80})/i);
    var additionalText = '';
    var addPct = null;
    var afterFirst = win.slice(win.indexOf(used[0]) + used[0].length);
    var used2 = afterFirst.match(/(\d+(?:\.\d+)?)\s*%\s*used/i);
    if (used2) {
      var segEnd = afterFirst.indexOf(used2[0]) + used2[0].length;
      var leftM = afterFirst.slice(segEnd).match(/^\s*\(([^)]{1,60}tokens?[^)]*)\)/i);
      additionalText = used2[0] + (leftM ? ' (' + leftM[1] + ')' : '');
      addPct = pctFromLabel(additionalText);
    }
    return {
      remainingPct: 100 - usedPct,
      resetText: reset ? ('Reset ' + reset[1].trim()) : '',
      plan: '', additionalText: additionalText, extraUsedPct: addPct, unlimited: false
    };
  }
  window.__museParseSettingsQuotaText = parseSettingsQuotaText;

  // v1.0.33: satu pintu pindai teks halaman — dialog Usage, lalu teks
  // halaman pengaturan (pola ketat). Dipakai startDomCheck, tick fase
  // 0, dan pindaian terakhir tiap fase — supaya ketiga tempat itu
  // konsisten dan tidak ada yang tertinggal.
  function scanPageForQuota() {
    try {
      var direct = parseUsageDialogText();
      if (direct) return direct;
      var bodyTxt = (document.body && (document.body.innerText || document.body.textContent)) || '';
      return parseSettingsQuotaText(bodyTxt);
    } catch (e) { return null; }
  }

  // v1.0.33: diagnosis fase DOM 0 yang sebenarnya — dilaporkan ke
  // jejak (bukan ditebak): segmen pertama URL + judul halaman +
  // hitungan tiap selector entry (total/terlihat) + tombol + nav +
  // dialog + panjang body. Hanya nama selector + angka — TIDAK PERNAH
  // menyalin teks halaman, cookie, atau token.
  function countSel(sel) {
    var all = qAll(sel), vis = 0;
    for (var i = 0; i < all.length; i++) {
      try {
        var r = all[i].getBoundingClientRect();
        if (r.width > 0 && r.height > 0) vis++;
      } catch (e) {}
    }
    return all.length + '/' + vis;
  }
  function domPhase0Probe() {
    var parts = [];
    try {
      var seg = '';
      try { seg = (location.pathname || '/').split('/')[1] || ''; } catch (e2) {}
      parts.push('url=' + (location.hostname || '?') + '/' + seg);
    } catch (e) { parts.push('url=?'); }
    try { parts.push('title=' + String(document.title || '').slice(0, 60)); } catch (e) {}
    parts.push('dock-more=' + countSel('[data-testid="hatch-dock-more"]'));
    parts.push('settings-btn=' + countSel('button[aria-label="Settings"], button[aria-label="設定"], button[aria-label="设置"]'));
    parts.push('dock*=' + countSel('[data-testid*="dock"]'));
    parts.push('more*=' + countSel('[data-testid*="more"]'));
    parts.push('profile*=' + countSel('[data-testid*="profile"]'));
    parts.push('settings-link=' + countSel('a[href*="/settings"], a[href*="settings"]'));
    parts.push('buttons=' + countSel('button'));
    parts.push('nav=' + countSel('nav, aside, [role="navigation"]'));
    parts.push('dialog=' + countSel('[role="dialog"]'));
    var bodyLen = 0;
    try { bodyLen = ((document.body && (document.body.innerText || document.body.textContent)) || '').length; } catch (e) {}
    parts.push('body=' + bodyLen + 'kar');
    return 'dom0: ' + parts.join(' | ');
  }
  // v1.0.33: probe ringkas fase 1–3 saat deadline — apa yang dicari
  // vs apa yang ditemukan (menu terbuka? tab ada? dialog ada?).
  function domPhaseProbe(phase) {
    if (phase === 1) return 'dom1: menu=' + qAll('[role="menu"], [role="menuitem"]').length + ' | buttons=' + qAll('button').length;
    if (phase === 2) return 'dom2: tab=' + qAll('[role="tab"]').length + ' | buttons=' + qAll('button').length;
    var dlg = qAll('[role="dialog"]').length;
    var hasUsage = false;
    try { hasUsage = /usage/i.test((document.body && (document.body.innerText || document.body.textContent)) || ''); } catch (e) {}
    return 'dom3: dialog=' + dlg + ' | usage-teks=' + (hasUsage ? 'ya' : 'tidak');
  }
  function reportDomDiag(text) {
    try { callTokenBridge('onTokenDiagnostic', [text]); } catch (e) {}
  }

  function domPhaseTick(phase) {
    if (phase === 0) {
      // v1.0.33: teks kuota bisa muncul belakangan (halaman /settings
      // masih hydrate sesudah navigasi Kotlin) — pindai ulang tiap
      // tick sebelum mengklik apa pun.
      var tickParsed = scanPageForQuota();
      if (tickParsed) {
        stopDomCheck();
        stage('dom_ok');
        deliverToken(tickParsed, true, 'dom');
        return true;
      }
      // Fase 0: cari + klik pintu masuk Settings (8 dtk).
      var cands = [];
      var dockMore = document.querySelector('[data-testid="hatch-dock-more"]');
      if (dockMore) cands.push(dockMore);
      cands = cands.concat(qAll('button[aria-label="Settings"], button[aria-label="設定"], button[aria-label="设置"]'));
      cands = cands.concat(qAll('[data-testid*="dock"] [data-testid*="more"], [data-testid*="more"]'));
      var bottomBtns = qAll('button').filter(function(b) {
        try {
          var r = b.getBoundingClientRect();
          return r.bottom > window.innerHeight - 120 && r.width > 0;
        } catch (e) { return false; }
      });
      bottomBtns.sort(function(a, b) {
        return b.getBoundingClientRect().left - a.getBoundingClientRect().left;
      });
      if (bottomBtns.length) cands.push(bottomBtns[0]);
      cands = cands.concat(qAll('[data-testid*="profile"], [aria-label*="rofil"], [aria-label*="Profile"]'));
      // v1.0.33: tautan langsung ke /settings bila ada di halaman
      // (sidebar/link) + testid setting apa pun.
      cands = cands.concat(qAll('a[href*="/settings"], [data-testid*="setting"]'));
      var el = firstVisible(cands);
      if (el && press(el)) { runDomPhase(1); return false; }
      return false;
    }
    if (phase === 1) {
      // Fase 1: cari + klik item Settings di menu (6 dtk).
      var item = findByText('button, [role="menuitem"], a, li', ['Settings', '設定', '设置']);
      if (item && press(item)) { runDomPhase(2); return false; }
      return false;
    }
    if (phase === 2) {
      // Fase 2: cari + klik tab General/Umum (5 dtk).
      var tab = findByText('button, [role="tab"], a', ['General', 'Umum', '一般']);
      if (tab && press(tab)) { runDomPhase(3); return false; }
      return false;
    }
    // Fase 3: tunggu dialog Usage terbaca (10 dtk).
    var parsed = parseUsageDialogText();
    if (!parsed) {
      // v1.0.31: angka bisa tampil langsung di halaman pengaturan
      // (tanpa dialog) — pindai teks halaman dengan pola ketat.
      try {
        var bodyTxt = (document.body && (document.body.innerText || document.body.textContent)) || '';
        parsed = parseSettingsQuotaText(bodyTxt);
        if (parsed) stage('dom_settings_text');
      } catch (e) {}
    }
    if (parsed) {
      stopDomCheck();
      // v1.0.32: tahap DOM berhasil + asal nilai 'dom'.
      stage('dom_ok');
      deliverToken(parsed, true, 'dom');
      return true;
    }
    return false;
  }
  function runDomPhase(phase) {
    clearDomTimer();
    domPhase = phase;
    var timeouts = [8000, 6000, 5000, 10000];
    domDeadline = Date.now() + timeouts[phase];
    stage('dom_phase_' + phase);
    domTimer = setInterval(function() {
      if (!window.__museDomRunning) { clearDomTimer(); return; }
      var before = domPhase;
      var done = false;
      try { done = domPhaseTick(phase); } catch (e) { done = false; }
      if (domPhase !== before) return; // sudah pindah fase; timer baru jalan
      if (done) { clearDomTimer(); return; }
      if (Date.now() >= domDeadline) {
        clearDomTimer();
        // v1.0.32: satu pindaian terakhir sebelum menyerah — halaman
        // mungkin sudah menampilkan angka (mis. menu terbuka sendiri
        // atau user sedang di halaman pengaturan).
        var lastTry = null;
        try { lastTry = scanPageForQuota(); } catch (e) {}
        if (lastTry) {
          window.__museQuotaOrigin = 'dom';
          stage('dom_ok');
          deliverToken(lastTry, true, 'dom');
          return;
        }
        // v1.0.33: laporkan diagnosis fase yang gagal ke jejak —
        // JANGAN menebak kenapa entry/menu/dialog hilang.
        if (phase === 0) {
          reportDomDiag(domPhase0Probe());
          stage('dom_entry_missing');
        } else if (phase === 1 || phase === 2) {
          reportDomDiag(domPhaseProbe(phase));
          stage('dom_menu_closed');
        } else {
          reportDomDiag(domPhaseProbe(phase));
          stage('dom_dialog_no_data');
        }
        window.__museDomRunning = false;
      }
    }, 400);
  }
  function startDomCheck() {
    if (window.__museDomRunning) return;
    // v1.0.32: angka bisa SUDAH tampil di halaman ini (dialog Usage
    // terbuka / user sedang di halaman pengaturan) — pindai dulu
    // sebelum mengklik apa pun. Ini satu-satunya jalur yang TIDAK
    // bergantung pada Server Action sama sekali.
    try {
      var direct = scanPageForQuota();
      if (direct) {
        window.__museQuotaOrigin = 'dom';
        stage('dom_ok');
        deliverToken(direct, true, 'dom');
        return;
      }
    } catch (e) {}
    window.__museDomRunning = true;
    runDomPhase(0);
  }

  // ------------------------------------------------------------------
  // Entry point: in-page dulu, gagal -> POST, gagal -> DOM (§2.4)
  // ------------------------------------------------------------------
  window.__museRequestTokenCheck = function() {
    fetchQuota().then(function(parsed) {
      deliverToken(parsed, isUsageDialogOpen());
    }).catch(function() {
      callTokenBridge('onTokenDomFallback', []);
      startDomCheck();
    });
  };

  // Auto-sync senyap: sekali per halaman, sesudah halaman tenang
  // (§2.1). v1.0.35 (bug 3): ditunda 1,5 dtk → 4 dtk supaya tidak
  // berebut CPU/jaringan dengan hidrasi SPA saat masuk akun, dan
  // dilewati bila token baru saja dicek (gate `shouldAutoSync` di
  // bridge — bila bridge tidak menyediakan, gate dilewati dan cek
  // jalan seperti biasa).
  function scheduleInitialSync() {
    if (window.__museInitialSyncScheduled) return;
    window.__museInitialSyncScheduled = true;
    setTimeout(function() {
      try {
        var b = window.MuseTokenBridge;
        if (b && typeof b.shouldAutoSync === 'function' && !b.shouldAutoSync()) return;
      } catch (e) {}
      fetchQuota().then(function(parsed) {
        deliverToken(parsed, isUsageDialogOpen());
      }).catch(function() {
        // Senyap: DOM fallback hanya lewat cek manual ("Cek token").
      });
    }, 4000);
  }

  // ------------------------------------------------------------------
  // Deteksi nama akun (§2.5) + avatar (§7.2)
  // ------------------------------------------------------------------
  var lastDetectedName = '';
  function parseIdentityTitle(title) {
    if (!title) return '';
    var m = title.match(/Chat\s*[—\-]\s*(.+)$/i);
    return m ? m[1].trim() : '';
  }
  function detectIdentity() {
    var name = parseIdentityTitle(document.title);
    if (!name) {
      try {
        var els = qAll('[data-testid*="identity"], [class*="identity"]');
        for (var i = 0; i < els.length; i++) {
          var t = (els[i].innerText || '').trim();
          if (t) { name = t; break; }
        }
      } catch (e) {}
    }
    if (name && name !== lastDetectedName) {
      lastDetectedName = name;
      callAccountBridge('onDetectedName', [name]);
    }
    return name;
  }
  // v1.0.35 (bug 6): deteksi email sesi live dari halaman /settings.
  // Hanya di /settings (halaman akun menampilkan email yang login)
  // dan hanya dari baris yang mengandung kata "email" — supaya alamat
  // lain (mis. support) tidak tertangkap. Email harus stabil di 2
  // pindai berurutan sebelum dilaporkan ke bridge.
  var lastSettingsEmail = '';
  var lastSettingsEmailConfirmed = false;
  var lastEmailScanAt = 0;
  function findSettingsEmail(text) {
    var lines = String(text || '').split('\n');
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (!/email/i.test(line)) continue;
      var m = line.match(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/);
      if (m) return m[0];
    }
    return '';
  }
  function detectEmail() {
    try {
      if (!location.pathname || location.pathname.indexOf('/settings') !== 0) return;
      var now = Date.now();
      if (now - lastEmailScanAt < 5000) return;
      lastEmailScanAt = now;
      var text = (document.body && document.body.innerText) || '';
      var email = findSettingsEmail(text);
      if (!email) return;
      if (email === lastSettingsEmail) {
        if (!lastSettingsEmailConfirmed) {
          lastSettingsEmailConfirmed = true;
          callAccountBridge('onDetectedEmail', [email, 'settings']);
        }
      } else {
        lastSettingsEmail = email;
        lastSettingsEmailConfirmed = false;
      }
    } catch (e) {}
  }
  // Observer langsung di elemen <title> (title ada di <head>;
  // observer body TIDAK melihat perubahannya — BUG 8 v0.35).
  try {
    var titleEl = document.querySelector('title');
    if (titleEl && typeof MutationObserver !== 'undefined') {
      new MutationObserver(function() { detectIdentity(); }).observe(
        titleEl, { childList: true, characterData: true, subtree: true });
    }
  } catch (e) {}

  var lastAvatarUrl = '';
  var lastAvatarScore = 0;
  var lastAvatarScanAt = 0;
  function avatarScore(el, src) {
    var s = 0;
    if (/googleusercontent|lh3\./i.test(src)) s += 5;
    var alt = (el.getAttribute && (el.getAttribute('alt') || '')) || '';
    if (/avatar|profil|profile/i.test(alt)) s += 3;
    try { if (el.closest && el.closest('[data-testid*="avatar"]')) s += 2; } catch (e) {}
    try { if (el.closest && el.closest('[class*="avatar"]')) s += 2; } catch (e) {}
    try { if (el.closest && el.closest('header, nav')) s += 1; } catch (e) {}
    return s;
  }
  function detectAvatar() {
    var now = Date.now();
    if (now - lastAvatarScanAt < 5000) return; // pindai max 1x/5 dtk (v1.0.35, bug 3 — dulu 1x/2 dtk)
    lastAvatarScanAt = now;
    var best = null, bestScore = 0;
    function consider(src, el) {
      if (!src || src.indexOf('data:') === 0) return;
      var sc = avatarScore(el, src);
      // Kandidat harus skor >= 3; skor LEBIH TINGGI boleh menggantikan
      // yang sudah dikirim (BUG 10 v0.35).
      if (sc >= 3 && sc > bestScore) { bestScore = sc; best = src; }
    }
    try {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        var img = imgs[i];
        var r = img.getBoundingClientRect();
        if (r.width < 16 || r.width > 200 || r.height < 16 || r.height > 200) continue;
        consider(img.currentSrc || img.src, img);
        var srcset = img.getAttribute('srcset') || '';
        if (srcset) {
          var first = srcset.split(',')[0].trim().split(' ')[0];
          consider(first, img);
        }
      }
      var bgEls = qAll('[style*="background-image"]');
      for (var j = 0; j < bgEls.length; j++) {
        var st = bgEls[j].style.backgroundImage || '';
        var m = st.match(/url\(["']?(.*?)["']?\)/);
        if (m) consider(m[1], bgEls[j]);
      }
    } catch (e) {}
    if (best && (best !== lastAvatarUrl || bestScore > lastAvatarScore)) {
      lastAvatarUrl = best;
      lastAvatarScore = bestScore;
      callAccountBridge('onAvatarFound', [best]);
    }
  }

  // Cek berkala (BUG 8 v0.35) + sekali sesudah halaman tenang 2,5 dtk.
  // v1.0.35 (bug 3): 400 ms → 1500 ms — perubahan judul sudah
  // ditangkap MutationObserver secara instan; interval hanya cadangan.
  setInterval(function() { detectIdentity(); detectAvatar(); detectEmail(); }, 1500);
  setTimeout(function() { detectIdentity(); detectAvatar(); detectEmail(); }, 2500);

  scheduleInitialSync();
  detectIdentity();
  detectAvatar();
  detectEmail();
})();
"""
}
