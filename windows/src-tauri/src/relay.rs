//! Mesin relay Agent Hub — port logika MURNI RelayEngine Android
//! (R2 + paralel v1.0.13, tanpa leader, tanpa memori room):
//! - TIDAK ADA chatId native. Relay STATELESS: tiap giliran = koneksi
//!   Noise baru -> subscribe -> kirim prompt (brief + ringkasan +
//!   transkrip terakhir + pesan baru) -> terima balasan -> tutup.
//! - 1 round = SATU siaran ke semua anggota sekaligus (paralel,
//!   satu task per anggota, masing-masing jalur stateless sendiri).
//! - @mention: `@all` -> semua; `@Nama` -> hanya yang disebut;
//!   tanpa mention yang cocok -> semua (broadcast).
//! - Antrean FIFO: pesan admin masuk antrean per room; round
//!   memproses antrean satu pesan dalam satu waktu per room.
//! - Lampiran: jalur native TIDAK punya input gambar/file — prompt
//!   hanya membawa catatan metadata (ikut Android v1.0.20).

use crate::protocol;
use crate::store::{Room, TranscriptEntry};
use std::collections::{HashMap, HashSet};

pub const MAX_CONTEXT_CHARS: usize = 12_000;
pub const ROLLOVER_TAIL_ENTRIES: usize = 5;
pub const DEFAULT_MAX_TURNS: usize = 10;

/// True bila teks mengandung "@nama" (case-insensitive) dengan batas
/// kata setelahnya ("@Budi" tidak cocok dengan "@Budiman"; "@all"
/// tidak cocok dengan "@allow").
pub fn contains_mention(text: &str, name: &str) -> bool {
    let low_text = text.to_lowercase();
    let needle = format!("@{}", name.to_lowercase());
    let mut start = 0usize;
    while let Some(idx) = low_text[start..].find(&needle) {
        let abs = start + idx;
        let after = low_text[abs + needle.len()..].chars().next();
        let boundary = match after {
            None => true,
            Some(c) => !(c.is_alphanumeric() || c == '_'),
        };
        if boundary {
            return true;
        }
        start = abs + needle.len();
    }
    false
}

/// Target giliran dari pesan admin (ikut RelayEngine Android):
/// `@all` -> semua; `@Nama`/`@slotId` -> yang cocok; tanpa mention
/// yang cocok -> semua (broadcast).
pub fn resolve_targets(
    room: &Room,
    admin_message: &str,
    names: &HashMap<String, String>,
) -> Vec<String> {
    if contains_mention(admin_message, "all") {
        return room.members.iter().map(|m| m.account_id.clone()).collect();
    }
    let mut targets: Vec<String> = Vec::new();
    for m in &room.members {
        let name = names.get(&m.account_id).cloned().unwrap_or_default();
        // Nama tampil, nama depan, dan id akun semuanya bisa di-mention.
        let first = name.split_whitespace().next().unwrap_or("").to_string();
        if (!name.is_empty() && contains_mention(admin_message, &name))
            || (!first.is_empty() && first != name && contains_mention(admin_message, &first))
            || contains_mention(admin_message, &m.account_id)
        {
            targets.push(m.account_id.clone());
        }
    }
    if targets.is_empty() {
        return room.members.iter().map(|m| m.account_id.clone()).collect();
    }
    targets
}

pub fn effective_role(role: &str) -> String {
    role.trim().to_string()
}

fn needs_rollover(room: &Room) -> bool {
    let total: usize = room.transcript.iter().map(|e| e.text.len()).sum();
    total > MAX_CONTEXT_CHARS
}

fn build_rollover_summary(room: &Room, names: &HashMap<String, String>) -> String {
    // Ringkasan konteks rollover (Android: RelayRoomManager
    // .buildRolloverSummary): jumlah entri + pesan pertama sebagai
    // jangkar + 5 entri terakhir sudah ikut di tail prompt.
    let first = room.transcript.first().map(|e| {
        let who = if e.is_admin { "Admin".to_string() } else { names.get(&e.sender).cloned().unwrap_or_else(|| e.sender.clone()) };
        format!("- {who}: {}", e.text.chars().take(300).collect::<String>())
    });
    let mut out = format!("Ringkasan konteks ({} pesan sejauh ini", room.transcript.len());
    if let Some(f) = first {
        out.push_str(" — pesan pertama:\n");
        out.push_str(&f);
    } else {
        out.push('.');
    }
    out
}

