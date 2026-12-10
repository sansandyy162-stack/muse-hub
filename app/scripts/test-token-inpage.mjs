// Test mock Turbopack untuk payload in-page TokenJs (v1.0.30).
//
// Mengekstrak TOKEN_JS dari TokenJs.kt lalu menjalankannya di vm Node
// dengan WebView + Turbopack tiruan. BUKAN pengganti tes live di HP:
// membuktikan logika JS (pindai -> panggil -> parse -> bridge).
// Dijalankan CI (build-apk.yml) sebelum unit test.
//
// Skenario:
//  1. TURBOPACK bentuk objek + callServer fetchSubscriptionAction
//     -> onTokenFound(58, ..., '1% used (29B tokens left)', ..., 'Plus')
//  2. TURBOPACK bentuk array (ganti jadi objek sesudah 500 ms)
//     -> token terbaca juga (jalur re-read + callServer)
//  3. Aksi kuota berganti nama (fetchUserSubscriptionAction, ID lain)
//     -> tetap terbaca lewat callServer dengan ID itu
//  5. Bundle basi: in-page call ditolak "not found" -> JS minta reload
//     segar (onTokenRequestFreshReload) + flag __museActionNotFound;
//     sesudah reload (sandbox segar, ID baru) token terbaca dengan ID baru.
//  6. Fallback DOM halaman pengaturan: parseSettingsQuotaText membaca
//     angka dari teks settings (positif) dan menolak teks tanpa konteks
//     usage/token atau tanpa pola "% used" (negatif, tanpa angka palsu).
//  7. Diagnostik memuat umur halaman + tag bundle.
//  8. (v1.0.32) Pemindaian 0 nama action: callServer coba default
//     40e0249e (ditolak "not found") lalu ID fallback lama 406cd444
//     (berhasil) -> token terbaca, asal 'in-page', diagnostik memuat
//     "pemindaian: 0 nama action" + "dicoba: 40e0249e=gagal, 406cd444=ok".
//  9. (v1.0.32) Rantai POST: in-page gagal -> POST ID resolusi
//     40e0249e kena 409 -> POST ID fallback 406cd444 berhasil (RSC)
//     -> token terbaca, asal 'post', tahap sa_try_* tercatat.
// 10. (v1.0.32) DOM sesudah timeout in-page: in-page timeout 10 dtk
//     -> POST 409 -> DOM fallback; teks settings muncul belakangan
//     di body -> pindaian terakhir fase 0 membaca angka, asal 'dom'.
// 11. (v1.0.33) Diagnosis fase DOM 0: tidak ada entry Settings di
//     halaman -> jejak memuat baris "dom0:" (url + title + hitungan
//     tiap selector + body), tahap dom_entry_missing, token TIDAK
//     terbaca (tanpa angka palsu).
// 12. (v1.0.33) Halaman /settings sesudah navigasi Kotlin (flag
//     __museSkipSaCheck): SA dilewati (tahap sa_skipped_settings,
//     tanpa diag in-page, tanpa sa_try_*) -> DOM membaca teks
//     settings langsung, asal 'dom'.
// 13. (v1.0.33) Tick fase 0 memindai ulang teks: teks settings muncul
//     belakangan (hydrate) -> tick fase 0 membacanya sebelum deadline
//     8 dtk, tanpa dom_entry_missing.
import fs from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const KT = path.join(ROOT, 'app/src/main/java/com/masdien/musehub/core/TokenJs.kt');
const src = fs.readFileSync(KT, 'utf8');
const m = src.match(/const val TOKEN_JS: String = """([\s\S]*?)"""/);
if (!m) { console.error('FAIL: TOKEN_JS tidak ditemukan di TokenJs.kt'); process.exit(1); }
const TOKEN_JS = m[1];

let failures = 0;
function check(name, cond, extra = '') {
  if (cond) console.log(`ok: ${name}`);
  else { console.error(`FAIL: ${name} ${extra}`); failures++; }
}

