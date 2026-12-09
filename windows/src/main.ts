// Muse Hub Windows — frontend vanilla TypeScript.
// Semua data lewat Tauri command (Rust); tidak ada akses file /
// jaringan langsung dari frontend. Cookie tidak pernah tampil di UI.
import "./styles.css";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

const VERSION_FALLBACK = "1.0.25";

interface Account {
  id: string;
  slot: number;
  display_name: string;
  email?: string | null;
  created_at_ms: number;
  last_opened_at_ms?: number | null;
}
interface RoomMember { account_id: string; role: string; }
interface TranscriptEntry {
  id: string; sender: string; is_admin: boolean; text: string; ts_ms: number;
  reply_to_sender?: string | null; reply_to_text?: string | null;
}
interface PendingMessage { id: string; text: string; ts_ms: number; }
interface Room {
  id: string; name: string; topic: string; members: RoomMember[];
  transcript: TranscriptEntry[]; pending: PendingMessage[];
  round_status: "idle" | "running"; roles_admin_set: boolean; created_at_ms: number;
}
interface Settings { dark_theme: boolean; update_notifications_enabled: boolean; dismissed_version?: string | null; }
interface QuotaDetail {
  plan_label: string; plan_value: string; plan_subtext?: string | null;
  plan_used_percent?: number | null; extra_label?: string | null;
  extra_value?: string | null; extra_subtext?: string | null; extra_used_percent?: number | null;
}
interface TokenDiagnostic {
  stage: "cookie" | "auth" | "post" | "discovery" | "parse" | string;
  reason: string;
  shape?: string | null;
}
interface AccountStatus { quota_text?: string | null; quota_percent?: number | null; quota_detail?: QuotaDetail | null; token_diagnostic?: TokenDiagnostic | null; }
type Outcome<T> =
  | { Ok: T }
  | { NeedsAuth: string }
  | { NeedsApproval: { partial_text: string; approval: ApprovalRequest } }
  | { FallbackWebView: string };
function outcomeOk<T>(o: Outcome<T>): T | null { return "Ok" in o ? o.Ok : null; }
interface ApprovalOption { label: string; decision: string; destructive: boolean; }
interface ApprovalRequest {
  approval_id: string; display_hint?: string | null; message_revision?: number | null;
  allow_always_scope?: string | null; summary: string; options: ApprovalOption[];
}
interface DownloadedFile { name: string; size: number; modified_ms: number; path: string; }

const app = document.getElementById("app")!;
let accounts: Account[] = [];
let rooms: Room[] = [];
let settings: Settings = { dark_theme: true, update_notifications_enabled: true };
let version = VERSION_FALLBACK;
let view: "dashboard" | "rooms" | "chat" | "files" | "settings" | "account" = "dashboard";
let openRoomId: string | null = null;
let openAccountTabId: string | null = null; // akun yang tab-nya sedang aktif
let accountWebviewVisible = false; // child webview akun sedang tampil?
let quotaByAccount: Record<string, AccountStatus | "loading" | "error"> = {};
let loginState: Record<string, boolean> = {};
let streamingByAccount: Record<string, string> = {}; // roomId+accountId -> teks berjalan
let typingAccounts: Set<string> = new Set();
let replyTo: { accountId: string; text: string } | null = null;
let pendingApprovals: { roomId: string; accountId: string; partialText: string; approval: ApprovalRequest }[] = [];
let toastTimer: number | undefined;

function toast(msg: string) {
  document.querySelector(".toast")?.remove();
  const el = document.createElement("div");
  el.className = "toast";
  el.textContent = msg;
  document.body.appendChild(el);
  window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => el.remove(), 3500);
}

function esc(s: string): string {
  return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}
