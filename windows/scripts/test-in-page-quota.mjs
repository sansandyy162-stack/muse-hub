// Test logika JS jalur in-page Turbopack (v1.0.29) dengan mock.
//
// Payload diambil LANGSUNG dari `protocol.rs` (const IN_PAGE_QUOTA_JS)
// supaya test selalu menguji kode yang dikirim — bukan salinan.
// Dijalankan di `node:vm` dengan mock: location, document, fetch,
// dan runtime Turbopack (bentuk array + bentuk objek).
//
// Jalankan: `node scripts/test-in-page-quota.mjs` (dari folder windows/).
// Dipakai juga di CI Windows (langkah "Test in-page quota JS payload").

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import { fileURLToPath } from "node:url";
import path from "node:path";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PROTOCOL_RS = path.join(HERE, "..", "src-tauri", "src", "protocol.rs");

const src = readFileSync(PROTOCOL_RS, "utf8");
const m = src.match(/pub const IN_PAGE_QUOTA_JS: &str = r#"(.*?)"#;/s);
assert.ok(m, "IN_PAGE_QUOTA_JS tidak ditemukan di protocol.rs");
const PAYLOAD = m[1];
assert.ok(!PAYLOAD.includes('"#'), 'payload tidak boleh mengandung "# (penanda akhir raw string Rust)');

const SUB_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const SUB_NODE = {
  subscription: {
    subscriptionType: "PAID",
    tier: { name: "Pro" },
    usageRowLabel: "Kuota",
    usageRowValueLabel: "Terpakai 42%",
    usage: { state: "LIMITED", percentUsed: 42, resetsAt: 1893456000 },
    topupRowLabel: "Kuota tambahan",
    topupRowValueLabel: "5.000 token",
    topupBalance: 3000,
    topupTotal: 5000,
  },
};

// Fungsi modul yang sumbernya mengandung referensi server action —
// persis seperti yang dipindai payload dari chunk Turbopack.
function subModuleFn(_arg) {
  const _ref = 'createServerReference)("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","x","fetchSubscriptionAction")';
  void _ref;
  return Promise.resolve(JSON.parse(JSON.stringify(SUB_NODE)));
}

function makeRuntime({ callServerImpl = null, modules = new Map() } = {}) {
  const ctxObj = {
    i: (id) => modules.get(id),
    A: async (id) => modules.get(id) ?? null,
    c: new Map(),
  };
  if (callServerImpl) {
    ctxObj.c.set("m-callserver", { exports: { callServer: callServerImpl } });
  }
  const runtime = {
    c: ctxObj.c,
    push(item) {
      if (Array.isArray(item) && item[0] === "__musehub_init__") {
        item[2](ctxObj);
      }
      // Entri run ("__musehub_run__") diabaikan — mock tidak perlu.
    },
  };
  return { runtime, ctxObj };
}

function makeSandbox({ turbopack, hostname = "muse.ai", scripts = [], fetchText = "" }) {
  const sandbox = {
    console,
    setTimeout,
    clearTimeout,
    location: { hostname },
    document: {
      querySelectorAll: () => scripts.map((s) => ({ src: s })),
    },
    fetch: async (_url) => ({ text: async () => fetchText }),
  };
  sandbox.window = sandbox;
  sandbox.TURBOPACK = turbopack;
  // globalThis di dalam vm = sandbox itu sendiri.
  vm.createContext(sandbox);
  return sandbox;
}

async function runPayload(sandbox) {
  const started = vm.runInContext(PAYLOAD, sandbox);
  assert.equal(started, "started", "kick-off harus mengembalikan 'started'");
  const deadline = Date.now() + 8000;
  while (Date.now() < deadline) {
    const raw = vm.runInContext("window.__musehubQuotaResult", sandbox);
    if (raw) return JSON.parse(raw);
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error("hasil in-page tidak muncul dalam 8 detik");
}

let passed = 0;
async function scenario(name, fn) {
  await fn();
  passed += 1;
  console.log(`ok - ${name}`);
}

// 1. Jalur fungsi modul: TURBOPACK bentuk array (chunk [id, fn]),
//    lalu bertransisi ke objek runtime — via "module".
await scenario("module fn via array TURBOPACK + transisi runtime", async () => {
  const modules = new Map([[123, { f: subModuleFn }]]);
  const { runtime } = makeRuntime({ modules });
  const sandbox = makeSandbox({ turbopack: [[123, subModuleFn]] });
  setTimeout(() => {
    sandbox.TURBOPACK = runtime;
  }, 300);
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "ok");
  assert.equal(out.via, "module");
  assert.ok(out.action_names.includes("fetchSubscriptionAction"));
  assert.equal(out.node.usage.percentUsed, 42);
  assert.equal(out.node.subscriptionType, "PAID");
});

// 2. Jalur callServer: TURBOPACK bentuk objek, tanpa module id.
await scenario("callServer via object TURBOPACK", async () => {
  const { runtime } = makeRuntime({
    callServerImpl: async (_aid, _args) => JSON.parse(JSON.stringify(SUB_NODE)),
  });
  const sandbox = makeSandbox({ turbopack: runtime });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "ok");
  assert.equal(out.via, "callserver");
  assert.equal(out.node.usage.percentUsed, 42);
});