/// Konteks anggota (port memberPromptContext Android).
pub fn member_prompt_context(room: &Room, account_id: &str, names: &HashMap<String, String>) -> String {
    let member = match room.members.iter().find(|m| m.account_id == account_id) {
        Some(m) => m,
        None => return String::new(),
    };
    let my_role = effective_role(&member.role);
    let others = room
        .members
        .iter()
        .filter(|m| m.account_id != account_id)
        .map(|m| {
            let role = effective_role(&m.role);
            let label = if role.is_empty() { String::new() } else { format!(" ({role})") };
            format!("{}{}", names.get(&m.account_id).cloned().unwrap_or_else(|| m.account_id.clone()), label)
        })
        .collect::<Vec<_>>()
        .join(", ");
    let tail = room.transcript.iter().rev().take(30).collect::<Vec<_>>().into_iter().rev();
    let history = tail
        .map(|e| {
            let who = if e.is_admin { "Admin".to_string() } else { names.get(&e.sender).cloned().unwrap_or_else(|| e.sender.clone()) };
            format!("- {who}: {}", e.text.chars().take(300).collect::<String>())
        })
        .collect::<Vec<_>>()
        .join("\n");
    let mut out = format!("Kamu berada di room relay \"{}\".\n", room.name);
    if !room.topic.trim().is_empty() {
        out.push_str(&format!("Topik room: {}\n", room.topic));
    }
    if !my_role.is_empty() {
        out.push_str(&format!("Peranmu: {my_role}. Kerjakan sesuai peranmu — "));
    } else {
        out.push_str("Kamu belum punya peran tetap di room ini — jawab dari konteks percakapan dan topik room. ");
    }
    out.push_str("Jawabanmu dibaca bersama jawaban anggota lain yang bekerja paralel di bidangnya masing-masing; jangan menunggu mereka.\n");
    out.push_str(&format!("Anggota lain: {others}.\n"));
    if !history.is_empty() {
        out.push_str("Riwayat room sejauh ini:\n");
        out.push_str(&history);
    } else {
        out.push_str("Belum ada riwayat — kamu giliran pertama setelah brief.");
    }
    out
}

/// Prompt satu giliran (port buildTurnPrompt Android).
pub fn build_turn_prompt(
    room: &Room,
    account_id: &str,
    admin_message: &str,
    names: &HashMap<String, String>,
    reply_to_account_id: Option<&str>,
    reply_to_text: Option<&str>,
    attachment_note: Option<&str>,
) -> String {
    let context = if needs_rollover(room) {
        let member = match room.members.iter().find(|m| m.account_id == account_id) {
            Some(m) => m,
            None => return String::new(),
        };
        let my_role = effective_role(&member.role);
        let others = room
            .members
            .iter()
            .filter(|m| m.account_id != account_id)
            .map(|m| {
                let role = effective_role(&m.role);
                let label = if role.is_empty() { String::new() } else { format!(" ({role})") };
                format!("{}{}", names.get(&m.account_id).cloned().unwrap_or_else(|| m.account_id.clone()), label)
            })
            .collect::<Vec<_>>()
            .join(", ");
        let tail = room.transcript.iter().rev().take(ROLLOVER_TAIL_ENTRIES).collect::<Vec<_>>().into_iter().rev();
        let tail_text = tail
            .map(|e| {
                let who = if e.is_admin { "Admin".to_string() } else { names.get(&e.sender).cloned().unwrap_or_else(|| e.sender.clone()) };
                format!("- {who}: {}", e.text.chars().take(300).collect::<String>())
            })
            .collect::<Vec<_>>()
            .join("\n");
        let mut s = format!("Kamu berada di room relay \"{}\" (lanjutan setelah rollover).\n", room.name);
        if !room.topic.trim().is_empty() {
            s.push_str(&format!("Topik room: {}\n", room.topic));
        }
        if !my_role.is_empty() {
            s.push_str(&format!("Peranmu: {my_role}. Kerjakan sesuai peranmu — "));
        } else {
            s.push_str("Kamu belum punya peran tetap di room ini — jawab dari konteks percakapan dan topik room. ");
        }
        s.push_str("Jawabanmu dibaca bersama jawaban anggota lain yang bekerja paralel di bidangnya masing-masing; jangan menunggu mereka.\n");
        s.push_str(&format!("Anggota lain: {others}.\n"));
        s.push_str(&build_rollover_summary(room, names));
        s.push_str("\nPercakapan terakhir:\n");
        s.push_str(&tail_text);
        s
    } else {
        member_prompt_context(room, account_id, names)
    };
    let mut out = context;
    if let (Some(rt_id), Some(rt_text)) = (reply_to_account_id, reply_to_text) {
        if !rt_text.trim().is_empty() {
            let replied_name = names.get(rt_id).cloned().unwrap_or_else(|| rt_id.to_string());
            out.push_str(&format!(
                "\nKonteks balasan: Admin membalas pesan {replied_name}: \"{rt_text}\" — jawab balasan itu secara langsung; kamu satu-satunya anggota yang dituju kali ini.\n"
            ));
        }
    }
    if let Some(note) = attachment_note {
        if !note.trim().is_empty() {
            out.push_str(&format!(
                "\nCatatan lampiran: {note}. (Batas: jalur native tidak punya input gambar/file — agen hanya diberi tahu metadata lampiran, bukan isinya.)\n"
            ));
        }
    }
    out.push_str("\nPesan baru dari Admin:\n");
    out.push_str(admin_message);
    out
}

/// Hasil satu giliran anggota (untuk transcript + event UI).
pub struct TurnResult {
    pub account_id: String,
    pub outcome: protocol::Outcome<String>,
}

pub fn failed_turn_entry(room: &mut Room, account_id: &str, reason: &str) {
    room.transcript.push(TranscriptEntry {
        id: uuid::Uuid::new_v4().to_string(),
        sender: account_id.to_string(),
        is_admin: false,
        text: format!("⚠ Giliran gagal via jalur native ({reason}) — buka WebView akun ini untuk melanjutkan manual."),
        ts_ms: crate::store::now_ms(),
        reply_to_sender: None,
        reply_to_text: None,
    });
}

/// Kumpulan id approval yang sudah di-decide (jalur resume) — dipakai
/// pemanggil untuk membedakan approval baru dari yang sudah dijawab.
pub type IgnoredApprovals = HashSet<String>;