function fmtTime(ms: number): string {
  return new Date(ms).toLocaleString("id-ID", { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" });
}
function fmtSize(n: number): string {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(1)} MB`;
}
function accountName(id: string): string {
  return accounts.find((a) => a.id === id)?.display_name ?? "Akun ?";
}
function applyTheme() {
  document.documentElement.setAttribute("data-theme", settings.dark_theme ? "dark" : "light");
}

async function refreshAll() {
  try { accounts = await invoke<Account[]>("list_accounts"); } catch (e) { console.error(e); }
  try { rooms = await invoke<Room[]>("list_rooms"); } catch (e) { console.error(e); }
  try { settings = await invoke<Settings>("get_settings"); } catch (e) { console.error(e); }
  try { version = await invoke<string>("app_version"); } catch { /* pakai fallback */ }
  applyTheme();
}

function shell(inner: string): string {
  // Bar tab akun — selalu terlihat + bisa diklik (seperti Android).
  const accountTabs = accounts.length ? `<div class="account-tabs">${accounts.map((a) => {
    const dot = loginState[a.id] === true ? "green" : loginState[a.id] === false ? "red" : "grey";
    const active = view === "account" && openAccountTabId === a.id;
    return `<button data-account-tab="${a.id}" class="${active ? "active" : ""}"><span class="dot ${dot}"></span>${esc(a.display_name)}</button>`;
  }).join("")}</div>` : "";
  return `
  <header class="topbar">
    <h1>Muse Hub</h1>
    <nav>
      <button data-nav="dashboard" class="${view === "dashboard" ? "active" : ""}">Dashboard</button>
      <button data-nav="rooms" class="${view === "rooms" || view === "chat" ? "active" : ""}">Agent Hub</button>
      <button data-nav="files" class="${view === "files" ? "active" : ""}">File Download</button>
      <button data-nav="settings" class="${view === "settings" ? "active" : ""}">Setting</button>
    </nav>
    <span class="spacer"></span>
    <span class="ver">Windows v${esc(version)}</span>
  </header>
  ${accountTabs}
  <main>${inner}</main>`;
}

function quotaBlock(acc: Account): string {
  const q = quotaByAccount[acc.id];
  if (q === "loading") return `<div class="sub">Token: memeriksa…</div>`;
  // v1.0.25 Diagnostik Token: bila token gagal dibaca, tampilkan ALASAN
  // spesifik + bentuk respons (nama key saja) di bawah "Token: belum
  // terbaca" — user melaporkan teks ini supaya parser bisa diperbaiki.
  // v1.0.26: untuk tahap `post`, shape berisi potongan isi body error
  // server (maks 300 karakter) — labelnya "Isi error server".
  // v1.0.27: untuk tahap `discovery`, shape berisi laporan discovery
  // tahap demi tahap — labelnya "Rincian discovery".
  // Tidak pernah ada nilai cookie/token di sini.
  const diag = (q && q !== "error") ? q.token_diagnostic ?? null : null;
  const shapeLabel = diag?.stage === "post" ? "Isi error server" : diag?.stage === "discovery" ? "Rincian discovery" : diag?.stage === "inpage" ? "Rincian in-page" : "Bentuk respons";
  const diagHtml = diag
    ? `<div class="diag"><div>Diagnostik: ${esc(diag.reason)}</div>${diag.shape ? `<div class="diag-shape">${shapeLabel}: ${esc(diag.shape)}</div>` : ""}<div class="diag-hint">Laporkan teks ini (alasan + bentuk respons) — parser diperbaiki dari laporan ini.</div></div>`
    : "";
  if (q === "error" || !q) return `<div class="sub">Token: belum terbaca <button class="ghost small" data-quota="${acc.id}">Cek token</button></div>${diagHtml}`;
  const d = q.quota_detail;
  if (!d) return `<div class="sub">Token: belum terbaca <button class="ghost small" data-quota="${acc.id}">Cek token</button></div>${diagHtml}`;
  const used = d.plan_used_percent ?? null;
  const remain = used === null ? null : 100 - used;
  const color = remain === null ? "var(--muted)" : remain > 50 ? "var(--green)" : remain > 20 ? "var(--yellow)" : "var(--red)";
  const bar = used === null ? "" : `<div class="tokenbar"><div style="width:${remain}%;background:${color}"></div></div>`;
  const extra = d.extra_label ? `<div class="sub">${esc(d.extra_label)}: ${esc(d.extra_value ?? "-")}</div>` : "";
  return `${bar}<div class="sub">${esc(d.plan_label)} — ${esc(d.plan_value)}${d.plan_subtext ? ` · ${esc(d.plan_subtext)}` : ""}</div>${extra}`;
}

function renderDashboard(): string {
  const cards = accounts.map((a) => {
    const logged = loginState[a.id];
    const badge = logged === undefined
      ? `<span class="badge grey">Belum dicek</span>`
      : logged ? `<span class="badge green">Login</span>` : `<span class="badge red">Belum login</span>`;
    return `<div class="card">
      <div class="acc-head">
        <span class="avatar">${esc(a.display_name.trim().charAt(0).toUpperCase() || "?")}</span>
        <div style="flex:1;min-width:0">
          <h3>${esc(a.display_name)}</h3>
          <div class="sub">Slot ${a.slot}${a.email ? ` · ${esc(a.email)}` : ""}</div>
        </div>
        ${badge}
      </div>
      ${quotaBlock(a)}
      <div class="row">
        <button data-login="${a.id}">Buka tab</button>
        <button class="ghost" data-checklogin="${a.id}">Cek login</button>
        <button class="ghost" data-rename="${a.id}">Ganti nama</button>
        <button class="ghost danger" data-remove="${a.id}">Hapus</button>
      </div>
    </div>`;
  }).join("");
  return shell(`
  <div class="view">
    <h2>Dashboard</h2>
    <p class="hint">Maks ${10} akun. Login sekali per akun di tab-nya sendiri (cookie terisolasi per akun, satu window — ganti tab seperti Android). Token dibaca lewat Server Action; bila gagal, dicoba lagi dari dalam tab akun (jalur in-page — memakai sesi halaman yang sudah login). Bila token belum terbaca, kartu akun menampilkan Diagnostik Token (alasan + bentuk respons) — laporkan teks itu supaya parser bisa diperbaiki.</p>
    ${accounts.length === 0 ? `<div class="notice">Belum ada akun. Tambah akun pertama, lalu login di tab yang terbuka (muse.ai).</div>` : ""}
    <div style="margin-bottom:12px"><button data-add-account>+ Tambah akun</button></div>
    <div class="grid">${cards}</div>
    ${accounts.length === 0 ? "" : `<p class="hint" style="margin-top:14px">Catatan: hapus akun juga menghapus profil WebView2-nya (cookie ikut terhapus).</p>`}
  </div>`);
}

function renderRooms(): string {
  const cards = rooms.map((r) => {
    const names = r.members.map((m) => `${esc(accountName(m.account_id))}${m.role ? ` (${esc(m.role)})` : ""}`).join(", ");
    const status = r.round_status === "running"
      ? `<span class="badge cyan">Round berjalan…</span>`
      : `<span class="badge grey">Idle</span>`;
    return `<div class="card">
      <h3>${esc(r.name)}</h3>
      <div class="sub">${r.topic ? esc(r.topic) + " · " : ""}${r.members.length} anggota · ${r.transcript.length} pesan ${r.pending.length ? `· ${r.pending.length} antre` : ""}</div>
      <div class="sub">${names || "(tanpa anggota)"}</div>
      <div class="row">${status}
        <button data-open-room="${r.id}">Buka room</button>
        <button class="ghost" data-edit-room="${r.id}">Edit</button>
        <button class="ghost danger" data-delete-room="${r.id}">Hapus</button>
      </div>
    </div>`;
  }).join("");
  return shell(`
  <div class="view">
    <h2>Agent Hub</h2>
    <p class="hint">Satu round = satu siaran paralel ke semua anggota (atau hanya yang di-@mention). Tiap giliran stateless lewat protokol Noise native; gagal → fallback WebView.</p>
    <div style="margin-bottom:12px"><button data-add-room>+ Buat room</button></div>
    ${rooms.length === 0 ? `<div class="empty">Belum ada room. Buat room pertama dari akun yang sudah login.</div>` : `<div class="grid">${cards}</div>`}
  </div>`);
}

function renderChat(): string {
  const room = rooms.find((r) => r.id === openRoomId);
  if (!room) return renderRooms();
  const names: Record<string, string> = {};
  room.members.forEach((m) => { names[m.account_id] = accountName(m.account_id); });
  const msgs = room.transcript.map((e) => {
    const who = e.is_admin ? "Admin" : (names[e.sender] ?? e.sender);
    const replyCtx = e.reply_to_text ? `<div class="sub">↩ Membalas: ${esc(e.reply_to_text.slice(0, 120))}</div>` : "";
    return `<div class="msg ${e.is_admin ? "admin" : ""}">
      <div class="who">${esc(who)}</div>${replyCtx}
      <div>${esc(e.text)}</div>
      <div class="meta"><span>${fmtTime(e.ts_ms)}</span>
      ${e.is_admin ? "" : `<button data-reply="${esc(e.sender)}" data-reply-text="${esc(e.text.slice(0, 200))}">Balas</button>`}
      </div></div>`;
  }).join("");
  const streaming = Object.entries(streamingByAccount)
    .filter(([k]) => k.startsWith(room.id + ":"))
    .map(([k, text]) => {
      const accountId = k.slice(room.id.length + 1);
      return `<div class="msg streaming"><div class="who">${esc(accountName(accountId))} · mengetik…</div><div>${esc(text)}</div></div>`;
    }).join("");
  const typing = [...typingAccounts].filter((id) => room.members.some((m) => m.account_id === id))
    .map((id) => `<div class="typing">${esc(accountName(id))} sedang mengetik…</div>`).join("");
  const approvals = pendingApprovals.filter((p) => p.roomId === room.id).map((p) => `
    <div class="approval-box">
      <h4>⚠ ${esc(accountName(p.accountId))} meminta izin</h4>
      <div>${esc(p.approval.summary)}</div>
      <div class="row" style="margin-top:8px">
        ${p.approval.options.map((o) => `<button data-approve="${esc(p.approval.approval_id)}" data-account="${esc(p.accountId)}" data-decision="${esc(o.decision)}" class="${o.destructive ? "danger" : ""}">${esc(o.label)}</button>`).join("")}
      </div>
    </div>`).join("");
  const replyBar = replyTo ? `<div class="reply-bar"><span>↩ Membalas <b>${esc(accountName(replyTo.accountId))}</b>: ${esc(replyTo.text.slice(0, 80))}</span><span style="flex:1"></span><button class="ghost small" data-cancel-reply>Batal</button></div>` : "";
  return shell(`
  <div class="view chat-wrap">
    <div class="chat-head">
      <button class="ghost" data-nav="rooms">← Rooms</button>
      <h2>${esc(room.name)}</h2>
      ${room.round_status === "running" ? `<span class="badge cyan">Round berjalan…</span>` : `<span class="badge grey">Idle</span>`}
      <button class="ghost" data-edit-room="${room.id}">Edit room</button>
    </div>
    ${room.topic ? `<p class="hint">Topik: ${esc(room.topic)}</p>` : ""}
    ${approvals}
    <div class="transcript" id="transcript">${msgs}${streaming}${typing || ""}</div>
    ${replyBar}
    <div class="composer">
      <input id="composer-input" placeholder="Pesan untuk room… (@all, @Nama untuk menarget)" autocomplete="off" />
      <button id="composer-send">Kirim</button>
    </div>
    <div class="mention-hint"><code>@all</code> → semua anggota · <code>@Nama</code> → hanya anggota itu · tanpa mention → semua anggota. Lampiran: jalur native tidak punya input gambar/file — hanya metadata yang diteruskan ke agen.</div>
  </div>`);
}

function renderAccount(): string {
  const acc = accounts.find((a) => a.id === openAccountTabId);
  if (!acc) return renderDashboard();
  const logged = loginState[acc.id];
  const note = logged === true
    ? "Sesi WebView akun ini — chat muse.ai tampil di sini."
    : logged === false
      ? "Belum login — login di tab ini, lalu tekan Cek login di Dashboard."
      : "Memuat sesi WebView…";
  return shell(`
  <div class="view account-view">
    <div id="account-webview-area">
      <div class="account-placeholder"><b>${esc(acc.display_name)}</b><div class="sub">${esc(note)}</div></div>
    </div>
  </div>`);
}

async function renderFiles(): Promise<string> {
  let files: DownloadedFile[] = [];
  try { files = await invoke<DownloadedFile[]>("list_downloaded_files"); } catch (e) { console.error(e); }
  const rows = files.map((f) => `<tr><td>${esc(f.name)}</td><td>${fmtSize(f.size)}</td><td>${fmtTime(f.modified_ms)}</td><td><button class="ghost small" data-open-file="${esc(f.path)}">Buka lokasi</button></td></tr>`).join("");
  return shell(`
  <div class="view">
    <h2>File Download</h2>
    <p class="hint">File hasil agen di folder <code>Downloads\\Muse Hub</code>.</p>
    ${files.length === 0 ? `<div class="empty">Belum ada file.</div>` : `<table class="files"><tr><th>Nama</th><th>Ukuran</th><th>Diubah</th><th></th></tr>${rows}</table>`}
  </div>`);
}

function renderSettings(): string {
  return shell(`
  <div class="view">
    <h2>Setting</h2>
    <div class="card" style="max-width:560px">
      <div class="kv"><span>Versi</span><span>${esc(version)} (Windows)</span></div>
      <div class="kv"><span>Tema</span><span><button class="ghost small" data-toggle-theme>${settings.dark_theme ? "Gelap (klik → Terang)" : "Terang (klik → Gelap)"}</button></span></div>
      <div class="kv"><span>Notifikasi update</span><span><button class="ghost small" data-toggle-updatenotif>${settings.update_notifications_enabled ? "Nyala" : "Mati"}</button></span></div>
      <div class="kv"><span>Cek update</span><span><button data-check-update>Periksa sekarang</button></span></div>
      <div style="margin-top:12px"><span id="update-result" class="sub"></span></div>
    </div>
    <div class="notice" style="margin-top:14px;max-width:560px">Installer Windows <b>tidak ditandatangani</b> (tanpa code-signing berbayar) — Windows SmartScreen akan menampilkan peringatan saat pertama install. Itu normal untuk build ini.</div>
    <div class="notice" style="max-width:560px">Login + chat manual tiap akun ada di tab-nya sendiri (satu window, ganti tab seperti Android — tidak ada window terpisah lagi). WebView adalah tempat login + fallback permanen.</div>
  </div>`);
}

function measureAccountArea(): { x: number; y: number; width: number; height: number } | null {
  const el = document.getElementById("account-webview-area");
  if (!el) return null;
  const r = el.getBoundingClientRect();
  if (r.width < 10 || r.height < 10) return null;
  return { x: Math.round(r.left), y: Math.round(r.top), width: Math.round(r.width), height: Math.round(r.height) };
}

async function layoutAccountWebview() {
  if (view !== "account" || !openAccountTabId) return;
  const rect = measureAccountArea();
  if (!rect) return;
  try { await invoke("layout_account_webview", { id: openAccountTabId, rect }); } catch (e) { console.error(e); }
}

async function openAccountTab(id: string) {
  view = "account";
  openAccountTabId = id;
  await render();
  const rect = measureAccountArea();
  if (!rect) { toast("Area tab belum siap — coba lagi."); return; }
  try {
    await invoke("open_account_tab", { id, rect });
    accountWebviewVisible = true;
  } catch (e) { toast(`Gagal membuka tab akun: ${e}`); }
}

async function render() {
  // Meninggalkan view akun → sembunyikan child webview akun.
  if (view !== "account" && accountWebviewVisible) {
    accountWebviewVisible = false;
    try { await invoke("hide_account_webviews"); } catch (e) { console.error(e); }
  }
  if (view === "dashboard") app.innerHTML = renderDashboard();
  else if (view === "rooms") app.innerHTML = renderRooms();
  else if (view === "chat") app.innerHTML = renderChat();
  else if (view === "account") app.innerHTML = renderAccount();
  else if (view === "files") app.innerHTML = await renderFiles();
  else app.innerHTML = renderSettings();
  bindCommon();
  if (view === "account") {
    // Posisikan ulang webview akun yang sedang tampil di area baru.
    await layoutAccountWebview();
  }
  if (view === "chat") {
    const input = document.getElementById("composer-input") as HTMLInputElement | null;
    const send = () => {
      const text = input?.value.trim() ?? "";
      if (!text || !openRoomId) return;
      void sendMessage(openRoomId, text);
      if (input) input.value = "";
    };
    document.getElementById("composer-send")?.addEventListener("click", send);
    input?.addEventListener("keydown", (e) => { if (e.key === "Enter") send(); });
    const t = document.getElementById("transcript");
    if (t) t.scrollTop = t.scrollHeight;
    input?.focus();
  }
}

async function sendMessage(roomId: string, text: string) {
  try {
    await invoke("send_room_message", {
      input: {
        room_id: roomId,
        text,
        reply_to_account_id: replyTo?.accountId ?? null,
        reply_to_text: replyTo?.text ?? null,
        attachment_note: null,
        target_account_id: replyTo?.accountId ?? null,
      },
    });
    replyTo = null;
    await refreshAll();
    await render();
  } catch (e) {
    toast(`Gagal mengirim: ${e}`);
  }
}

function bindCommon() {
  app.querySelectorAll("[data-nav]").forEach((el) => {
    el.addEventListener("click", async () => {
      const nav = (el as HTMLElement).dataset.nav!;
      if (nav === "rooms" || nav === "dashboard" || nav === "files" || nav === "settings") {
        view = nav as typeof view;
        openRoomId = null;
        openAccountTabId = null;
        await render();
      }
    });
  });
  app.querySelectorAll("[data-account-tab]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.accountTab!;
    await openAccountTab(id);
  }));
  app.querySelectorAll("[data-add-account]").forEach((el) => el.addEventListener("click", () => openAccountModal()));
  app.querySelectorAll("[data-login]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.login!;
    await openAccountTab(id);
  }));
  app.querySelectorAll("[data-checklogin]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.checklogin!;
    try {
      const st = await invoke<{ logged_in: boolean }>("check_login", { id });
      loginState[id] = st.logged_in;
      if (st.logged_in) {
        toast("Login terdeteksi.");
        await refreshQuota(id);
      } else {
        toast("Belum login — selesaikan login di tab akun itu.");
      }
      await render();
    } catch (e) { toast(`Cek login gagal: ${e}`); }
  }));
  app.querySelectorAll("[data-quota]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.quota!;
    await refreshQuota(id);
    await render();
  }));
  app.querySelectorAll("[data-rename]").forEach((el) => el.addEventListener("click", () => {
    const id = (el as HTMLElement).dataset.rename!;
    openRenameModal(id);
  }));
  app.querySelectorAll("[data-remove]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.remove!;
    const acc = accounts.find((a) => a.id === id);
    if (!confirm(`Hapus ${acc?.display_name ?? "akun"}? Profil WebView2-nya (cookie) ikut terhapus.`)) return;
    try {
      await invoke("remove_account", { id });
      if (openAccountTabId === id) { openAccountTabId = null; view = "dashboard"; }
      await refreshAll(); await render(); toast("Akun dihapus.");
    }
    catch (e) { toast(`Gagal menghapus: ${e}`); }
  }));
  app.querySelectorAll("[data-add-room]").forEach((el) => el.addEventListener("click", () => openRoomModal()));
  app.querySelectorAll("[data-open-room]").forEach((el) => el.addEventListener("click", async () => {
    openRoomId = (el as HTMLElement).dataset.openRoom!;
    view = "chat";
    await render();
  }));
  app.querySelectorAll("[data-edit-room]").forEach((el) => el.addEventListener("click", () => {
    openRoomModal((el as HTMLElement).dataset.editRoom!);
  }));
  app.querySelectorAll("[data-delete-room]").forEach((el) => el.addEventListener("click", async () => {
    const id = (el as HTMLElement).dataset.deleteRoom!;
    if (!confirm("Hapus room ini beserta transkripnya?")) return;
    try { await invoke("delete_room", { id }); await refreshAll(); await render(); }
    catch (e) { toast(`Gagal menghapus room: ${e}`); }
  }));
  app.querySelectorAll("[data-reply]").forEach((el) => el.addEventListener("click", async () => {
    const accountId = (el as HTMLElement).dataset.reply!;
    const text = (el as HTMLElement).dataset.replyText ?? "";
    replyTo = { accountId, text };
    await render();
  }));
  app.querySelectorAll("[data-cancel-reply]").forEach((el) => el.addEventListener("click", async () => {
    replyTo = null;
    await render();
  }));
  app.querySelectorAll("[data-approve]").forEach((el) => el.addEventListener("click", async () => {
    const d = (el as HTMLElement).dataset;
    const item = pendingApprovals.find((p) => p.approval.approval_id === d.approve && p.accountId === d.account);
    if (!item) return;
    pendingApprovals = pendingApprovals.filter((p) => p !== item);
    try {
      await invoke("decide_approval", { input: { room_id: item.roomId, account_id: item.accountId, approval_id: item.approval.approval_id, decision: d.decision! } });
      toast("Keputusan dikirim — streaming dilanjutkan.");
    } catch (e) { toast(`Gagal mengirim keputusan: ${e}`); }
    await refreshAll();
    await render();
  }));
  app.querySelectorAll("[data-open-file]").forEach((el) => el.addEventListener("click", async () => {
    const path = (el as HTMLElement).dataset.openFile!;
    try { await invoke("open_file_location", { path }); } catch (e) { toast(`Gagal membuka: ${e}`); }
  }));
  app.querySelectorAll("[data-toggle-theme]").forEach((el) => el.addEventListener("click", async () => {
    settings.dark_theme = !settings.dark_theme;
    applyTheme();
    try { await invoke("save_settings", { settings }); } catch (e) { console.error(e); }
    await render();
  }));
  app.querySelectorAll("[data-toggle-updatenotif]").forEach((el) => el.addEventListener("click", async () => {
    settings.update_notifications_enabled = !settings.update_notifications_enabled;
    try { await invoke("save_settings", { settings }); } catch (e) { console.error(e); }
    await render();
  }));
  app.querySelectorAll("[data-check-update]").forEach((el) => el.addEventListener("click", async () => {
    const out = document.getElementById("update-result");
    if (out) out.textContent = "Memeriksa…";
    try {
      const r = await invoke<{ status: string; version?: string; download_url?: string; asset_name?: string; reason?: string }>("check_update");
      if (r.status === "available") {
        if (out) out.textContent = `Update tersedia: v${r.version}. Mengunduh installer…`;
        if (r.download_url && r.asset_name) {
          const path = await invoke<string>("download_update", { url: r.download_url, assetName: r.asset_name });
          if (out) out.textContent = `Installer diunduh ke ${path} — installer sedang dibuka.`;
          toast("Installer update sedang dibuka.");
        }
      } else if (r.status === "up_to_date") {
        if (out) out.textContent = `Sudah memakai versi terbaru (rilis terbaru v${r.version ?? "?"}).`;
      } else if (r.status === "disabled") {
        if (out) out.textContent = "Notifikasi update dimatikan.";
      } else {
        if (out) out.textContent = `Cek update gagal: ${r.reason ?? "tidak diketahui"}`;
      }
    } catch (e) {
      if (out) out.textContent = `Cek update gagal: ${e}`;
    }
  }));
}

async function refreshQuota(id: string) {
  quotaByAccount[id] = "loading";
  try {
    const res = await invoke<Outcome<AccountStatus>>("refresh_quota", { id });
    const ok = outcomeOk(res);
    if (ok !== null) {
      quotaByAccount[id] = ok;
      // v1.0.25: tahap auth gagal tetap diberi tahu lewat toast juga.
      if (ok.token_diagnostic?.stage === "auth") toast("Sesi kedaluwarsa — login ulang akun itu (lihat Diagnostik di kartu akun).");
    }
    else if ("NeedsAuth" in res) { quotaByAccount[id] = "error"; toast("Sesi kedaluwarsa — login ulang akun itu."); }
    else { quotaByAccount[id] = "error"; }
  } catch {
    quotaByAccount[id] = "error";
  }
}

function modal(html: string): HTMLElement {
  const back = document.createElement("div");
  back.className = "modal-backdrop";
  back.innerHTML = `<div class="modal">${html}</div>`;
  back.addEventListener("click", (e) => { if (e.target === back) back.remove(); });
  document.body.appendChild(back);
  return back;
}

function openAccountModal() {
  const back = modal(`
    <h3>Tambah akun</h3>
    <label>Nama tampil (boleh diubah nanti)</label>
    <input id="m-name" placeholder="mis. Dhy" />
    <div class="row"><button class="ghost" id="m-cancel">Batal</button><button id="m-ok">Tambah</button></div>`);
  back.querySelector("#m-cancel")!.addEventListener("click", () => back.remove());
  back.querySelector("#m-ok")!.addEventListener("click", async () => {
    const name = (back.querySelector("#m-name") as HTMLInputElement).value;
    try {
      const acc = await invoke<Account>("add_account", { displayName: name });
      back.remove();
      await refreshAll();
      await openAccountTab(acc.id);
      toast("Akun ditambah — login di tab yang terbuka.");
    } catch (e) { toast(`Gagal menambah akun: ${e}`); }
  });
}

function openRenameModal(id: string) {
  const acc = accounts.find((a) => a.id === id);
  if (!acc) return;
  const back = modal(`
    <h3>Ganti nama akun</h3>
    <label>Nama tampil</label>
    <input id="m-name" value="${esc(acc.display_name)}" />
    <div class="row"><button class="ghost" id="m-cancel">Batal</button><button id="m-ok">Simpan</button></div>`);
  back.querySelector("#m-cancel")!.addEventListener("click", () => back.remove());
  back.querySelector("#m-ok")!.addEventListener("click", async () => {
    const name = (back.querySelector("#m-name") as HTMLInputElement).value;
    try {
      await invoke("rename_account", { id, displayName: name });
      back.remove();
      await refreshAll();
      await render();
    } catch (e) { toast(`Gagal mengganti nama: ${e}`); }
  });
}

function openRoomModal(roomId?: string) {
  const room = roomId ? rooms.find((r) => r.id === roomId) : undefined;
  const loggedIn = accounts.filter((a) => loginState[a.id]);
  const memberOptions = accounts.map((a) => {
    const sel = room?.members.find((m) => m.account_id === a.id);
    const mark = loginState[a.id] ? "" : " (belum login)";
    return `<div class="member-row">
      <input type="checkbox" data-member="${a.id}" ${sel ? "checked" : ""} />
      <select disabled><option>${esc(a.display_name)}${mark}</option></select>
      <input data-role="${a.id}" placeholder="Peran (opsional)" value="${esc(sel?.role ?? "")}" />
    </div>`;
  }).join("");
  const back = modal(`
    <h3>${room ? "Edit room" : "Buat room"}</h3>
    <label>Nama room</label>
    <input id="m-name" value="${esc(room?.name ?? "")}" placeholder="mis. Sosmed" />
    <label>Topik (opsional, maks 500 karakter)</label>
    <textarea id="m-topic" rows="2">${esc(room?.topic ?? "")}</textarea>
    <label>Anggota + peran (ditentukan admin, boleh kosong)</label>
    ${memberOptions || "<p class='hint'>Belum ada akun — tambah akun dulu di Dashboard.</p>"}
    ${loggedIn.length === 0 && accounts.length > 0 ? "<p class='hint'>Belum ada akun yang login — anggota yang belum login akan gagal saat round berjalan.</p>" : ""}
    <div class="row"><button class="ghost" id="m-cancel">Batal</button><button id="m-ok">${room ? "Simpan" : "Buat room"}</button></div>`);
  back.querySelector("#m-cancel")!.addEventListener("click", () => back.remove());
  back.querySelector("#m-ok")!.addEventListener("click", async () => {
    const name = (back.querySelector("#m-name") as HTMLInputElement).value;
    const topic = (back.querySelector("#m-topic") as HTMLTextAreaElement).value;
    const members: { account_id: string; role: string }[] = [];
    back.querySelectorAll<HTMLInputElement>("[data-member]").forEach((cb) => {
      if (!cb.checked) return;
      const role = (back.querySelector(`[data-role="${cb.dataset.member}"]`) as HTMLInputElement)?.value ?? "";
      members.push({ account_id: cb.dataset.member!, role });
    });
    try {
      if (room) {
        await invoke("update_room", { id: room.id, name, topic, members });
      } else {
        await invoke("create_room", { name, topic, members });
      }
      back.remove();
      await refreshAll();
      await render();
    } catch (e) { toast(`Gagal menyimpan room: ${e}`); }
  });
}

// Event relay dari Rust.
async function wireEvents() {
  await listen<{ room_id: string; account_id: string; text: string }>("relay-progress", (ev) => {
    const key = `${ev.payload.room_id}:${ev.payload.account_id}`;
    streamingByAccount[key] = ev.payload.text;
    typingAccounts.add(ev.payload.account_id);
    if (view === "chat" && openRoomId === ev.payload.room_id) void render();
  });
  await listen<{ room_id: string; account_id: string; outcome: string; text?: string; reason?: string }>("relay-done", async (ev) => {
    const key = `${ev.payload.room_id}:${ev.payload.account_id}`;
    delete streamingByAccount[key];
    typingAccounts.delete(ev.payload.account_id);
    if (ev.payload.outcome === "needs_auth") toast(`${accountName(ev.payload.account_id)}: sesi kedaluwarsa — login ulang.`);
    else if (ev.payload.outcome === "fallback") toast(`${accountName(ev.payload.account_id)}: jalur native gagal — lanjut di WebView. (${ev.payload.reason ?? ""})`);
    await refreshAll();
    if (view === "chat" && openRoomId === ev.payload.room_id) await render();
    else if (view === "rooms") await render();
  });
  await listen<{ room_id: string; account_id: string; partial_text: string; approval: ApprovalRequest }>("relay-approval", async (ev) => {
    pendingApprovals = pendingApprovals.filter((p) => !(p.roomId === ev.payload.room_id && p.accountId === ev.payload.account_id));
    pendingApprovals.push({ roomId: ev.payload.room_id, accountId: ev.payload.account_id, partialText: ev.payload.partial_text, approval: ev.payload.approval });
    await refreshAll();
    if (view === "chat" && openRoomId === ev.payload.room_id) await render();
    else toast(`${accountName(ev.payload.account_id)} meminta izin di room — buka room untuk menjawab.`);
  });
  await listen<{ room_id: string; status: string }>("round-status", async (ev) => {
    await refreshAll();
    if (view === "chat" && openRoomId === ev.payload.room_id) await render();
    else if (view === "rooms") await render();
  });
}

async function main() {
  await refreshAll();
  await wireEvents();
  await render();
  // Window di-resize → posisikan ulang webview tab akun yang tampil.
  window.addEventListener("resize", () => { void layoutAccountWebview(); });
  // Cek login + token senyap untuk akun yang ada (tanpa mengganggu).
  // Paralel (v1.0.29): jalur in-page bisa menunggu muat halaman
  // belasan detik per akun bila tab belum terbuka — berurutan akan
  // membuat dashboard terasa macet.
  await Promise.all(accounts.map(async (a) => {
    try {
      const st = await invoke<{ logged_in: boolean }>("check_login", { id: a.id });
      loginState[a.id] = st.logged_in;
      if (st.logged_in) await refreshQuota(a.id);
    } catch { /* abaikan — tampilkan di dashboard */ }
  }));
  await render();
}

void main();
