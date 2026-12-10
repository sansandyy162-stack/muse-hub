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
//  4. Negatif: tanpa Turbopack/action + POST 409 -> inpage gagal,
//     POST gagal 409, DOM fallback dimulai; payload tidak pernah
//     menyentuh cookie/localStorage/sessionStorage.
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
  'onTokenDiagnostic', '__museInPageDiag', '__musehubTp', 'fetchQuotaPost']) {
  check(`payload memuat ${s}`, TOKEN_JS.includes(s));
}
for (const s of ['localStorage', 'sessionStorage', 'document.cookie']) {
  check(`payload tidak memuat ${s}`, !TOKEN_JS.includes(s));
}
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
    onTokenDomFallback: [], onTokenDiagnostic: [],
  };
  const sandbox = {
    console,
    location: { hostname: 'muse.ai' },
    document: {
      title: '',
      querySelector: () => null,
      querySelectorAll: () => [],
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
  }
  check('sk1: diagnostik in-page ok',
    calls.onTokenDiagnostic.some((t) => t.startsWith('in-page: ok') && t.includes('via=callserver')
      && t.includes('fetchSubscriptionAction')));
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

if (failures > 0) {
  console.error(`${failures} checks gagal`);
  process.exit(1);
}
console.log('Semua checks lolos');
process.exit(0);
