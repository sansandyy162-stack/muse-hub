//! Akun + cookie di Windows — SATU main window, tab per akun (v1.0.23).
//!
//! - Satu child webview per akun yang menempel di main window
//!   (`Window::add_child` + `Webview::set_bounds`), masing-masing
//!   dengan `data_directory` SENDIRI (`<app-data>/profiles/<account-id>`).
//!   Hanya SATU child webview yang terlihat dalam satu waktu; ganti tab
//!   = sembunyikan webview lama, tampilkan webview akun itu (show/hide).
//!   Login dilakukan DI DALAM webview tab itu (navigasi ke muse.ai).
//! - TIDAK ADA lagi WebviewWindow terpisah per akun (model v1.0.22
//!   dihapus: `open_login_window` / `open_session_window`).
//! - Baca cookie: webview tab akun dipakai dulu; bila belum dibuka,
//!   dibuat child webview TERSEMBUNYI sementara dengan `data_directory`
//!   yang sama (`about:blank`), lalu `cookies_for_url`, lalu ditutup lagi.
//!
//! VERDIK ISOLASI (jujur): pola ini SAMA dengan yang dipakai ldjx7
//! (terbukti di kodenya: child webview per akun + `data_directory`
//! per akun + show/hide + `set_bounds`) dan `data_directory` adalah
//! API resmi Tauri 2 untuk UserDataFolder WebView2 per webview.
//! Isolasi penuh di Windows sungguhan BELUM teruji live dari build
//! ini — lihat docs/windows/muse-hub-windows.md § isolasi.

use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use tauri::{AppHandle, Manager, WebviewUrl};

pub const MUSE_HOME: &str = "https://muse.ai";
pub const MUSE_HOME_URL: &str = "https://muse.ai/";

pub fn profile_dir(app: &AppHandle, account_id: &str) -> PathBuf {
    let base = app
        .path()
        .app_data_dir()
        .unwrap_or_else(|_| std::env::temp_dir().join("muse-hub"));
    profile_dir_for(&base, account_id)
}

/// Folder profil WebView2 akun ini (logika murni — bisa diuji).
pub fn profile_dir_for(base: &std::path::Path, account_id: &str) -> PathBuf {
    base.join("profiles").join(account_id)
}

/// Label child webview akun ini di main window (satu label per akun).
pub fn account_label(account_id: &str) -> String {
    format!("account-{account_id}")
}

/// Rect area konten tab akun, dalam piksel logis (CSS px dari frontend).
#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub struct WebviewRect {
    pub x: f64,
    pub y: f64,
    pub width: f64,
    pub height: f64,
}

/// Ubah rect logis ke piksel fisik WebView2 (logis × scale factor).
/// Koordinat dijepit ke >= 0, ukuran minimal 1x1 — logika murni.
pub fn to_physical(scale: f64, rect: &WebviewRect) -> (i32, i32, u32, u32) {
    let s = if scale.is_finite() && scale > 0.0 {
        scale
    } else {
        1.0
    };
    (
        (rect.x * s).round().max(0.0) as i32,
        (rect.y * s).round().max(0.0) as i32,
        (rect.width * s).round().max(1.0) as u32,
        (rect.height * s).round().max(1.0) as u32,
    )
}

fn bounds(scale: f64, rect: &WebviewRect) -> tauri::Rect {
    let (x, y, w, h) = to_physical(scale, rect);
    tauri::Rect {
        position: tauri::PhysicalPosition::new(x, y).into(),
        size: tauri::PhysicalSize::new(w, h).into(),
    }
}

fn main_window(app: &AppHandle) -> Result<tauri::Window, String> {
    app.get_window("main")
        .ok_or_else(|| "Main window tidak ditemukan".to_string())
}

/// Sembunyikan SEMUA child webview akun (dipakai saat pindah ke tab
/// Dashboard/Agent Hub/dll, dan sebelum menampilkan tab akun lain).
pub fn hide_account_webviews(app: &AppHandle) {
    for acc in crate::store(app).accounts() {
        if let Some(wv) = app.get_webview(&account_label(&acc.id)) {
            let _ = wv.hide();
        }
    }
}