// --- checks statis: marker + larangan ---
for (const s of ['fetchQuotaInPage', 'globalThis.TURBOPACK', 'createServerReference',
  'preloadHatchSettingsData', 'callServer', 'fetchSubscriptionAction',
  'onTokenDiagnostic', '__museInPageDiag', '__musehubTp', 'fetchQuotaPost',
  'onTokenRequestFreshReload', 'parseSettingsQuotaText', '__museParseSettingsQuotaText',
  '__museReloadInfo', 'pageAgeText', 'bundleTag',
  'FALLBACK_SUB_ACTION_ID', 'noteTriedId', 'postWithId', 'dom_ok',
  '__museQuotaOrigin', 'onTokenCheckStarted', '__museSkipSaCheck',
  'sa_skipped_settings', 'domPhase0Probe', 'dom0: ', 'scanPageForQuota',
  'a[href*="/settings"]']) {
  check(`payload memuat ${s}`, TOKEN_JS.includes(s));
}
for (const s of ['localStorage', 'sessionStorage', 'document.cookie']) {
  check(`payload tidak memuat ${s}`, !TOKEN_JS.includes(s));
}
check("resolusi ID memakai cache 'reload' (bukan force-cache)",
  TOKEN_JS.includes("cache: 'reload'") && !TOKEN_JS.includes("cache: 'force-cache'"));
check('orkestrator in-page dulu lalu POST',
  TOKEN_JS.includes('fetchQuotaInPage().catch(function() { return fetchQuotaPost(); })'));
check('tidak ada pemanggil fetchQuotaDirect tersisa', !TOKEN_JS.includes('fetchQuotaDirect('));

const SUB = {
  subscriptionType: 'PAID',
  tier: { name: 'Plus' },
  usage: { state: 'ACTIVE', percentUsed: 42.4, quotaStatus: 'NORMAL', resetsAt: 1790000000 },
  usageRowLabel: 'Plus',
  usageRowValueLabel: '42% used',
  topupRowValueLabel: '1% used (29B tokens left)',
};

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(cond, timeoutMs = 6000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (cond()) return true;
    await sleep(100);
  }
  return cond();
}

function makeSandbox({ turbopack, fetchImpl }) {
  const calls = {
    onTokenFound: [], onTokenStage: [], onTokenCheckSucceeded: [],
    onTokenDomFallback: [], onTokenDiagnostic: [], onTokenRequestFreshReload: [],
    onTokenCheckStarted: [],
  };
  const sandbox = {
    console,
    location: { hostname: 'muse.ai', pathname: '/' },
    document: {
      title: '',
      querySelector: () => null,
      querySelectorAll: () => [],
      body: { innerText: '', textContent: '' },
    },
    fetch: fetchImpl,
    AbortController,
    setTimeout, setInterval, clearTimeout, clearInterval,
    KeyboardEvent: class { constructor() {} },
    MouseEvent: class { constructor() {} },
    __SUB__: SUB,
    MuseTokenBridge: {
      onTokenFound: (...a) => calls.onTokenFound.push(a),
      onTokenStage: (s) => calls.onTokenStage.push(s),
      onTokenCheckSucceeded: () => calls.onTokenCheckSucceeded.push(true),
      onTokenDomFallback: () => calls.onTokenDomFallback.push(true),
      onTokenDiagnostic: (t) => calls.onTokenDiagnostic.push(t),
      onTokenRequestFreshReload: () => calls.onTokenRequestFreshReload.push(true),
      onTokenCheckStarted: () => calls.onTokenCheckStarted.push(true),
    },
    MuseAccountBridge: {},
  };
  sandbox.window = sandbox;
  if (turbopack !== undefined) sandbox.TURBOPACK = turbopack;
  vm.createContext(sandbox);
  return { sandbox, calls };
}

function loadTokenJs(sandbox) {
  vm.runInContext(TOKEN_JS, sandbox);
}

// callServer tiruan yang sumbernya memuat marker createServerReference,
// supaya pemindaian menemukan ID + nama aksinya.
function mockCallServer(sandbox, hexId, actionName, seenKey) {
  const fnSrc = `(function callServer(aid, args) {
  // createServerReference)("${hexId}","x","${actionName}")
  globalThis["${seenKey}"] = aid;
  return Promise.resolve(globalThis.__SUB__);
})`;
  return vm.runInContext(fnSrc, sandbox);
}

