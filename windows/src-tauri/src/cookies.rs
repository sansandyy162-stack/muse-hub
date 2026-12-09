//! Akun + cookie di Windows — port pola ldjx7 (session_manager.rs):
//! - Satu profil WebView2 per akun: `WebviewWindowBuilder::data_directory`
//!   (login window + session window) — folder
//!   `<app-data>/profiles/<account-id>`.
//! - Baca cookie: webview yang sudah terbuka dipakai dulu; bila tidak
//!   ada, buat child webview TERSEMBUNYI di main window dengan
//!   `data_directory` yang sama (`about:blank`, lalu
//!   `cookies_for_url`), lalu tutup lagi.
//!
//! VERDIK ISOLASI (jujur): pola ini SAMA dengan yang dipakai ldjx7
//! (terbukti di kodenya) dan `data_directory` adalah API resmi Tauri 2
//! untuk UserDataFolder WebView2 per webview. Isolasi penuh di Windows
//! sungguhan BELUM teruji live dari build ini — lihat
//! docs/windows/muse-hub-windows.md § isolasi.

use std::path::PathBuf;
use tauri::{AppHandle, Manager, WebviewUrl};

pub const MUSE_HOME: &str = "https://muse.ai";
pub const MUSE_HOME_URL: &str = "https://muse.ai/";

pub fn profile_dir(app: &AppHandle, account_id: &str) -> PathBuf {
    app.path()
        .app_data_dir()
        .unwrap_or_else(|_| std::env::temp_dir().join("muse-hub"))
        .join("profiles")
        .join(account_id)
}

fn login_label(account_id: &str) -> String {
    format!("login-{account_id}")
}

fn session_label(account_id: &str) -> String {
    format!("session-{account_id}")
}

/// Buka (atau fokuskan) window login muse.ai untuk akun ini.
pub fn open_login_window(app: &AppHandle, account_id: &str, title: &str) -> Result<(), String> {
    let label = login_label(account_id);
    if let Some(w) = app.get_webview_window(&label) {
        let _ = w.set_focus();
        let _ = w.show();
        return Ok(());
    }
    let dir = profile_dir(app, account_id);
    let url: url::Url = MUSE_HOME.parse().map_err(|_| "URL Muse tidak valid".to_string())?;
    tauri::WebviewWindowBuilder::new(app, &label, WebviewUrl::External(url))
        .title(title)
        .data_directory(dir)
        .inner_size(1100.0, 800.0)
        .build()
        .map_err(|e| format!("Gagal membuka window login: {e}"))?;
    Ok(())
}

/// Buka (atau fokuskan) window sesi WebView akun ini — tempat chat
/// manual + fallback permanen bila jalur native gagal.
pub fn open_session_window(app: &AppHandle, account_id: &str, title: &str) -> Result<(), String> {
    let label = session_label(account_id);
    if let Some(w) = app.get_webview_window(&label) {
        let _ = w.set_focus();
        let _ = w.show();
        return Ok(());
    }
    let dir = profile_dir(app, account_id);
    let url: url::Url = MUSE_HOME.parse().map_err(|_| "URL Muse tidak valid".to_string())?;
    tauri::WebviewWindowBuilder::new(app, &label, WebviewUrl::External(url))
        .title(title)
        .data_directory(dir)
        .inner_size(1180.0, 800.0)
        .build()
        .map_err(|e| format!("Gagal membuka window sesi: {e}"))?;
    Ok(())
}

/// Tutup window login akun ini (dipanggil setelah login terdeteksi).
pub fn close_login_window(app: &AppHandle, account_id: &str) {
    if let Some(w) = app.get_webview_window(&login_label(account_id)) {
        let _ = w.close();
    }
}

/// Cari webview akun yang sudah terbuka (login / session), atau buat
/// child webview tersembunyi sementara. Mengembalikan webview +
/// apakah ia sementara (harus ditutup pemanggil).
async fn resolve_cookie_webview(app: &AppHandle, account_id: &str) -> Result<(tauri::Webview, bool), String> {
    if let Some(wv) = app.get_webview(&login_label(account_id)) {
        return Ok((wv, false));
    }
    if let Some(wv) = app.get_webview(&session_label(account_id)) {
        return Ok((wv, false));
    }
    let dir = profile_dir(app, account_id);
    if !dir.is_dir() {
        return Err("Akun ini belum pernah login — buka window login dulu".to_string());
    }
    let Some(main) = app.get_window("main") else {
        return Err("Main window tidak ditemukan".to_string());
    };
    // Retry sampai 4 dtk: UserDataFolder bisa sedang dipakai webview
    // lain sesaat (pola ldjx7: retry 150 ms).
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(4);
    let mut counter = 0u64;
    loop {
        counter += 1;
        let label = format!("cookie-{account_id}-{counter}");
        let builder = tauri::webview::WebviewBuilder::new(
            &label,
            WebviewUrl::External("about:blank".parse().expect("about:blank valid")),
        )
        .data_directory(dir.clone())
        .on_navigation(|url| url.as_str() == "about:blank")
        .focused(false);
        match main.add_child(builder, tauri::LogicalPosition::new(0.0, 0.0), tauri::LogicalSize::new(1.0, 1.0)) {
            Ok(wv) => {
                let _ = wv.hide();
                // Beri WebView2 waktu memuat cookie store profil.
                tokio::time::sleep(std::time::Duration::from_millis(800)).await;
                return Ok((wv, true));
            }
            Err(e) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(format!("Gagal membuka data sesi akun (profil sibuk?): {e}"));
                }
                tokio::time::sleep(std::time::Duration::from_millis(150)).await;
            }
        }
    }
}

/// Baca cookie muse.ai akun ini sebagai header `name=value; ...`.
/// Hanya cookie yang belum kedaluwarsa yang dipakai.
pub async fn read_cookie_header(app: &AppHandle, account_id: &str) -> Result<String, String> {
    let (webview, temporary) = resolve_cookie_webview(app, account_id).await?;
    let url: url::Url = MUSE_HOME_URL.parse().map_err(|_| "URL Muse tidak valid".to_string())?;
    let wv = webview.clone();
    let result = tauri::async_runtime::spawn_blocking(move || {
        let cookies = wv.cookies_for_url(url).map_err(|_| "Gagal membaca cookie akun".to_string())?;
        let now_ms = crate::store::now_ms();
        let mut pairs: Vec<String> = Vec::new();
        for cookie in &cookies {
            if let Some(dt) = cookie.expires_datetime() {
                let exp_ms = dt.unix_timestamp() * 1000;
                if exp_ms <= now_ms {
                    continue;
                }
            }
            pairs.push(format!("{}={}", cookie.name(), cookie.value()));
        }
        Ok::<String, String>(pairs.join("; "))
    })
    .await
    .map_err(|e| format!("Gagal membaca cookie akun: {e}"))?;
    if temporary {
        let _ = webview.close();
    }
    result
}

/// Apakah akun ini punya cookie muse.ai (dipakai untuk status login)?
pub async fn has_muse_cookie(app: &AppHandle, account_id: &str) -> bool {
    match read_cookie_header(app, account_id).await {
        Ok(h) => !h.trim().is_empty(),
        Err(_) => false,
    }
}
