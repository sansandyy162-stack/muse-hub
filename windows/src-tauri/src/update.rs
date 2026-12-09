//! Cek update Windows — cerminkan UpdateChecker Android:
//! baca API rilis publik yang sama
//! `https://api.github.com/repos/sansandyy162-stack/muse-hub/releases/latest`,
//! pilih aset installer WINDOWS secara eksplisit berdasarkan ekstensi
//! (`.exe` — cerminkan filter `.apk` Android). Cara manual (unduh +
//! buka installer) adalah default; TANPA plugin updater Tauri
//! (butuh signing untuk update otomatis yang aman).

use serde::{Deserialize, Serialize};

pub const API_URL: &str = "https://api.github.com/repos/sansandyy162-stack/muse-hub/releases/latest";
pub const CURRENT_VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateInfo {
    pub version: String,
    /// URL download aset installer Windows (.exe), atau html_url release.
    pub download_url: String,
    pub asset_name: Option<String>,
}

/// Bandingkan dua string versi per segmen angka (port UpdateChecker).
pub fn compare_versions(a: &str, b: &str) -> std::cmp::Ordering {
    fn normalize(v: &str) -> Vec<u64> {
        let mut s = v.trim().trim_start_matches(['v', 'V']).to_string();
        if let Some(i) = s.find('-') {
            s.truncate(i);
        }
        if let Some(i) = s.find('+') {
            s.truncate(i);
        }
        if s.is_empty() {
            return vec![];
        }
        s.split('.').map(|seg| seg.chars().filter(|c| c.is_ascii_digit()).collect::<String>().parse::<u64>().unwrap_or(0)).collect()
    }
    let x = normalize(a);
    let y = normalize(b);
    let n = x.len().max(y.len());
    for i in 0..n {
        let diff = x.get(i).copied().unwrap_or(0) as i64 - y.get(i).copied().unwrap_or(0) as i64;
        if diff != 0 {
            return diff.cmp(&0);
        }
    }
    std::cmp::Ordering::Equal
}

/// Satu panggilan jaringan ke API GitHub. Err = segala kegagalan.
pub async fn fetch_latest(client: &reqwest::Client) -> Result<UpdateInfo, String> {
    let resp = client
        .get(API_URL)
        .header("Accept", "application/vnd.github+json")
        .send()
        .await
        .map_err(|e| format!("Cek update gagal (jaringan): {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Cek update gagal (HTTP {})", resp.status()));
    }
    let json: serde_json::Value = resp.json().await.map_err(|e| format!("Respons update bukan JSON: {e}"))?;
    let raw_tag = json.get("tag_name").and_then(|v| v.as_str()).unwrap_or("").trim();
    if raw_tag.is_empty() {
        return Err("Rilis terbaru tidak punya tag_name".to_string());
    }
    let version = raw_tag.trim_start_matches(['v', 'V']).to_string();
    let mut download_url = String::new();
    let mut asset_name: Option<String> = None;
    if let Some(assets) = json.get("assets").and_then(|v| v.as_array()) {
        // Filter EKSPLISIT .exe — cerminkan filter .apk Android.
        // Aset .apk di rilis yang sama sengaja dilewati.
        for asset in assets {
            let name = asset.get("name").and_then(|v| v.as_str()).unwrap_or("");
            if name.to_lowercase().ends_with(".exe") {
                download_url = asset.get("browser_download_url").and_then(|v| v.as_str()).unwrap_or("").to_string();
                asset_name = Some(name.to_string());
                break;
            }
        }
    }
    if download_url.is_empty() {
        download_url = json.get("html_url").and_then(|v| v.as_str()).unwrap_or("").to_string();
    }
    if download_url.is_empty() {
        return Err("Rilis terbaru tidak punya URL unduhan".to_string());
    }
    Ok(UpdateInfo { version, download_url, asset_name })
}

/// Unduh installer ke folder Downloads pengguna, lalu buka (SmartScreen
/// akan muncul karena installer TIDAK ditandatangani — batas jujur).
pub async fn download_and_open_installer(client: &reqwest::Client, url: &str, asset_name: &str) -> Result<String, String> {
    let resp = client.get(url).send().await.map_err(|e| format!("Unduh installer gagal: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Unduh installer gagal (HTTP {})", resp.status()));
    }
    let bytes = resp.bytes().await.map_err(|e| format!("Unduh installer gagal: {e}"))?;
    let downloads = dirs_downloads().ok_or_else(|| "Folder Downloads tidak ditemukan".to_string())?;
    std::fs::create_dir_all(&downloads).map_err(|e| format!("Gagal membuat folder Downloads: {e}"))?;
    let path = downloads.join(asset_name);
    std::fs::write(&path, &bytes).map_err(|e| format!("Gagal menyimpan installer: {e}"))?;
    // Buka installer lewat shell Windows (tanpa plugin Tauri).
    std::process::Command::new("cmd")
        .args(["/C", "start", "", &path.to_string_lossy()])
        .spawn()
        .map_err(|e| format!("Gagal membuka installer: {e}"))?;
    Ok(path.to_string_lossy().to_string())
}

fn dirs_downloads() -> Option<std::path::PathBuf> {
    std::env::var_os("USERPROFILE").map(|p| std::path::PathBuf::from(p).join("Downloads"))
}