function mockCtx(sandbox, modCache) {
  return {
    i: () => null,
    A: async () => null,
    c: modCache,
  };
}

// callServer tiruan yang MENOLAK dengan error Next.js "not found"
// (kasus laporan user 10 Des 15:12 — ID bundle basi).
function mockCallServerReject(sandbox, hexId, actionName, errMsg) {
  const fnSrc = `(function callServer(aid, args) {
  // createServerReference)("${hexId}","x","${actionName}")
  return Promise.reject(new Error(${JSON.stringify(errMsg)}));
})`;
  return vm.runInContext(fnSrc, sandbox);
}

// --- Skenario 1: TURBOPACK objek + callServer fetchSubscriptionAction ---
{
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: true, text: async () => '' }),
  });
  const HEX = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
  const callServer = mockCallServer(sandbox, HEX, 'fetchSubscriptionAction', '__seenAid1');
  const modCache = new Map([[7, { exports: { callServer } }]]);
  sandbox.TURBOPACK = {
    c: modCache,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
    },
  };
  // sk7: satu tag chunk agar bundleTag() terisi.
  sandbox.document.querySelector = (sel) => (sel.includes('_next/static/chunks')
    ? { src: 'https://muse.ai/_next/static/chunks/0yz_g-tr0rx-k.js' } : null);
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0);
  check('sk1: token terbaca via callServer', got);
  if (got) {
    const a = calls.onTokenFound[0];
    check('sk1: sisa free 58%', a[0] === 58, `dapat ${a[0]}`);
    check('sk1: resetText terisi', typeof a[1] === 'string' && a[1].startsWith('Reset '), `dapat ${a[1]}`);
    check('sk1: extraText kanonik', a[2] === '1% used (29B tokens left)', `dapat ${a[2]}`);
    check('sk1: plan Plus', a[4] === 'Plus', `dapat ${a[4]}`);
    check('sk1: ID action yang dipakai benar', sandbox.__seenAid1 === HEX, `dapat ${sandbox.__seenAid1}`);
    check('sk1: asal nilai in-page', a[5] === 'in-page', `dapat ${a[5]}`);
  }
  check('sk1: diagnostik in-page ok',
    calls.onTokenDiagnostic.some((t) => t.startsWith('in-page: ok') && t.includes('via=callserver')
      && t.includes('fetchSubscriptionAction')));
  check('sk1/sk7: diagnostik memuat umur halaman',
    calls.onTokenDiagnostic.some((t) => t.includes('umur:')));
  check('sk1/sk7: diagnostik memuat tag bundle',
    calls.onTokenDiagnostic.some((t) => t.includes('bundle: 0yz_g-tr0rx-k.js')));
  check('sk1/sk7: diagnostik memuat ID action yang dicoba',
    calls.onTokenDiagnostic.some((t) => t.includes('id=40e0249e')));
}

// --- Skenario 2: TURBOPACK array -> objek (re-read) ---
{
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: true, text: async () => '' }),
  });
  const HEX = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
  const callServer = mockCallServer(sandbox, HEX, 'fetchSubscriptionAction', '__seenAid2');
  const modCache = new Map([[7, { exports: { callServer } }]]);
  sandbox.TURBOPACK = [[7, callServer]];
  setTimeout(() => {
    sandbox.TURBOPACK = {
      c: modCache,
      push: (item) => {
        if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
      },
    };
  }, 500);
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0, 8000);
  check('sk2: token terbaca via array->objek', got);
  if (got) check('sk2: sisa free 58%', calls.onTokenFound[0][0] === 58);
}

