//! Muse Hub Windows — Tauri 2 app.
//!
//! Perintah (command) di sini adalah satu-satunya jembatan frontend.
//! Semua akses file store diserialisasi lewat `store_lock`.
//! Cookie/token TIDAK PERNAH di-log.

mod cookies;
mod protocol;
mod relay;
mod store;
mod update;

use protocol::{ApprovalRequest, Outcome};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::Mutex as StdMutex;
use store::{Account, Room, RoomMember, Settings, Store, TranscriptEntry};
use tauri::{AppHandle, Emitter, Manager, State};

pub struct AppState {
    pub http: reqwest::Client,
    pub auth: protocol::AuthState,
    pub store_lock: tokio::sync::Mutex<()>,
    pub rounds_running: StdMutex<HashSet<String>>,
    pub pending_approvals: StdMutex<HashMap<String, ApprovalRequest>>,
}

pub(crate) fn store(app: &AppHandle) -> Store {
    let dir = app
        .path()
        .app_data_dir()
        .unwrap_or_else(|_| std::env::temp_dir().join("muse-hub"));
    Store::new(dir)
}

fn slot_label(n: u8) -> String {
    format!("Akun {n}")
}

// ---------------------------------------------------------------------------
// Akun
// ---------------------------------------------------------------------------

#[tauri::command]
async fn list_accounts(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>) -> Result<Vec<Account>, String> {
    let _g = state.store_lock.lock().await;
    Ok(store(&app).accounts())
}

#[tauri::command]
async fn add_account(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, display_name: String) -> Result<Account, String> {
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let mut accounts = st.accounts();
    if accounts.len() >= store::MAX_ACCOUNTS {
        return Err(format!("Maksimal {} akun", store::MAX_ACCOUNTS));
    }
    let used: HashSet<u8> = accounts.iter().map(|a| a.slot).collect();
    let slot = (1..=store::MAX_ACCOUNTS as u8).find(|s| !used.contains(s)).ok_or("Tidak ada slot kosong")?;
    let name = display_name.trim().to_string();
    let acc = Account {
        id: uuid::Uuid::new_v4().to_string(),
        slot,
        display_name: if name.is_empty() { slot_label(slot) } else { name },
        email: None,
        created_at_ms: store::now_ms(),
        last_opened_at_ms: None,
    };
    accounts.push(acc.clone());
    st.save_accounts(&accounts)?;
    Ok(acc)
}

#[tauri::command]
async fn rename_account(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, id: String, display_name: String) -> Result<Account, String> {
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let mut accounts = st.accounts();
    let acc = accounts.iter_mut().find(|a| a.id == id).ok_or("Akun tidak ditemukan")?;
    let name = display_name.trim().to_string();
    if name.is_empty() {
        return Err("Nama tidak boleh kosong".to_string());
    }
    acc.display_name = name;
    let out = acc.clone();
    st.save_accounts(&accounts)?;
    Ok(out)
}

#[tauri::command]
async fn remove_account(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, id: String) -> Result<(), String> {
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let mut accounts = st.accounts();
    let pos = accounts.iter().position(|a| a.id == id).ok_or("Akun tidak ditemukan")?;
    accounts.remove(pos);
    st.save_accounts(&accounts)?;
    // Akun keluar dari semua room.
    let mut rooms = st.rooms();
    for room in rooms.iter_mut() {
        room.members.retain(|m| m.account_id != id);
    }
    st.save_rooms(&rooms)?;
    // Tutup child webview tab-nya + hapus profil WebView2 (cookie ikut terhapus).
    cookies::close_account_webview(&app, &id);
    let dir = cookies::profile_dir(&app, &id);
    let _ = std::fs::remove_dir_all(dir);
    Ok(())
}

/// Buka tab akun ini di SATU main window (child webview menempel di
/// main window, data_directory sendiri per akun). Bila tab sudah ada,
/// tampilkan lagi + posisikan ulang di rect area konten.
#[tauri::command]
async fn open_account_tab(app: AppHandle, id: String, rect: cookies::WebviewRect) -> Result<(), String> {
    cookies::show_account_tab(&app, &id, &rect).await
}

/// Sembunyikan semua child webview akun (pindah ke tab non-akun).
#[tauri::command]
async fn hide_account_webviews(app: AppHandle) -> Result<(), String> {
    cookies::hide_account_webviews(&app);
    Ok(())
}

