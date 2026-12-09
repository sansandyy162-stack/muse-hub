//! Store JSON lokal (akun, room, setting) — file atomik (temp + rename)
//! di app data dir. Cerminkan model Android (RelayRoom / AccountStore):
//! maks 10 akun, peran per anggota ditentukan admin (teks bebas),
//! topik room opsional maks 500 karakter.

use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

pub const MAX_ACCOUNTS: usize = 10;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Account {
    pub id: String,
    pub slot: u8,
    #[serde(default)]
    pub display_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
    pub created_at_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_opened_at_ms: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RoomMember {
    /// id akun (slotId di Android).
    pub account_id: String,
    /// Peran teks bebas, ditentukan admin; boleh kosong.
    #[serde(default)]
    pub role: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranscriptEntry {
    pub id: String,
    /// id akun pengirim, atau "admin".
    pub sender: String,
    #[serde(default)]
    pub is_admin: bool,
    pub text: String,
    pub ts_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to_sender: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to_text: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PendingMessage {
    pub id: String,
    pub text: String,
    pub ts_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to_account_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to_text: Option<String>,
    /// null = aturan @mention biasa.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_account_id: Option<String>,
    /// Catatan metadata lampiran (bukan isi file — jalur native tidak
    /// punya input gambar/file).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub attachment_note: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum RoundStatus {
    Idle,
    Running,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Room {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub topic: String,
    #[serde(default)]
    pub members: Vec<RoomMember>,
    #[serde(default)]
    pub transcript: Vec<TranscriptEntry>,
    #[serde(default)]
    pub pending: Vec<PendingMessage>,
    #[serde(default)]
    pub round_status: RoundStatus,
    #[serde(default)]
    pub roles_admin_set: bool,
    pub created_at_ms: i64,
}

impl Default for RoundStatus {
    fn default() -> Self {
        RoundStatus::Idle
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Settings {
    #[serde(default = "default_true")]
    pub dark_theme: bool,
    #[serde(default = "default_true")]
    pub update_notifications_enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dismissed_version: Option<String>,
}

fn default_true() -> bool {
    true
}

impl Default for Settings {
    fn default() -> Self {
        Self { dark_theme: true, update_notifications_enabled: true, dismissed_version: None }
    }
}

pub struct Store {
    dir: PathBuf,
}

impl Store {
    pub fn new(dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(&dir);
        Self { dir }
    }

    fn path(&self, name: &str) -> PathBuf {
        self.dir.join(name)
    }

    fn read<T: for<'de> Deserialize<'de> + Default>(&self, name: &str) -> T {
        let p = self.path(name);
        match fs::read_to_string(p) {
            Ok(s) => serde_json::from_str(&s).unwrap_or_default(),
            Err(_) => T::default(),
        }
    }

    fn write<T: Serialize + ?Sized>(&self, name: &str, value: &T) -> Result<(), String> {
        let text = serde_json::to_string_pretty(value).map_err(|e| format!("Gagal serialisasi {name}: {e}"))?;
        let tmp = self.path(&format!("{name}.tmp"));
        fs::write(&tmp, text).map_err(|e| format!("Gagal menulis {name}: {e}"))?;
        fs::rename(&tmp, self.path(name)).map_err(|e| format!("Gagal menyimpan {name}: {e}"))?;
        Ok(())
    }

    pub fn accounts(&self) -> Vec<Account> {
        self.read::<Vec<Account>>("accounts.json")
    }
    pub fn save_accounts(&self, v: &[Account]) -> Result<(), String> {
        self.write("accounts.json", v)
    }
    pub fn rooms(&self) -> Vec<Room> {
        self.read::<Vec<Room>>("rooms.json")
    }
    pub fn save_rooms(&self, v: &[Room]) -> Result<(), String> {
        self.write("rooms.json", v)
    }
    pub fn settings(&self) -> Settings {
        self.read::<Settings>("settings.json")
    }
    pub fn save_settings(&self, v: &Settings) -> Result<(), String> {
        self.write("settings.json", v)
    }
}

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Nama tampil anggota: nama akun > "Akun N" (nomor slot).
pub fn member_names(room: &Room, accounts: &[Account]) -> std::collections::HashMap<String, String> {
    let mut out = std::collections::HashMap::new();
    for m in &room.members {
        let name = accounts
            .iter()
            .find(|a| a.id == m.account_id)
            .map(|a| {
                if a.display_name.trim().is_empty() {
                    format!("Akun {}", a.slot)
                } else {
                    a.display_name.clone()
                }
            })
            .unwrap_or_else(|| "Akun ?".to_string());
        out.insert(m.account_id.clone(), name);
    }
    out
}