/// Tampilkan tab akun ini: buat child webview-nya bila belum ada
/// (navigasi ke muse.ai, login dilakukan di dalam tab), posisikan di
/// rect area konten, sembunyikan webview akun lain.
pub async fn show_account_tab(
    app: &AppHandle,
    account_id: &str,
    rect: &WebviewRect,
) -> Result<(), String> {
    let main = main_window(app)?;
    hide_account_webviews(app);
    let label = account_label(account_id);
    if let Some(wv) = app.get_webview(&label) {
        let _ = wv.set_bounds(bounds(main.scale_factor().unwrap_or(1.0), rect));
        let _ = wv.show();
        return Ok(());
    }
    let dir = profile_dir(app, account_id);
    let url: url::Url = MUSE_HOME
        .parse()
        .map_err(|_| "URL Muse tidak valid".to_string())?;
    // Retry sampai 4 dtk: UserDataFolder bisa sedang dipakai webview
    // lain sesaat (pola ldjx7: retry 150 ms).
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(4);
    loop {
        let builder = tauri::webview::WebviewBuilder::new(
            &label,
            WebviewUrl::External(url.clone()),
        )
        .data_directory(dir.clone());
        match main.add_child(
            builder,
            tauri::LogicalPosition::new(rect.x, rect.y),
            tauri::LogicalSize::new(rect.width.max(1.0), rect.height.max(1.0)),
        ) {
            Ok(wv) => {
                let _ = wv.set_bounds(bounds(main.scale_factor().unwrap_or(1.0), rect));
                let _ = wv.show();
                return Ok(());
            }
            Err(e) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(format!("Gagal membuka tab akun (profil sibuk?): {e}"));
                }
                tokio::time::sleep(std::time::Duration::from_millis(150)).await;
            }
        }
    }
}

/// Posisikan ulang child webview akun yang sudah ada (dipanggil saat
/// window di-resize / setelah render). Bila webview belum dibuat,
/// tidak melakukan apa-apa (posisinya diatur saat dibuat).
pub fn layout_account_webview(
    app: &AppHandle,
    account_id: &str,
    rect: &WebviewRect,
) -> Result<(), String> {
    let Some(wv) = app.get_webview(&account_label(account_id)) else {
        return Ok(());
    };
    let Ok(main) = main_window(app) else {
        return Ok(());
    };
    let _ = wv.set_bounds(bounds(main.scale_factor().unwrap_or(1.0), rect));
    Ok(())
}

/// Tutup child webview akun ini (dipanggil saat akun dihapus).
pub fn close_account_webview(app: &AppHandle, account_id: &str) {
    if let Some(wv) = app.get_webview(&account_label(account_id)) {
        let _ = wv.close();
    }
}