/// Posisikan ulang child webview akun (window di-resize / setelah render).
#[tauri::command]
async fn layout_account_webview(app: AppHandle, id: String, rect: cookies::WebviewRect) -> Result<(), String> {
    cookies::layout_account_webview(&app, &id, &rect)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LoginStatus {
    pub logged_in: bool,
}

#[tauri::command]
async fn check_login(app: AppHandle, id: String) -> LoginStatus {
    LoginStatus { logged_in: cookies::has_muse_cookie(&app, &id).await }
}

#[tauri::command]
async fn refresh_quota(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, id: String) -> Result<Outcome<protocol::AccountStatus>, String> {
    // v1.0.25: kegagalan cookie pun dikembalikan sebagai AccountStatus
    // berisi TokenDiagnostic (stage "cookie"), BUKAN FallbackWebView —
    // supaya dashboard bisa menampilkan ALASAN spesifik di bawah
    // "Token: belum terbaca", bukan sekadar error generik.
    // Pesan error cookie TIDAK mengandung nilai cookie (cookies.rs).
    let cookie = match cookies::read_cookie_header(&app, &id).await {
        Ok(c) => c,
        Err(e) => {
            return Ok(Outcome::ok(protocol::AccountStatus {
                quota_text: None,
                quota_percent: None,
                quota_detail: None,
                token_diagnostic: Some(protocol::TokenDiagnostic {
                    stage: "cookie".to_string(),
                    reason: format!("Cookie akun gagal dibaca: {e}"),
                    shape: None,
                }),
            }));
        }
    };
    // Urutan fallback (v1.0.29): jalur POST dulu — murah dan cepat;
    // bila Muse memulihkan action-nya, jalur ini langsung bekerja.
    // Bila POST gagal (terbukti mati untuk Elio: HTTP 409 "Server
    // Action unavailable." sejak 9 Des), coba jalur in-page
    // (`cookies::fetch_quota_in_page`): baca token dari DALAM tab
    // WebView akun via pemindai Turbopack + pemanggil action di
    // halaman (pola ldjx7). Jalur POST + discovery dipertahankan
    // sebagai percobaan pertama, bukan dihapus.
    let outcome = protocol::fetch_account_status(&state.auth, &state.http, &cookie).await;
    let status = match &outcome {
        Outcome::Ok(s) => s,
        _ => return Ok(outcome),
    };
    if status.quota_detail.is_some() {
        return Ok(outcome);
    }
    let post_diag = status.token_diagnostic.clone();
    let inpage = cookies::fetch_quota_in_page(&app, &id).await;
    if inpage.quota_detail.is_some() {
        return Ok(Outcome::ok(inpage));
    }
    // Kedua jalur gagal — gabungkan alasan ke satu diagnostik tahap
    // "inpage" supaya user melaporkan satu teks yang lengkap.
    let post_reason = post_diag
        .as_ref()
        .map(|d| d.reason.as_str())
        .unwrap_or("jalur POST gagal tanpa alasan");
    let inpage_diag = inpage.token_diagnostic.clone().unwrap_or(protocol::TokenDiagnostic {
        stage: "inpage".to_string(),
        reason: "jalur in-page gagal tanpa alasan".to_string(),
        shape: None,
    });
    Ok(Outcome::ok(protocol::AccountStatus {
        quota_text: None,
        quota_percent: None,
        quota_detail: None,
        token_diagnostic: Some(protocol::TokenDiagnostic {
            stage: "inpage".to_string(),
            reason: format!("POST gagal ({}); jalur in-page juga gagal: {}", post_reason, inpage_diag.reason),
            shape: inpage_diag.shape,
        }),
    }))
}

// ---------------------------------------------------------------------------
// Room
// ---------------------------------------------------------------------------

#[tauri::command]
async fn list_rooms(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>) -> Result<Vec<Room>, String> {
    let _g = state.store_lock.lock().await;
    Ok(store(&app).rooms())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MemberInput {
    pub account_id: String,
    #[serde(default)]
    pub role: String,
}

#[tauri::command]
async fn create_room(
    app: AppHandle,
    state: State<'_, std::sync::Arc<AppState>>,
    name: String,
    topic: String,
    members: Vec<MemberInput>,
) -> Result<Room, String> {
    let name = name.trim().to_string();
    if name.is_empty() {
        return Err("Nama room tidak boleh kosong".to_string());
    }
    if members.is_empty() {
        return Err("Room butuh minimal 1 anggota".to_string());
    }
    if members.len() > store::MAX_ACCOUNTS {
        return Err(format!("Maksimal {} anggota", store::MAX_ACCOUNTS));
    }
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let room = Room {
        id: uuid::Uuid::new_v4().to_string(),
        name,
        topic: topic.trim().chars().take(500).collect(),
        members: members.into_iter().map(|m| RoomMember { account_id: m.account_id, role: m.role.trim().to_string() }).collect(),
        transcript: vec![],
        pending: vec![],
        round_status: store::RoundStatus::Idle,
        roles_admin_set: true,
        created_at_ms: store::now_ms(),
    };
    let mut rooms = st.rooms();
    rooms.push(room.clone());
    st.save_rooms(&rooms)?;
    Ok(room)
}

#[tauri::command]
async fn update_room(
    app: AppHandle,
    state: State<'_, std::sync::Arc<AppState>>,
    id: String,
    name: String,
    topic: String,
    members: Vec<MemberInput>,
) -> Result<Room, String> {
    let name = name.trim().to_string();
    if name.is_empty() {
        return Err("Nama room tidak boleh kosong".to_string());
    }
    if members.is_empty() {
        return Err("Room butuh minimal 1 anggota".to_string());
    }
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let mut rooms = st.rooms();
    let room = rooms.iter_mut().find(|r| r.id == id).ok_or("Room tidak ditemukan")?;
    room.name = name;
    room.topic = topic.trim().chars().take(500).collect();
    room.members = members.into_iter().map(|m| RoomMember { account_id: m.account_id, role: m.role.trim().to_string() }).collect();
    room.roles_admin_set = true;
    let out = room.clone();
    st.save_rooms(&rooms)?;
    Ok(out)
}

#[tauri::command]
async fn delete_room(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, id: String) -> Result<(), String> {
    let _g = state.store_lock.lock().await;
    let st = store(&app);
    let mut rooms = st.rooms();
    let pos = rooms.iter().position(|r| r.id == id).ok_or("Room tidak ditemukan")?;
    rooms.remove(pos);
    st.save_rooms(&rooms)?;
    Ok(())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SendMessageInput {
    pub room_id: String,
    pub text: String,
    #[serde(default)]
    pub reply_to_account_id: Option<String>,
    #[serde(default)]
    pub reply_to_text: Option<String>,
    #[serde(default)]
    pub attachment_note: Option<String>,
    #[serde(default)]
    pub target_account_id: Option<String>,
}

/// Kirim pesan admin ke room: masuk transkrip + antrean FIFO, lalu
/// jalankan round (bila belum ada round berjalan di room ini).
#[tauri::command]
async fn send_room_message(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, input: SendMessageInput) -> Result<String, String> {
    let text = input.text.trim().to_string();
    if text.is_empty() {
        return Err("Pesan tidak boleh kosong".to_string());
    }
    let pending_id = uuid::Uuid::new_v4().to_string();
    {
        let _g = state.store_lock.lock().await;
        let st = store(&app);
        let mut rooms = st.rooms();
        let room = rooms.iter_mut().find(|r| r.id == input.room_id).ok_or("Room tidak ditemukan")?;
        room.transcript.push(TranscriptEntry {
            id: uuid::Uuid::new_v4().to_string(),
            sender: "admin".to_string(),
            is_admin: true,
            text: text.clone(),
            ts_ms: store::now_ms(),
            reply_to_sender: input.reply_to_account_id.clone(),
            reply_to_text: input.reply_to_text.clone(),
        });
        room.pending.push(store::PendingMessage {
            id: pending_id.clone(),
            text,
            ts_ms: store::now_ms(),
            reply_to_account_id: input.reply_to_account_id,
            reply_to_text: input.reply_to_text,
            target_account_id: input.target_account_id,
            attachment_note: input.attachment_note,
        });
        st.save_rooms(&rooms)?;
    }
    spawn_round_drain(app.clone(), state.inner().clone(), input.room_id.clone());
    Ok(pending_id)
}

// ---------------------------------------------------------------------------
// Round runner (paralel per anggota, stateless per giliran)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
struct RelayProgress {
    room_id: String,
    account_id: String,
    text: String,
}

#[derive(Debug, Clone, Serialize)]
struct RelayDone {
    room_id: String,
    account_id: String,
    outcome: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    reason: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
struct RelayApproval {
    room_id: String,
    account_id: String,
    partial_text: String,
    approval: ApprovalRequest,
}

#[derive(Debug, Clone, Serialize)]
struct RoundStatusEvent {
    room_id: String,
    status: String,
}

fn spawn_round_drain(app: AppHandle, state: std::sync::Arc<AppState>, room_id: String) {
    {
        let mut running = state.rounds_running.lock().unwrap();
        if !running.insert(room_id.clone()) {
            return; // Sudah ada drain berjalan untuk room ini.
        }
    }
    tauri::async_runtime::spawn(async move {
        loop {
            // Ambil pesan antrean tertua.
            let pending = {
                let _g = state.store_lock.lock().await;
                let st = store(&app);
                let mut rooms = st.rooms();
                let Some(room) = rooms.iter_mut().find(|r| r.id == room_id) else {
                    break;
                };
                if room.pending.is_empty() {
                    room.round_status = store::RoundStatus::Idle;
                    let _ = st.save_rooms(&rooms);
                    break;
                }
                room.round_status = store::RoundStatus::Running;
                let p = room.pending.remove(0);
                let _ = st.save_rooms(&rooms);
                p
            };
            let _ = app.emit("round-status", RoundStatusEvent { room_id: room_id.clone(), status: "running".to_string() });
            run_one_round(app.clone(), &state, &room_id, &pending).await;
        }
        let _ = app.emit("round-status", RoundStatusEvent { room_id: room_id.clone(), status: "idle".to_string() });
        state.rounds_running.lock().unwrap().remove(&room_id);
    });
}

async fn run_one_round(app: AppHandle, state: &std::sync::Arc<AppState>, room_id: &str, pending: &store::PendingMessage) {
    // Snapshot room + akun (tanpa lock selama jaringan berjalan).
    let (room, accounts) = {
        let _g = state.store_lock.lock().await;
        let st = store(&app);
        let rooms = st.rooms();
        let Some(room) = rooms.into_iter().find(|r| r.id == room_id) else { return };
        (room, st.accounts())
    };
    if room.members.is_empty() {
        return;
    }
    let names = store::member_names(&room, &accounts);
    let targets: Vec<String> = match &pending.target_account_id {
        Some(t) if room.members.iter().any(|m| &m.account_id == t) => vec![t.clone()],
        _ => relay::resolve_targets(&room, &pending.text, &names),
    };
    let targets: Vec<String> = targets.into_iter().take(relay::DEFAULT_MAX_TURNS).collect();

    // Channel progres -> forwarder yang emit event Tauri.
    let (progress_tx, mut progress_rx) = tokio::sync::mpsc::unbounded_channel::<RelayProgress>();
    let emit_app = app.clone();
    let forwarder = tauri::async_runtime::spawn(async move {
        while let Some(p) = progress_rx.recv().await {
            let _ = emit_app.emit("relay-progress", &p);
        }
    });

    let mut handles = Vec::new();
    for account_id in targets {
        let prompt = relay::build_turn_prompt(
            &room,
            &account_id,
            &pending.text,
            &names,
            pending.reply_to_account_id.as_deref(),
            pending.reply_to_text.as_deref(),
            pending.attachment_note.as_deref(),
        );
        let app2 = app.clone();
        let state2 = state.clone();
        let room_id2 = room_id.to_string();
        let ptx = progress_tx.clone();
        handles.push(tauri::async_runtime::spawn(async move {
            let cookie = match cookies::read_cookie_header(&app2, &account_id).await {
                Ok(c) => c,
                Err(e) => {
                    return (account_id, Outcome::<String>::fallback(format!("Tidak bisa membaca cookie akun: {e}")));
                }
            };
            let account_id_for_progress = account_id.clone();
            let mut progress = |text: &str| {
                let _ = ptx.send(RelayProgress { room_id: room_id2.clone(), account_id: account_id_for_progress.clone(), text: text.to_string() });
            };
            let outcome = protocol::send_and_stream_reply(&state2.auth, &state2.http, &cookie, &prompt, &mut progress).await;
            (account_id, outcome)
        }));
    }
    drop(progress_tx);

    for h in handles {
        let Ok((account_id, outcome)) = h.await else { continue };
        let (done, approval_event) = match &outcome {
            Outcome::Ok(text) => (
                RelayDone { room_id: room_id.to_string(), account_id: account_id.clone(), outcome: "ok".to_string(), text: Some(text.clone()), reason: None },
                None,
            ),
            Outcome::NeedsApproval { partial_text, approval } => (
                RelayDone { room_id: room_id.to_string(), account_id: account_id.clone(), outcome: "needs_approval".to_string(), text: Some(partial_text.clone()), reason: None },
                Some(RelayApproval { room_id: room_id.to_string(), account_id: account_id.clone(), partial_text: partial_text.clone(), approval: approval.clone() }),
            ),
            Outcome::NeedsAuth(reason) => (
                RelayDone { room_id: room_id.to_string(), account_id: account_id.clone(), outcome: "needs_auth".to_string(), text: None, reason: Some(reason.clone()) },
                None,
            ),
            Outcome::FallbackWebView(reason) => (
                RelayDone { room_id: room_id.to_string(), account_id: account_id.clone(), outcome: "fallback".to_string(), text: None, reason: Some(reason.clone()) },
                None,
            ),
        };
        // Simpan hasil ke transkrip + approval pending (bila ada).
        {
            let _g = state.store_lock.lock().await;
            let st = store(&app);
            let mut rooms = st.rooms();
            if let Some(room) = rooms.iter_mut().find(|r| r.id == room_id) {
                match &outcome {
                    Outcome::Ok(text) => {
                        room.transcript.push(TranscriptEntry {
                            id: uuid::Uuid::new_v4().to_string(),
                            sender: account_id.clone(),
                            is_admin: false,
                            text: text.clone(),
                            ts_ms: store::now_ms(),
                            reply_to_sender: None,
                            reply_to_text: None,
                        });
                    }
                    Outcome::NeedsApproval { partial_text, approval } => {
                        if !partial_text.trim().is_empty() {
                            room.transcript.push(TranscriptEntry {
                                id: uuid::Uuid::new_v4().to_string(),
                                sender: account_id.clone(),
                                is_admin: false,
                                text: partial_text.clone(),
                                ts_ms: store::now_ms(),
                                reply_to_sender: None,
                                reply_to_text: None,
                            });
                        }
                        if let Ok(mut map) = state.pending_approvals.lock() {
                            map.insert(format!("{room_id}:{account_id}"), approval.clone());
                        }
                    }
                    Outcome::NeedsAuth(reason) | Outcome::FallbackWebView(reason) => {
                        relay::failed_turn_entry(room, &account_id, reason);
                    }
                }
                let _ = st.save_rooms(&rooms);
            }
        }
        let _ = app.emit("relay-done", &done);
        if let Some(ev) = approval_event {
            let _ = app.emit("relay-approval", &ev);
        }
    }
    let _ = forwarder.await;
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DecideApprovalInput {
    pub room_id: String,
    pub account_id: String,
    pub approval_id: String,
    pub decision: String,
}

/// Teruskan keputusan approval user (TIDAK PERNAH auto-decide),
/// lalu lanjutkan streaming balasan.
#[tauri::command]
async fn decide_approval(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, input: DecideApprovalInput) -> Result<String, String> {
    let approval = {
        let map = state.pending_approvals.lock().map_err(|e| format!("Lock approval gagal: {e}"))?;
        map.get(&format!("{}:{}", input.room_id, input.account_id)).cloned()
    };
    let Some(approval) = approval else {
        return Err("Approval itu sudah tidak menunggu (mungkin sudah dijawab / kedaluwarsa)".to_string());
    };
    if approval.approval_id != input.approval_id {
        return Err("ID approval tidak cocok dengan yang menunggu".to_string());
    }
    {
        let mut map = state.pending_approvals.lock().map_err(|e| format!("Lock approval gagal: {e}"))?;
        map.remove(&format!("{}:{}", input.room_id, input.account_id));
    }
    let app2 = app.clone();
    let state2 = state.inner().clone();
    let room_id = input.room_id.clone();
    let account_id = input.account_id.clone();
    tauri::async_runtime::spawn(async move {
        let cookie = match cookies::read_cookie_header(&app2, &account_id).await {
            Ok(c) => c,
            Err(e) => {
                let _ = app2.emit("relay-done", RelayDone {
                    room_id: room_id.clone(),
                    account_id: account_id.clone(),
                    outcome: "fallback".to_string(),
                    text: None,
                    reason: Some(format!("Tidak bisa membaca cookie akun: {e}")),
                });
                return;
            }
        };
        let (progress_tx, mut progress_rx) = tokio::sync::mpsc::unbounded_channel::<RelayProgress>();
        let emit_app = app2.clone();
        let room_id_p = room_id.clone();
        let account_id_p = account_id.clone();
        let forwarder = tauri::async_runtime::spawn(async move {
            while let Some(p) = progress_rx.recv().await {
                let _ = emit_app.emit("relay-progress", &p);
            }
            let _ = (room_id_p, account_id_p);
        });
        let mut progress = |text: &str| {
            let _ = progress_tx.send(RelayProgress { room_id: room_id.clone(), account_id: account_id.clone(), text: text.to_string() });
        };
        let outcome = protocol::resolve_approval_and_resume(
            &state2.auth,
            &state2.http,
            &cookie,
            &input.approval_id,
            &input.decision,
            approval.message_revision,
            approval.allow_always_scope.as_deref(),
            &mut progress,
        )
        .await;
        drop(progress_tx);
        let _ = forwarder.await;
        {
            let _g = state2.store_lock.lock().await;
            let st = store(&app2);
            let mut rooms = st.rooms();
            if let Some(room) = rooms.iter_mut().find(|r| r.id == room_id) {
                match &outcome {
                    Outcome::Ok(text) => {
                        room.transcript.push(TranscriptEntry {
                            id: uuid::Uuid::new_v4().to_string(),
                            sender: account_id.clone(),
                            is_admin: false,
                            text: text.clone(),
                            ts_ms: store::now_ms(),
                            reply_to_sender: None,
                            reply_to_text: None,
                        });
                    }
                    Outcome::NeedsAuth(reason) | Outcome::FallbackWebView(reason) => {
                        relay::failed_turn_entry(room, &account_id, reason);
                    }
                    Outcome::NeedsApproval { partial_text, approval: ap2 } => {
                        if !partial_text.trim().is_empty() {
                            room.transcript.push(TranscriptEntry {
                                id: uuid::Uuid::new_v4().to_string(),
                                sender: account_id.clone(),
                                is_admin: false,
                                text: partial_text.clone(),
                                ts_ms: store::now_ms(),
                                reply_to_sender: None,
                                reply_to_text: None,
                            });
                        }
                        if let Ok(mut map) = state2.pending_approvals.lock() {
                            map.insert(format!("{room_id}:{account_id}"), ap2.clone());
                        }
                        let _ = app2.emit("relay-approval", RelayApproval {
                            room_id: room_id.clone(),
                            account_id: account_id.clone(),
                            partial_text: partial_text.clone(),
                            approval: ap2.clone(),
                        });
                    }
                }
                let _ = st.save_rooms(&rooms);
            }
        }
        let done = match &outcome {
            Outcome::Ok(text) => RelayDone { room_id: room_id.clone(), account_id: account_id.clone(), outcome: "ok".to_string(), text: Some(text.clone()), reason: None },
            Outcome::NeedsApproval { partial_text, .. } => RelayDone { room_id: room_id.clone(), account_id: account_id.clone(), outcome: "needs_approval".to_string(), text: Some(partial_text.clone()), reason: None },
            Outcome::NeedsAuth(reason) => RelayDone { room_id: room_id.clone(), account_id: account_id.clone(), outcome: "needs_auth".to_string(), text: None, reason: Some(reason.clone()) },
            Outcome::FallbackWebView(reason) => RelayDone { room_id: room_id.clone(), account_id: account_id.clone(), outcome: "fallback".to_string(), text: None, reason: Some(reason.clone()) },
        };
        let _ = app2.emit("relay-done", &done);
    });
    Ok("Keputusan approval dikirim — streaming dilanjutkan".to_string())
}

// ---------------------------------------------------------------------------
// File hasil agen (folder Downloads/Muse Hub) + Setting + Update
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadedFile {
    pub name: String,
    pub size: u64,
    pub modified_ms: i64,
    pub path: String,
}

#[tauri::command]
async fn list_downloaded_files() -> Vec<DownloadedFile> {
    let Some(base) = std::env::var_os("USERPROFILE").map(|p| std::path::PathBuf::from(p).join("Downloads").join("Muse Hub")) else {
        return vec![];
    };
    let Ok(rd) = std::fs::read_dir(&base) else {
        return vec![];
    };
    let mut out: Vec<DownloadedFile> = vec![];
    for entry in rd.flatten() {
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() {
            continue;
        }
        let modified_ms = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        out.push(DownloadedFile {
            name: entry.file_name().to_string_lossy().to_string(),
            size: meta.len(),
            modified_ms,
            path: entry.path().to_string_lossy().to_string(),
        });
    }
    out.sort_by(|a, b| b.modified_ms.cmp(&a.modified_ms));
    out
}

#[tauri::command]
async fn open_file_location(path: String) -> Result<(), String> {
    std::process::Command::new("explorer")
        .args(["/select,", &path])
        .spawn()
        .map_err(|e| format!("Gagal membuka Explorer: {e}"))?;
    Ok(())
}

#[tauri::command]
async fn get_settings(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>) -> Result<Settings, String> {
    let _g = state.store_lock.lock().await;
    Ok(store(&app).settings())
}

#[tauri::command]
async fn save_settings(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>, settings: Settings) -> Result<(), String> {
    let _g = state.store_lock.lock().await;
    store(&app).save_settings(&settings)
}

#[tauri::command]
async fn app_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateCheckOutcome {
    pub status: String, // "available" | "up_to_date" | "failed" | "disabled"
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub download_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

#[tauri::command]
async fn check_update(app: AppHandle, state: State<'_, std::sync::Arc<AppState>>) -> Result<UpdateCheckOutcome, String> {
    let settings = {
        let _g = state.store_lock.lock().await;
        store(&app).settings()
    };
    if !settings.update_notifications_enabled {
        return Ok(UpdateCheckOutcome { status: "disabled".to_string(), version: None, download_url: None, asset_name: None, reason: Some("Notifikasi update dimatikan di Setting".to_string()) });
    }
    Ok(match update::fetch_latest(&state.http).await {
        Ok(info) => {
            if update::compare_versions(&info.version, update::CURRENT_VERSION) == std::cmp::Ordering::Greater {
                UpdateCheckOutcome { status: "available".to_string(), version: Some(info.version), download_url: Some(info.download_url), asset_name: info.asset_name, reason: None }
            } else {
                UpdateCheckOutcome { status: "up_to_date".to_string(), version: Some(info.version), download_url: None, asset_name: None, reason: None }
            }
        }
        Err(e) => UpdateCheckOutcome { status: "failed".to_string(), version: None, download_url: None, asset_name: None, reason: Some(e) },
    })
}

#[tauri::command]
async fn download_update(state: State<'_, std::sync::Arc<AppState>>, url: String, asset_name: String) -> Result<String, String> {
    update::download_and_open_installer(&state.http, &url, &asset_name).await
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let http = protocol::build_http_client(30).expect("HTTP client Muse");
    tauri::Builder::default()
        .manage(std::sync::Arc::new(AppState {
            http,
            auth: protocol::AuthState::new(),
            store_lock: tokio::sync::Mutex::new(()),
            rounds_running: StdMutex::new(HashSet::new()),
            pending_approvals: StdMutex::new(HashMap::new()),
        }))
        .invoke_handler(tauri::generate_handler![
            list_accounts,
            add_account,
            rename_account,
            remove_account,
            open_account_tab,
            hide_account_webviews,
            layout_account_webview,
            check_login,
            refresh_quota,
            list_rooms,
            create_room,
            update_room,
            delete_room,
            send_room_message,
            decide_approval,
            list_downloaded_files,
            open_file_location,
            get_settings,
            save_settings,
            app_version,
            check_update,
            download_update
        ])
        .run(tauri::generate_context!())
        .expect("error while running Muse Hub");
}

#[cfg(test)]
mod arg_compat_tests {
    //! Regression guard untuk bug updater v1.0.22/v1.0.23 (laporan user
    //! 9 Des 11:54 WIB): Tauri 2 menerapkan camelCase pada argumen command
    //! top-level. Frontend (main.ts) mengirim `{ url, asset_name }`
    //! (snake_case) ke `download_update(url, asset_name)` — deserialisasi
    //! gagal: "missing required key assetName".
    //!
    //! Tauri men-generate struct argumen command dengan
    //! `#[serde(rename_all = "camelCase")]`; test di sini meniru persis
    //! perilaku itu dengan struct cermin: JSON yang dikirim frontend
    //! HARUS lolos, dan JSON lama (snake_case) HARUS gagal.
    //! Guard pendamping (statis, jalan di CI): windows/scripts/check-tauri-args.py.

    use super::*;
    use crate::cookies::WebviewRect;
    use crate::store::Settings;

    /// Cermin struct argumen `download_update(url, asset_name)` seperti
    /// yang di-generate Tauri (rename_all camelCase pada argumen top-level).
    #[derive(Debug, serde::Deserialize, PartialEq)]
    #[serde(rename_all = "camelCase")]
    struct DownloadUpdateArgs {
        url: String,
        asset_name: String,
    }

    #[derive(Debug, serde::Deserialize, PartialEq)]
    #[serde(rename_all = "camelCase")]
    struct AddAccountArgs {
        display_name: String,
    }

    #[derive(Debug, serde::Deserialize, PartialEq)]
    #[serde(rename_all = "camelCase")]
    struct RenameAccountArgs {
        id: String,
        display_name: String,
    }

    #[test]
    fn account_status_with_token_diagnostic_frontend_json_ok() {
        // v1.0.25: TokenDiagnostic menumpang di AccountStatus (struct
        // bersarang, snake_case di kedua sisi — seperti QuotaDetail).
        // JSON persis seperti yang diterima main.ts dari refresh_quota.
        let s: crate::protocol::AccountStatus = serde_json::from_str(
            r#"{"quota_text": null, "quota_percent": null, "quota_detail": null, "token_diagnostic": {"stage": "parse", "reason": "Respons action diterima tapi bentuknya tidak dikenali parser (tidak ada objek usage yang dikenal)", "shape": "obj{subscription} > subscription{usage} > usage{remainingTokens, resetEpoch}"}}"#,
        )
        .expect("AccountStatus + TokenDiagnostic frontend harus lolos");
        let d = s.token_diagnostic.expect("diagnostik harus ada");
        assert_eq!(d.stage, "parse");
        assert!(d.shape.unwrap().contains("remainingTokens"));
        // Tanpa diagnostik (token terbaca) field boleh absen.
        let s2: crate::protocol::AccountStatus = serde_json::from_str(
            r#"{"quota_text": "Terpakai 42%", "quota_percent": 58, "quota_detail": {"plan_label": "Plus", "plan_value": "Terpakai 42%"}}"#,
        )
        .expect("AccountStatus tanpa diagnostik harus lolos");
        assert!(s2.token_diagnostic.is_none());
    }

    #[test]
    fn download_update_args_frontend_json_ok() {
        // JSON persis seperti yang dikirim main.ts SETELAH perbaikan.
        let args: DownloadUpdateArgs = serde_json::from_str(
            r#"{"url": "https://github.com/x/MuseHub-1.0.24-setup.exe", "assetName": "MuseHub-1.0.24-setup.exe"}"#,
        )
        .expect("JSON frontend (camelCase) harus lolos");
        assert_eq!(args.url, "https://github.com/x/MuseHub-1.0.24-setup.exe");
        assert_eq!(args.asset_name, "MuseHub-1.0.24-setup.exe");
    }

    #[test]
    fn download_update_args_old_snake_case_json_must_fail() {
        // JSON persis seperti yang dikirim main.ts SEBELUM perbaikan
        // (v1.0.22/v1.0.23) — inilah bug yang dilaporkan user.
        // Test ini MENANGKAP bug lama: bila JSON snake_case ini berhasil
        // diparse, guard tidak ada gunanya.
        let err = serde_json::from_str::<DownloadUpdateArgs>(
            r#"{"url": "https://github.com/x/MuseHub-1.0.24-setup.exe", "asset_name": "MuseHub-1.0.24-setup.exe"}"#,
        )
        .expect_err("JSON lama (snake_case) HARUS gagal dideserialisasi");
        assert!(
            err.to_string().contains("assetName"),
            "error harus menyebut key assetName yang hilang, dapat: {err}"
        );
    }

    #[test]
    fn add_account_args_frontend_json_ok() {
        let args: AddAccountArgs =
            serde_json::from_str(r#"{"displayName": "Dhy"}"#).expect("displayName harus lolos");
        assert_eq!(args.display_name, "Dhy");
    }

    #[test]
    fn rename_account_args_frontend_json_ok() {
        let args: RenameAccountArgs = serde_json::from_str(r#"{"id": "a1", "displayName": "Elio"}"#)
            .expect("displayName harus lolos");
        assert_eq!(args.id, "a1");
        assert_eq!(args.display_name, "Elio");
    }

    #[test]
    fn nested_structs_frontend_json_ok() {
        // Field bersarang memakai nama Rust apa adanya (snake_case,
        // tanpa rename_all) — JSON persis seperti main.ts.
        let input: SendMessageInput = serde_json::from_str(
            r#"{"room_id": "r1", "text": "halo", "reply_to_account_id": null, "reply_to_text": null, "attachment_note": null, "target_account_id": null}"#,
        )
        .expect("SendMessageInput frontend harus lolos");
        assert_eq!(input.room_id, "r1");
        assert_eq!(input.text, "halo");
        let decide: DecideApprovalInput = serde_json::from_str(
            r#"{"room_id": "r1", "account_id": "a1", "approval_id": "ap1", "decision": "allow"}"#,
        )
        .expect("DecideApprovalInput frontend harus lolos");
        assert_eq!(decide.decision, "allow");
        let member: MemberInput =
            serde_json::from_str(r#"{"account_id": "a1", "role": "penulis"}"#)
                .expect("MemberInput frontend harus lolos");
        assert_eq!(member.role, "penulis");
        let settings: Settings = serde_json::from_str(
            r#"{"dark_theme": true, "update_notifications_enabled": true, "dismissed_version": null}"#,
        )
        .expect("Settings frontend harus lolos");
        assert!(settings.dark_theme);
        assert!(settings.update_notifications_enabled);
        let rect: WebviewRect =
            serde_json::from_str(r#"{"x": 0, "y": 80, "width": 1180, "height": 680}"#)
                .expect("WebviewRect frontend harus lolos");
        assert_eq!(rect.width, 1180.0);
        assert_eq!(rect.y, 80.0);
    }
}