// 3. Script tag di DOM mengandung action (fetch force-cache).
await scenario("action ditemukan lewat fetch script tag", async () => {
  const scriptText = `var x = createServerReference)("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","x","fetchSubscriptionAction");`;
  const { runtime } = makeRuntime({
    callServerImpl: async (_aid, _args) => JSON.parse(JSON.stringify(SUB_NODE)),
  });
  const sandbox = makeSandbox({
    turbopack: runtime,
    scripts: ["https://muse.ai/_next/static/chunks/abc.js"],
    fetchText: scriptText,
  });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "ok");
  assert.equal(out.via, "callserver");
  assert.ok(out.action_names.includes("fetchSubscriptionAction"));
});

// 4. Tidak ada Turbopack sama sekali.
await scenario("no_turbopack", async () => {
  const sandbox = makeSandbox({ turbopack: undefined });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "no_turbopack");
});

// 5. Turbopack ada tapi tidak ada action / callServer.
await scenario("no_action", async () => {
  const { runtime } = makeRuntime();
  const sandbox = makeSandbox({ turbopack: runtime });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "no_action");
  assert.deepEqual(out.action_names, []);
});

// 6. callServer melempar error server.
await scenario("call_failed membawa pesan error server", async () => {
  const { runtime } = makeRuntime({
    callServerImpl: async () => {
      throw new Error("Server Action unavailable");
    },
  });
  const sandbox = makeSandbox({ turbopack: runtime });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "call_failed");
  assert.ok(out.error.includes("Server Action unavailable"), out.error);
});

// 7. Aksi terpanggil tapi hasilnya bukan node langganan.
await scenario("no_quota_node + shape key saja", async () => {
  const { runtime } = makeRuntime({
    callServerImpl: async () => ({ hello: "world", count: 3 }),
  });
  const sandbox = makeSandbox({ turbopack: runtime });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "no_quota_node");
  assert.ok(out.error.includes("hello"), out.error);
  assert.ok(!out.error.includes("world"), "shape tidak boleh berisi nilai");
});

// 8. Host bukan muse.ai.
await scenario("wrong_host", async () => {
  const sandbox = makeSandbox({ turbopack: undefined, hostname: "example.com" });
  const out = await runPayload(sandbox);
  assert.equal(out.stage, "wrong_host");
});

// 9. Payload tidak pernah menyentuh cookie / token.
{
  for (const forbidden of ["document.cookie", "localStorage", "auth_token", "notary"]) {
    assert.ok(!PAYLOAD.includes(forbidden), `payload tidak boleh memuat ${forbidden}`);
  }
  passed += 1;
  console.log("ok - payload tidak menyentuh cookie/token");
}

console.log(`in-page-quota-js: OK (${passed} skenario)`);