// --- Skenario 3: aksi kuota berganti nama ---
{
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: true, text: async () => '' }),
  });
  const HEX2 = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  const callServer = mockCallServer(sandbox, HEX2, 'fetchUserSubscriptionAction', '__seenAid3');
  const modCache = new Map([[7, { exports: { callServer } }]]);
  sandbox.TURBOPACK = {
    c: modCache,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
    },
  };
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0);
  check('sk3: token terbaca walau aksi berganti nama', got);
  if (got) {
    check('sk3: ID aksi baru yang dipakai', sandbox.__seenAid3 === HEX2, `dapat ${sandbox.__seenAid3}`);
    check('sk3: diagnostik menyebut nama baru',
      calls.onTokenDiagnostic.some((t) => t.includes('fetchUserSubscriptionAction')));
  }
}

// --- Skenario 4: negatif — tanpa Turbopack/action + POST 409 ---
{
  const { sandbox, calls } = makeSandbox({
    turbopack: {
      c: new Map(),
      push: (item) => {
        if (Array.isArray(item) && typeof item[2] === 'function') {
          item[2]({ i: () => null, A: async () => null, c: new Map() });
        }
      },
    },
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const gotFallback = await waitFor(() => calls.onTokenDomFallback.length > 0, 8000);
  check('sk4: in-page gagal -> POST 409 -> DOM fallback', gotFallback);
  check('sk4: diagnostik in-page no_action',
    calls.onTokenDiagnostic.some((t) => t.startsWith('in-page: no_action')));
  check('sk4: tahap sa_http_409 dilaporkan',
    calls.onTokenStage.includes('sa_http_409'), `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk4: token TIDAK terbaca (tidak ada angka palsu)', calls.onTokenFound.length === 0);
}

// --- Skenario 5: bundle basi -> "not found" -> minta reload segar ---
{
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  const HEX = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
  const callServer = mockCallServerReject(sandbox, HEX, 'fetchSubscriptionAction',
    'Server Action "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63" was not found on the server. Read more: https://nextjs.org/docs/messages/failed-to-find-server-action');
  const modCache = new Map([[7, { exports: { callServer } }]]);
  sandbox.TURBOPACK = {
    c: modCache,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
    },
  };
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const gotFallback = await waitFor(() => calls.onTokenDomFallback.length > 0, 8000);
  check('sk5: in-page gagal -> POST 409 -> DOM fallback', gotFallback);
  check('sk5: JS minta reload segar ke Kotlin', calls.onTokenRequestFreshReload.length === 1,
    `dapat ${calls.onTokenRequestFreshReload.length}`);
  check('sk5: flag __museActionNotFound disetel', sandbox.__museActionNotFound === true);
  check('sk5: token TIDAK terbaca dari bundle basi', calls.onTokenFound.length === 0);
  check('sk5: diagnostik memuat error server persis',
    calls.onTokenDiagnostic.some((t) => t.includes('was not found on the server')));
  check('sk5: diagnostik memuat umur halaman',
    calls.onTokenDiagnostic.some((t) => t.includes('umur:')));
  check('sk5: diagnostik memuat jejak kedua ID yang dicoba',
    calls.onTokenDiagnostic.some((t) => t.includes('dicoba: 40e0249e=gagal, 406cd444=gagal')),
    `diag: ${calls.onTokenDiagnostic.join(' || ')}`);

  // Sesudah reload segar (sandbox baru, ID baru) token terbaca.
  const fresh = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: true, text: async () => '' }),
  });
  const HEX2 = '9b51f2a0c4d78e9a1234567890abcdef12345678';
  const callServer2 = mockCallServer(fresh.sandbox, HEX2, 'fetchSubscriptionAction', '__seenAid5b');
  const modCache2 = new Map([[7, { exports: { callServer: callServer2 } }]]);
  fresh.sandbox.TURBOPACK = {
    c: modCache2,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(fresh.sandbox, modCache2));
    },
  };
  loadTokenJs(fresh.sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', fresh.sandbox);
  const got2 = await waitFor(() => fresh.calls.onTokenFound.length > 0);
  check('sk5: sesudah reload token terbaca dengan ID baru', got2);
  if (got2) check('sk5: sesudah reload sisa free 58%', fresh.calls.onTokenFound[0][0] === 58);
  check('sk5: sesudah reload diagnostik memuat ID baru',
    fresh.calls.onTokenDiagnostic.some((t) => t.includes('id=9b51f2a0')));
  check('sk5: sesudah reload TIDAK minta reload lagi', fresh.calls.onTokenRequestFreshReload.length === 0);
}

// --- Skenario 6: fallback DOM teks halaman pengaturan ---
{
  const { sandbox } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: true, text: async () => '' }),
  });
  loadTokenJs(sandbox);
  const parse = sandbox.__museParseSettingsQuotaText;
  check('sk6: hook parseSettingsQuotaText tersedia', typeof parse === 'function');
  if (typeof parse === 'function') {
    const ok = parse('Plan Pro\nToken usage this week\n42% used\nResets on Dec 11, 2026\nAdditional usage\n1% used (30M tokens left)');
    check('sk6: teks settings valid -> remainingPct 58', ok && ok.remainingPct === 58, `dapat ${ok && ok.remainingPct}`);
    check('sk6: teks settings valid -> resetText berisi tanggal', ok && ok.resetText.includes('Dec 11, 2026'), `dapat ${ok && ok.resetText}`);
    check('sk6: teks settings valid -> extraUsedPct 1', ok && ok.extraUsedPct === 1, `dapat ${ok && ok.extraUsedPct}`);
    check('sk6: tanpa kata usage -> null (tanpa angka palsu)',
      parse('Plan Pro\n67% used\ntoken left') === null);
    check('sk6: ada usage+token tanpa persen -> null',
      parse('Token usage\nNo data available') === null);
    check('sk6: ada persen tanpa kata usage -> null',
      parse('Dashboard\n67% used\ntoken') === null);
    check('sk6: teks kosong -> null', parse('') === null);
    check('sk6: teks non-string -> null', parse(null) === null);
  }
}

// --- Skenario 8 (v1.0.32): pemindaian 0 nama -> default mati, lalu fallback lama ---
{
  const DEAD = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
  const LEGACY = '406cd44441421b58cea8309747129141947de9f499';
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  // callServer TANPA marker createServerReference di sumbernya
  // (pemindaian menemukan 0 nama action): tolak ID default dengan
  // error Next.js "not found", terima ID fallback lama.
  sandbox.__callServer8 = (aid, args) => {
    if (aid === LEGACY) return Promise.resolve(sandbox.__SUB__);
    return Promise.reject(new Error(`Server Action "${aid}" was not found on the server.`));
  };
  const modCache = new Map([[7, { exports: { callServer: sandbox.__callServer8 } }]]);
  sandbox.TURBOPACK = {
    c: modCache,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
    },
  };
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0);
  check('sk8: token terbaca via ID fallback lama sesudah default mati', got);
  if (got) {
    const a = calls.onTokenFound[0];
    check('sk8: sisa free 58%', a[0] === 58, `dapat ${a[0]}`);
    check('sk8: asal nilai in-page', a[5] === 'in-page', `dapat ${a[5]}`);
  }
  check('sk8: diagnostik menyebut pemindaian 0 nama action',
    calls.onTokenDiagnostic.some((t) => t.includes('pemindaian: 0 nama action')));
  check('sk8: diagnostik memuat jejak kedua ID yang dicoba',
    calls.onTokenDiagnostic.some((t) => t.includes('dicoba: 40e0249e=gagal, 406cd444=ok')),
    `diag: ${calls.onTokenDiagnostic.join(' || ')}`);
  check('sk8: tidak minta reload segar (fallback berhasil)', calls.onTokenRequestFreshReload.length === 0);
  check('sk8: sinyal reset jejak dikirim', calls.onTokenCheckStarted.length === 1);
}

// --- Skenario 9 (v1.0.32): rantai POST — ID resolusi 409, lalu fallback lama ---
{
  const DEAD = '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
  const LEGACY = '406cd44441421b58cea8309747129141947de9f499';
  const CHUNK_TEXT = `"${DEAD}","fetchSubscriptionAction"`;
  const fetchImpl = (url, opts) => {
    if (typeof url === 'string' && url.includes('_next/static/')) {
      return Promise.resolve({ ok: true, text: async () => CHUNK_TEXT });
    }
    const actionId = opts && opts.headers && opts.headers['Next-Action'];
    if (actionId === LEGACY) {
      return Promise.resolve({
        ok: true,
        text: async () => '1:' + JSON.stringify({ subscription: SUB }),
      });
    }
    return Promise.resolve({ ok: false, status: 409, text: async () => '' });
  };
  const { sandbox, calls } = makeSandbox({ fetchImpl });
  sandbox.TURBOPACK = {
    c: new Map(),
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') {
        item[2]({ i: () => null, A: async () => null, c: new Map() });
      }
    },
  };
  sandbox.document.querySelectorAll = (sel) => (sel.includes('_next/static/')
    ? [{ src: 'https://muse.ai/_next/static/chunks/abc.js' }] : []);
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0);
  check('sk9: token terbaca via POST ID fallback sesudah 409', got);
  if (got) {
    const a = calls.onTokenFound[0];
    check('sk9: sisa free 58%', a[0] === 58, `dapat ${a[0]}`);
    check('sk9: asal nilai post', a[5] === 'post', `dapat ${a[5]}`);
  }
  check('sk9: tahap sa_try_ tercatat untuk kedua ID',
    calls.onTokenStage.includes('sa_try_40e0249e') && calls.onTokenStage.includes('sa_try_406cd444'),
    `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk9: tahap sa_http_409 lalu sa_ok',
    calls.onTokenStage.includes('sa_http_409') && calls.onTokenStage.includes('sa_ok'),
    `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk9: diagnostik in-page no_action (pemindaian kosong)',
    calls.onTokenDiagnostic.some((t) => t.startsWith('in-page: no_action')
      && t.includes('pemindaian: 0 nama action')));
}

// --- Skenario 10 (v1.0.32): DOM sesudah timeout in-page + POST 409 ---
{
  const SETTINGS_TEXT = 'Token usage this week\n42% used\nResets on Dec 11, 2026\nAdditional usage\n1% used (30M tokens left)';
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  // callServer yang tidak pernah selesai -> timeout in-page 10 dtk.
  sandbox.__callServer10 = () => new Promise(() => {});
  const modCache = new Map([[7, { exports: { callServer: sandbox.__callServer10 } }]]);
  sandbox.TURBOPACK = {
    c: modCache,
    push: (item) => {
      if (Array.isArray(item) && typeof item[2] === 'function') item[2](mockCtx(sandbox, modCache));
    },
  };
  loadTokenJs(sandbox);
  // Teks settings muncul belakangan (t=13 dtk): pindaian langsung
  // di awal DOM (~10 dtk) masih kosong, pindaian terakhir fase 0
  // (~18 dtk) yang membacanya.
  setTimeout(() => { sandbox.document.body.innerText = SETTINGS_TEXT; }, 13000);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0, 26000);
  check('sk10: token terbaca via DOM sesudah timeout in-page', got);
  if (got) {
    const a = calls.onTokenFound[0];
    check('sk10: sisa free 58%', a[0] === 58, `dapat ${a[0]}`);
    check('sk10: extraText dari teks settings', a[2] === '1% used (30M tokens left)', `dapat ${a[2]}`);
    check('sk10: asal nilai dom', a[5] === 'dom', `dapat ${a[5]}`);
  }
  check('sk10: diagnostik in-page timeout + jejak ID',
    calls.onTokenDiagnostic.some((t) => t.startsWith('in-page: timeout')
      && t.includes('dicoba: 40e0249e=timeout')),
    `diag: ${calls.onTokenDiagnostic.join(' || ')}`);
  check('sk10: DOM fallback berjalan (onTokenDomFallback)',
    calls.onTokenDomFallback.length > 0);
  check('sk10: tahap dom_ok dilaporkan',
    calls.onTokenStage.includes('dom_ok'), `tahap: ${calls.onTokenStage.join(',')}`);
}

// --- Skenario 11 (v1.0.33): diagnosis fase DOM 0 ---
{
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  // Tanpa Turbopack + tanpa entry Settings di halaman (querySelectorAll
  // selalu []): DOM mentok fase 0 seperti screenshot user 10 Des 19:53.
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const gotMissing = await waitFor(() => calls.onTokenStage.includes('dom_entry_missing'), 20000);
  check('sk11: DOM mentok fase 0 (dom_entry_missing)', gotMissing,
    `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk11: jejak memuat baris dom0: dengan url + probe',
    calls.onTokenDiagnostic.some((t) => t.startsWith('dom0:') && t.includes('url=muse.ai/')
      && t.includes('dock-more=0/0') && t.includes('settings-btn=0/0')
      && t.includes('buttons=0/0') && t.includes('body=0kar')),
    `diag: ${calls.onTokenDiagnostic.join(' || ')}`);
  check('sk11: token TIDAK terbaca (tanpa angka palsu)', calls.onTokenFound.length === 0);
}

// --- Skenario 12 (v1.0.33): halaman /settings sesudah navigasi Kotlin ---
{
  const SETTINGS_TEXT = 'Token usage this week\n42% used\nResets on Dec 11, 2026\nAdditional usage\n1% used (30M tokens left)';
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  sandbox.location.pathname = '/settings';
  sandbox.document.body.innerText = SETTINGS_TEXT;
  // Flag yang disetel Kotlin sesudah halaman /settings dimuat.
  sandbox.__museSkipSaCheck = true;
  loadTokenJs(sandbox);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0);
  check('sk12: token terbaca dari teks /settings (SA dilewati)', got);
  if (got) {
    const a = calls.onTokenFound[0];
    check('sk12: sisa free 58%', a[0] === 58, `dapat ${a[0]}`);
    check('sk12: extraText dari teks settings', a[2] === '1% used (30M tokens left)', `dapat ${a[2]}`);
    check('sk12: asal nilai dom', a[5] === 'dom', `dapat ${a[5]}`);
  }
  check('sk12: tahap sa_skipped_settings dilaporkan',
    calls.onTokenStage.includes('sa_skipped_settings'), `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk12: in-page TIDAK dijalankan (tanpa diag in-page)',
    !calls.onTokenDiagnostic.some((t) => t.startsWith('in-page:')));
  check('sk12: POST TIDAK dijalankan (tanpa tahap sa_try_*)',
    !calls.onTokenStage.some((s) => s.startsWith('sa_try_')));
  check('sk12: DOM fallback berjalan (onTokenDomFallback)',
    calls.onTokenDomFallback.length > 0);
}

// --- Skenario 13 (v1.0.33): tick fase 0 memindai ulang teks yang muncul belakangan ---
{
  const SETTINGS_TEXT = 'Token usage this week\n42% used\nResets on Dec 11, 2026\nAdditional usage\n1% used (30M tokens left)';
  const { sandbox, calls } = makeSandbox({
    fetchImpl: () => Promise.resolve({ ok: false, status: 409, text: async () => '' }),
  });
  sandbox.__museSkipSaCheck = true;
  loadTokenJs(sandbox);
  // Teks settings muncul belakangan (hydrate halaman /settings).
  setTimeout(() => { sandbox.document.body.innerText = SETTINGS_TEXT; }, 2000);
  vm.runInContext('window.__museRequestTokenCheck()', sandbox);
  const got = await waitFor(() => calls.onTokenFound.length > 0, 10000);
  check('sk13: token terbaca via tick fase 0 sesudah teks muncul', got);
  if (got) {
    check('sk13: sisa free 58%', calls.onTokenFound[0][0] === 58);
    check('sk13: asal nilai dom', calls.onTokenFound[0][5] === 'dom');
  }
  check('sk13: tanpa dom_entry_missing (fase 0 berhasil sebelum deadline)',
    !calls.onTokenStage.includes('dom_entry_missing'), `tahap: ${calls.onTokenStage.join(',')}`);
  check('sk13: tahap dom_ok dilaporkan',
    calls.onTokenStage.includes('dom_ok'), `tahap: ${calls.onTokenStage.join(',')}`);
}

if (failures > 0) {
  console.error(`${failures} checks gagal`);
  process.exit(1);
}
console.log('Semua checks lolos');
process.exit(0);