/// Cari webview tab akun yang sudah terbuka, atau buat child webview
/// tersembunyi sementara. Mengembalikan webview + apakah ia sementara
/// (harus ditutup pemanggil).
async fn resolve_cookie_webview(
    app: &AppHandle,
    account_id: &str,
) -> Result<(tauri::Webview, bool), String> {
    if let Some(wv) = app.get_webview(&account_label(account_id)) {
        return Ok((wv, false));
    }
    let dir = profile_dir(app, account_id);
    if !dir.is_dir() {
        return Err("Akun ini belum pernah login — buka tab akun dulu".to_string());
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
        match main.add_child(
            builder,
            tauri::LogicalPosition::new(0.0, 0.0),
            tauri::LogicalSize::new(1.0, 1.0),
        ) {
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
    let url: url::Url = MUSE_HOME_URL
        .parse()
        .map_err(|_| "URL Muse tidak valid".to_string())?;
    let wv = webview.clone();
    let result = tauri::async_runtime::spawn_blocking(move || {
        let cookies = wv
            .cookies_for_url(url)
            .map_err(|_| "Gagal membaca cookie akun".to_string())?;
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

// ---------------------------------------------------------------------------
// Evaluasi JS in-page (v1.0.29) — baca token dari DALAM tab akun.
// ---------------------------------------------------------------------------
//
// Pola ldjx7 (`session_manager.rs`): `eval_with_callback` + oneshot
// + timeout; skrip sinkron mengembalikan nilai, skrip async
// menyimpan hasilnya di `window` lalu dipoll.

/// Evaluasi JS di webview dan kembalikan string hasilnya.
///
/// Callback Tauri mengembalikan nilai JS sebagai string JSON — bila
/// hasilnya string, satu lapis JSON di-unwrap di sini (pola ldjx7).
async fn eval_string(wv: &tauri::Webview, js: &str, timeout: std::time::Duration) -> Result<String, String> {
    let (tx, rx) = tokio::sync::oneshot::channel::<String>();
    let tx_cell = std::sync::Arc::new(std::sync::Mutex::new(Some(tx)));
    let tx_inner = std::sync::Arc::clone(&tx_cell);
    wv.eval_with_callback(js, move |raw| {
        if let Some(sender) = tx_inner.lock().ok().and_then(|mut g| g.take()) {
            let _ = sender.send(raw);
        }
    })
    .map_err(|e| format!("Evaluasi JS gagal dijalankan: {e}"))?;
    let raw = tokio::time::timeout(timeout, rx)
        .await
        .map_err(|_| "Evaluasi JS kehabisan waktu (timeout)".to_string())?
        .map_err(|_| "Evaluasi JS dibatalkan".to_string())?;
    Ok(serde_json::from_str::<String>(&raw).unwrap_or(raw))
}

/// Cari webview tab akun untuk evaluasi in-page, atau buat child
/// webview-nya (label sama `account-<id>`, navigasi ke muse.ai,
/// 1x1 tersembunyi) bila tab belum pernah dibuka.
///
/// Webview yang dibuat di sini TETAP menjadi webview tab akun itu —
/// saat user membuka tab, `show_account_tab` memakainya lagi (set
/// bounds + show), jadi biaya muat halaman hanya sekali per sesi.
///
/// Bila tab sudah ada tapi URL-nya bukan muse.ai, kembalikan Err
/// (jangan navigasi paksa — tab itu milik user).
async fn resolve_eval_webview(app: &AppHandle, account_id: &str) -> Result<tauri::Webview, String> {
    let label = account_label(account_id);
    if let Some(wv) = app.get_webview(&label) {
        let on_muse = wv
            .url()
            .map(|u| u.host_str().map(|h| h.ends_with("muse.ai")).unwrap_or(false))
            .unwrap_or(false);
        if on_muse {
            return Ok(wv);
        }
        return Err("Tab akun tidak sedang di muse.ai — buka tab akun lalu coba lagi".to_string());
    }
    let dir = profile_dir(app, account_id);
    if !dir.is_dir() {
        return Err("Akun ini belum pernah login — buka tab akun dulu".to_string());
    }
    let Some(main) = app.get_window("main") else {
        return Err("Main window tidak ditemukan".to_string());
    };
    let url: url::Url = MUSE_HOME
        .parse()
        .map_err(|_| "URL Muse tidak valid".to_string())?;
    // Retry sampai 4 dtk (pola show_account_tab / ldjx7: retry 150 ms).
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(4);
    loop {
        let builder = tauri::webview::WebviewBuilder::new(&label, WebviewUrl::External(url.clone()))
            .data_directory(dir.clone())
            .focused(false);
        match main.add_child(
            builder,
            tauri::LogicalPosition::new(0.0, 0.0),
            tauri::LogicalSize::new(1.0, 1.0),
        ) {
            Ok(wv) => {
                let _ = wv.hide();
                return Ok(wv);
            }
            Err(e) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(format!("Gagal membuka tab akun untuk evaluasi (profil sibuk?): {e}"));
                }
                tokio::time::sleep(std::time::Duration::from_millis(150)).await;
            }
        }
    }
}

/// Baca token/kuota dari DALAM tab WebView akun (jalur in-page
/// v1.0.29, pola ldjx7 `session_manager.rs`): evaluasi JS pemindai
/// Turbopack + pemanggil action di halaman, lalu parse hasilnya
/// lewat `protocol::parse_in_page_result`.
///
/// Mengembalikan AccountStatus — quota_detail Some bila terbaca,
/// atau token_diagnostic tahap "inpage" bila gagal di tahap mana pun
/// (tab tidak ada / halaman tidak selesai dimuat / evaluasi gagal /
/// timeout / tahap in-page — lihat alasan diagnostik).
///
/// TIDAK PERNAH mengembalikan nilai cookie/token (hanya nama action +
/// bentuk struktur + alasan, sesuai `parse_in_page_result`).
pub async fn fetch_quota_in_page(app: &AppHandle, account_id: &str) -> crate::protocol::AccountStatus {
    let fail = |reason: String| crate::protocol::AccountStatus {
        quota_text: None,
        quota_percent: None,
        quota_detail: None,
        token_diagnostic: Some(crate::protocol::TokenDiagnostic {
            stage: "inpage".to_string(),
            reason,
            shape: None,
        }),
    };
    let wv = match resolve_eval_webview(app, account_id).await {
        Ok(w) => w,
        Err(e) => return fail(format!("Jalur in-page: {e}")),
    };
    // Tunggu halaman selesai dimuat (maks 15 dtk, poll 500 ms).
    let load_deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(15);
    loop {
        match eval_string(&wv, crate::protocol::IN_PAGE_QUOTA_READY_JS, std::time::Duration::from_secs(3)).await {
            Ok(raw) => {
                if let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) {
                    let ready = v.get("ready").and_then(|x| x.as_bool()).unwrap_or(false);
                    let host_ok = v
                        .get("host")
                        .and_then(|x| x.as_str())
                        .map(|h| h.ends_with("muse.ai"))
                        .unwrap_or(false);
                    if ready && host_ok {
                        break;
                    }
                    if !host_ok {
                        return fail("Jalur in-page: tab akun tidak sedang di muse.ai — buka tab akun lalu coba lagi".to_string());
                    }
                }
            }
            Err(_) => { /* coba lagi sampai deadline */ }
        }
        if tokio::time::Instant::now() >= load_deadline {
            return fail("Jalur in-page: halaman tab tidak selesai dimuat dalam 15 detik".to_string());
        }
        tokio::time::sleep(std::time::Duration::from_millis(500)).await;
    }
    // Jalankan pemindai + pemanggil action (async di halaman).
    if let Err(e) = wv.eval(crate::protocol::IN_PAGE_QUOTA_JS) {
        return fail(format!("Jalur in-page: evaluasi JS gagal dijalankan: {e}"));
    }
    // Poll hasil (maks 15 dtk, poll 500 ms).
    let poll_deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(15);
    loop {
        match eval_string(&wv, crate::protocol::IN_PAGE_QUOTA_POLL_JS, std::time::Duration::from_secs(3)).await {
            Ok(raw) if !raw.trim().is_empty() => {
                return match crate::protocol::parse_in_page_result(&raw) {
                    crate::protocol::InPageOutcome::Ok(s) => s,
                    crate::protocol::InPageOutcome::Failed(d) => crate::protocol::AccountStatus {
                        quota_text: None,
                        quota_percent: None,
                        quota_detail: None,
                        token_diagnostic: Some(d),
                    },
                };
            }
            _ => {}
        }
        if tokio::time::Instant::now() >= poll_deadline {
            return fail("Jalur in-page: pemanggilan action di halaman kehabisan waktu (15 detik) — tab mungkin belum selesai memuat modul".to_string());
        }
        tokio::time::sleep(std::time::Duration::from_millis(500)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profil_terpisah_per_akun() {
        let base = std::path::Path::new("C:\\Users\\x\\AppData\\Roaming\\com.masdien.musehub");
        let a = profile_dir_for(base, "acc-1");
        let b = profile_dir_for(base, "acc-2");
        assert_ne!(a, b, "dua akun harus punya folder profil berbeda");
        assert_eq!(profile_dir_for(base, "acc-1"), a, "akun yang sama = folder yang sama");
        assert!(a.starts_with(base), "folder profil harus di bawah app data dir");
        assert!(a.ends_with("profiles\\acc-1") || a.ends_with("profiles/acc-1"));
    }

    #[test]
    fn label_terpisah_per_akun() {
        assert_ne!(account_label("a"), account_label("b"));
        assert_eq!(account_label("a"), "account-a");
        // Satu label per akun — tidak ada lagi label login/session terpisah.
        assert!(!account_label("a").contains("login"));
        assert!(!account_label("a").contains("session"));
    }

    #[test]
    fn rect_fisik_dikalikan_scale_factor() {
        let r = WebviewRect { x: 10.0, y: 100.0, width: 800.0, height: 600.0 };
        assert_eq!(to_physical(1.0, &r), (10, 100, 800, 600));
        assert_eq!(to_physical(1.5, &r), (15, 150, 1200, 900));
        assert_eq!(to_physical(2.0, &r), (20, 200, 1600, 1200));
    }

    #[test]
    fn rect_fisik_dijepit_aman() {
        let r = WebviewRect { x: -5.0, y: -10.0, width: 0.0, height: 0.0 };
        assert_eq!(to_physical(1.0, &r), (0, 0, 1, 1));
        // Scale tidak valid → fallback 1.0.
        let r2 = WebviewRect { x: 10.0, y: 10.0, width: 100.0, height: 50.0 };
        assert_eq!(to_physical(f64::NAN, &r2), (10, 10, 100, 50));
        assert_eq!(to_physical(0.0, &r2), (10, 10, 100, 50));
    }
}
