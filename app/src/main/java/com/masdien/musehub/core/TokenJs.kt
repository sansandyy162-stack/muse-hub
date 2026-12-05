package com.masdien.musehub.core

/**
 * TOKEN_JS — baca token Muse dari dalam WebView akun yang sedang login.
 *
 * Dipanen dari Circle-Muse v0.28–v0.36 (audit-harvest.md §2, §7.2).
 * Jalur utama: Server Action `fetchSubscriptionAction` (POST `/` +
 * header `Next-Action`) — TIDAK perlu membuka menu Settings.
 * Jalur cadangan: DOM 4 fase, hanya bila Server Action gagal.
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
 *   isUsagePage, planName)` / `.onTokenStage(stage)` /
 *   `.onTokenCheckSucceeded()` / `.onTokenDomFallback()` (TokenBridge).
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
        return rawFetch(s.src, { cache: 'force-cache' }).then(function(r) {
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
  // Jalur utama: fetchSubscriptionAction (§2.1)
  // ------------------------------------------------------------------
  function fetchQuotaDirect(isManual) {
    if (window.__museQuotaFetching && window.__museQuotaPromise) return window.__museQuotaPromise;
    window.__museQuotaFetching = true;
    var p = resolveSubscriptionActionId().then(function(actionId) {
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
          stage('sa_http_' + (res ? res.status : 0));
          throw new Error('sa_http');
        }
        return res.text();
      }).then(function(text) {
        var sub = parseRscText(text);
        if (!sub) { stage('sa_no_subscription'); throw new Error('sa_no_subscription'); }
        var parsed = parseSubscriptionObject(sub);
        if (!parsed) { stage('sa_no_subscription'); throw new Error('sa_no_subscription'); }
        stage('sa_ok');
        return parsed;
      }).catch(function(err) {
        if (timer) clearTimeout(timer);
        if (err && err.message === 'sa_timeout') stage('sa_timeout');
        else if (err && err.name === 'AbortError') stage('sa_timeout');
        else if (err && err.message && err.message.indexOf('sa_') !== 0) stage('sa_fetch_error');
        throw err;
      });
    });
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

  function deliverToken(parsed, isUsagePage) {
    // Kalau SA berhasil SETELAH mesin DOM mendahului: hentikan mesin DOM
    // + tutup menu yang sempat terbuka (§2.1).
    if (window.__museDomRunning) { stopDomCheck(); dismissUi(); }
    callTokenBridge('onTokenFound', [
      parsed.remainingPct, parsed.resetText || '',
      parsed.additionalText || '', !!isUsagePage, parsed.plan || ''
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
  function domPhaseTick(phase) {
    if (phase === 0) {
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
    if (parsed) {
      stopDomCheck();
      deliverToken(parsed, true);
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
        if (phase === 0) stage('dom_entry_missing');
        else if (phase === 1 || phase === 2) stage('dom_menu_closed');
        else stage('dom_dialog_no_data');
        window.__museDomRunning = false;
      }
    }, 400);
  }
  function startDomCheck() {
    if (window.__museDomRunning) return;
    window.__museDomRunning = true;
    runDomPhase(0);
  }

  // ------------------------------------------------------------------
  // Entry point: SA dulu, gagal -> DOM (§2.4)
  // ------------------------------------------------------------------
  window.__museRequestTokenCheck = function() {
    fetchQuotaDirect(true).then(function(parsed) {
      deliverToken(parsed, isUsageDialogOpen());
    }).catch(function() {
      callTokenBridge('onTokenDomFallback', []);
      startDomCheck();
    });
  };

  // Auto-sync senyap: sekali per halaman, ~1,5 dtk setelah load (§2.1).
  function scheduleInitialSync() {
    if (window.__museInitialSyncScheduled) return;
    window.__museInitialSyncScheduled = true;
    setTimeout(function() {
      fetchQuotaDirect(false).then(function(parsed) {
        deliverToken(parsed, isUsageDialogOpen());
      }).catch(function() {
        // Senyap: DOM fallback hanya lewat cek manual ("Cek token").
      });
    }, 1500);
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
    if (now - lastAvatarScanAt < 2000) return; // pindai max 1x/2 dtk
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

  // Cek berkala 400 ms (BUG 8 v0.35) + sekali sesudah halaman tenang 2,5 dtk.
  setInterval(function() { detectIdentity(); detectAvatar(); }, 400);
  setTimeout(function() { detectIdentity(); detectAvatar(); }, 2500);

  scheduleInitialSync();
  detectIdentity();
  detectAvatar();
})();
"""
}
