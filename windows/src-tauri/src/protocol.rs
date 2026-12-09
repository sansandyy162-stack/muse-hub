//! Protokol native Muse — port Rust dari `protocol_muse.rs` ldjx7
//! (referensi) dan implementasi Kotlin Muse Hub yang TERBUKTI live
//! (`app/src/main/java/com/masdien/musehub/core/native/`).
//!
//! Alur: cookie -> POST /api/auth/check -> POST /api/hatch/vm/wake ->
//! lease-vm -> token -> WSS Noise_XX_25519_AESGCM_SHA256 ->
//! /chat/subscribe -> /chat/stream; event delta.text_append /
//! delta.message_done + settle 2 detik; approval via layanan Sentinel;
//! kuota jalur TERPISAH (Server Action `fetchSubscriptionAction`).
//!
//! Keamanan: cookie / auth_token / notary TIDAK PERNAH di-log.
//! URL WS mengandung auth_token — jangan pernah masuk pesan error.

use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const MUSE_ORIGIN: &str = "https://muse.ai";
pub const DEFAULT_NOISE_WS: &str = "wss://hatch.metaaivm.com/v1/noise";
pub const NOISE_PATTERN: &str = "Noise_XX_25519_AESGCM_SHA256";
pub const MAX_NOISE_CHUNK: usize = 65489;
pub const CREDS_CACHE_TTL: Duration = Duration::from_secs(240);
pub const SERVICE_DAEMON: u64 = 0;
pub const SERVICE_SENTINEL: u64 = 1;
pub const DEFAULT_SUB_ACTION_ID: &str = "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63";
pub const CVM_NOTARY_PREFIX: &str = "delegation.";
const CHROME_UA: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36";

// ---------------------------------------------------------------------------
// Hasil protokol (port ProtocolOutcome ldjx7)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum Outcome<T> {
    Ok(T),
    NeedsAuth(String),
    NeedsApproval { partial_text: String, approval: ApprovalRequest },
    FallbackWebView(String),
}

impl<T> Outcome<T> {
    pub fn ok(v: T) -> Self {
        Outcome::Ok(v)
    }
    pub fn fallback(msg: impl Into<String>) -> Self {
        Outcome::FallbackWebView(msg.into())
    }
    pub fn needs_auth(msg: impl Into<String>) -> Self {
        Outcome::NeedsAuth(msg.into())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApprovalOption {
    pub label: String,
    pub decision: String,
    pub destructive: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApprovalRequest {
    pub approval_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_hint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message_revision: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub allow_always_scope: Option<String>,
    pub summary: String,
    pub options: Vec<ApprovalOption>,
}

pub fn map_decision_option(raw: &str) -> ApprovalOption {
    let clean = raw.trim().to_lowercase();
    match clean.as_str() {
        "allow" => ApprovalOption { label: "Izinkan".into(), decision: "allow".into(), destructive: false },
        "allow_once" => ApprovalOption { label: "Izinkan sekali".into(), decision: "allow_once".into(), destructive: false },
        "allow_session" => ApprovalOption { label: "Izinkan untuk tugas ini".into(), decision: "allow_session".into(), destructive: false },
        "allow_always" | "allow_always_scoped" => ApprovalOption { label: "Selalu izinkan".into(), decision: "allow_always".into(), destructive: false },
        "deny" => ApprovalOption { label: "Tolak".into(), decision: "deny".into(), destructive: true },
        "deny_always" => ApprovalOption { label: "Selalu tolak".into(), decision: "deny_always".into(), destructive: true },
        _ => ApprovalOption { label: raw.trim().to_string(), decision: clean.clone(), destructive: clean.contains("deny") },
    }
}

pub fn normalize_decision(raw: &str) -> String {
    match raw.trim().to_lowercase().as_str() {
        "allow" => "allow_once".to_string(),
        "allow_always_scoped" => "allow_always".to_string(),
        other => other.to_string(),
    }
}

pub fn valid_approval_id(id: &str) -> bool {
    let c = id.trim();
    !c.is_empty()
        && !c.contains('/')
        && !c.contains('?')
        && !c.contains('#')
        && !c.contains('\\')
        && !c.contains("..")
}

/// Bangun ApprovalRequest dari satu item JSON (GET /approvals / payload event).
pub fn build_approval_request(item: &serde_json::Value, approval_id: &str) -> ApprovalRequest {
    let s = |v: &serde_json::Value, k: &str| -> Option<String> {
        v.get(k)?.as_str().map(str::trim).filter(|t| !t.is_empty()).map(str::to_string)
    };
    let disp = item.get("display");
    let title = disp.and_then(|d| s(d, "title"))
        .or_else(|| disp.and_then(|d| s(d, "heading")))
        .or_else(|| disp.and_then(|d| s(d, "label")))
        .or_else(|| s(item, "title"));
    let desc = disp.and_then(|d| s(d, "summary"))
        .or_else(|| disp.and_then(|d| s(d, "description")))
        .or_else(|| disp.and_then(|d| s(d, "subtitle")))
        .or_else(|| s(item, "summary"))
        .or_else(|| s(item, "description"))
        .or_else(|| s(item, "command"))
        .or_else(|| s(item, "destination"))
        .or_else(|| s(item, "connector_slug"));
    let summary = match (title, desc) {
        (Some(t), Some(d)) if t != d => format!("{t}: {d}"),
        (Some(t), _) => t,
        (_, Some(d)) => d,
        _ => "Muse meminta konfirmasi izin".to_string(),
    };
    let mut scope: Option<String> = None;
    let mut options: Vec<ApprovalOption> = Vec::new();
    let raw_opts = item.get("decision_options").or_else(|| {
        item.get("server_presentation").and_then(|sp| sp.get("decision_options"))
    });
    if let Some(serde_json::Value::Array(arr)) = raw_opts {
        for opt in arr {
            if scope.is_none() {
                if let Some(l) = opt.get("label").and_then(|l| l.get("scope")) {
                    scope = l.as_str().map(str::to_string);
                }
            }
            let kind: Option<String> = match opt {
                serde_json::Value::String(t) => {
                    let t = t.trim();
                    if t.is_empty() { None } else { Some(t.to_string()) }
                }
                serde_json::Value::Object(_) => s(opt, "kind"),
                _ => None,
            };
            if let Some(k) = kind {
                options.push(map_decision_option(&k));
            }
        }
    }
    if options.is_empty() {
        options.push(map_decision_option("allow_once"));
        options.push(map_decision_option("deny"));
    }
    let allow_always_scope = scope
        .or_else(|| s(item, "always_scope"))
        .or_else(|| s(item, "allow_always_scope"))
        .or_else(|| {
            let space = item.get("space_reader_grant_eligible").and_then(|v| v.as_bool()).unwrap_or(false);
            let has_conn = s(item, "connector_slug").is_some();
            if space || has_conn { Some("entity".to_string()) } else { Some("destination_domain".to_string()) }
        });
    let message_revision = item.get("message_revision")
        .or_else(|| item.get("expected_message_revision"))
        .and_then(|v| v.as_i64());
    ApprovalRequest {
        approval_id: approval_id.to_string(),
        display_hint: s(item, "approval_type"),
        message_revision,
        allow_always_scope,
        summary,
        options,
    }
}

/// Cari item approval pending di body GET /approvals (berbagai bentuk).
pub fn find_pending_approval_items(body: &str) -> Vec<serde_json::Value> {
    let mut arr: Option<Vec<serde_json::Value>> = None;
    if let Ok(v) = serde_json::from_str::<serde_json::Value>(body) {
        if let serde_json::Value::Object(map) = &v {
            for key in ["pending_approvals", "pending", "approvals", "items"] {
                if let Some(serde_json::Value::Array(a)) = map.get(key) {
                    arr = Some(a.clone());
                    break;
                }
            }
            if arr.is_none() {
                if let Some(serde_json::Value::Object(data)) = map.get("data") {
                    for key in ["pending_approvals", "pending", "approvals"] {
                        if let Some(serde_json::Value::Array(a)) = data.get(key) {
                            arr = Some(a.clone());
                            break;
                        }
                    }
                }
            }
        } else if let serde_json::Value::Array(a) = v {
            arr = Some(a);
        }
    }
    arr.unwrap_or_default()
        .into_iter()
        .filter(|v| v.is_object())
        .collect()
}

// ---------------------------------------------------------------------------
// Codec Protobuf tulisan tangan (port PbWriter / pb_decode ldjx7)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
pub struct PbField {
    pub field: u32,
    pub int: Option<u64>,
    pub bytes: Option<Vec<u8>>,
}

pub struct PbWriter(pub Vec<u8>);

impl PbWriter {
    pub fn new() -> Self {
        PbWriter(Vec::new())
    }
    pub fn varint(mut self, mut v: u64) -> Self {
        loop {
            if v & !0x7F == 0 {
                self.0.push(v as u8);
                return self;
            }
            self.0.push(((v & 0x7F) | 0x80) as u8);
            v >>= 7;
        }
    }
    pub fn tag(self, field: u32, wire: u32) -> Self {
        self.varint(((field << 3) | wire) as u64)
    }
    pub fn uint(self, field: u32, value: u64) -> Self {
        self.tag(field, 0).varint(value)
    }
    pub fn bool(self, field: u32, value: bool) -> Self {
        self.uint(field, if value { 1 } else { 0 })
    }
    pub fn bytes(mut self, field: u32, value: &[u8]) -> Self {
        self = self.tag(field, 2).varint(value.len() as u64);
        self.0.extend_from_slice(value);
        self
    }
    pub fn string(self, field: u32, value: &str) -> Self {
        self.bytes(field, value.as_bytes())
    }
    pub fn finish(self) -> Vec<u8> {
        self.0
    }
}

fn read_varint(buf: &[u8], mut pos: usize) -> Option<(u64, usize)> {
    let mut result: u64 = 0;
    let mut shift = 0u32;
    loop {
        if pos >= buf.len() {
            return None;
        }
        let b = buf[pos];
        pos += 1;
        result |= ((b & 0x7F) as u64) << shift;
        if b & 0x80 == 0 {
            return Some((result, pos));
        }
        shift += 7;
        if shift > 63 {
            return None;
        }
    }
}

/// Decode satu pesan Protobuf. None = bukan Protobuf valid.
pub fn pb_decode(buf: &[u8]) -> Option<Vec<PbField>> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    while pos < buf.len() {
        let (key, p) = read_varint(buf, pos)?;
        pos = p;
        let field = (key >> 3) as u32;
        let wire = (key & 7) as u32;
        if field == 0 {
            return None;
        }
        match wire {
            0 => {
                let (v, p) = read_varint(buf, pos)?;
                pos = p;
                out.push(PbField { field, int: Some(v), bytes: None });
            }
            2 => {
                let (len, p) = read_varint(buf, pos)?;
                pos = p;
                let n = len as usize;
                if len > (buf.len() - pos) as u64 {
                    return None;
                }
                out.push(PbField { field, int: None, bytes: Some(buf[pos..pos + n].to_vec()) });
                pos += n;
            }
            1 => {
                if pos + 8 > buf.len() {
                    return None;
                }
                pos += 8;
            }
            5 => {
                if pos + 4 > buf.len() {
                    return None;
                }
                pos += 4;
            }
            _ => return None,
        }
    }
    Some(out)
}

pub fn pb_get<'a>(fields: &'a [PbField], n: u32) -> Option<&'a PbField> {
    fields.iter().find(|f| f.field == n)
}

// ---- Amplop (skema §4 ldjx7-feasibility.md) ----

#[derive(Debug, Clone)]
pub struct PbHeader {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone)]
pub struct AppRequest {
    pub verb: String,
    pub path: String,
    pub headers: Vec<PbHeader>,
    pub body: Vec<u8>,
    pub stream: bool,
}

#[derive(Debug, Clone)]
pub struct AppResponse {
    pub status: u64,
    pub body: Vec<u8>,
    pub end_body: bool,
}

#[derive(Debug, Clone)]
pub struct BodyChunkData {
    pub data: Vec<u8>,
    pub end_body: bool,
}

#[derive(Debug, Clone)]
pub struct StreamReset {
    pub code: u64,
    pub reason: String,
}

#[derive(Debug, Clone)]
pub struct ServiceFrame {
    pub stream_id: u64,
    pub app_request: Option<Vec<u8>>,
    pub response: Option<AppResponse>,
    pub body_chunk: Option<BodyChunkData>,
    pub reset: Option<StreamReset>,
}

#[derive(Debug, Clone)]
pub struct NoiseChunk {
    pub chunk_id: u64,
    pub index: u64,
    pub total: u64,
    pub bytes: Vec<u8>,
}

pub fn app_request_headers(verb: &str, body: &[u8]) -> Vec<PbHeader> {
    let mut h = vec![PbHeader { name: "Accept-Encoding".into(), value: "identity".into() }];
    if verb != "GET" || !body.is_empty() {
        h.push(PbHeader { name: "content-type".into(), value: "application/json".into() });
    }
    h
}

fn encode_header(h: &PbHeader) -> Vec<u8> {
    PbWriter::new().string(1, &h.name).string(2, &h.value).finish()
}

fn decode_header(bytes: &[u8]) -> Option<PbHeader> {
    let f = pb_decode(bytes)?;
    let name = pb_get(&f, 1)?.bytes.clone()?;
    let value = pb_get(&f, 2)?.bytes.clone()?;
    Some(PbHeader { name: String::from_utf8_lossy(&name).into_owned(), value: String::from_utf8_lossy(&value).into_owned() })
}

pub fn encode_app_request(req: &AppRequest) -> Vec<u8> {
    let mut w = PbWriter::new().string(1, &req.verb).string(2, &req.path);
    for h in &req.headers {
        w = w.bytes(3, &encode_header(h));
    }
    if !req.body.is_empty() {
        w = w.bytes(4, &req.body);
    }
    w.bool(5, req.stream).finish()
}

pub fn decode_app_request(bytes: &[u8]) -> Option<AppRequest> {
    let f = pb_decode(bytes)?;
    let verb = pb_get(&f, 1)?.bytes.clone()?;
    let path = pb_get(&f, 2)?.bytes.clone()?;
    let headers = f.iter().filter(|x| x.field == 3).filter_map(|x| x.bytes.as_ref().and_then(|b| decode_header(b))).collect();
    let body = pb_get(&f, 4).and_then(|x| x.bytes.clone()).unwrap_or_default();
    let stream = pb_get(&f, 5).and_then(|x| x.int).map(|v| v != 0).unwrap_or(false);
    Some(AppRequest {
        verb: String::from_utf8_lossy(&verb).into_owned(),
        path: String::from_utf8_lossy(&path).into_owned(),
        headers,
        body,
        stream,
    })
}

pub fn encode_service_frame(frame: &ServiceFrame) -> Vec<u8> {
    let mut w = PbWriter::new().uint(1, frame.stream_id);
    if let Some(b) = &frame.app_request {
        w = w.bytes(2, b);
    }
    if let Some(r) = &frame.response {
        w = w.bytes(3, &encode_app_response(r));
    }
    if let Some(c) = &frame.body_chunk {
        w = w.bytes(4, &encode_body_chunk(c));
    }
    if let Some(r) = &frame.reset {
        w = w.bytes(5, &encode_stream_reset(r));
    }
    w.finish()
}

pub fn decode_service_frame(bytes: &[u8]) -> Option<ServiceFrame> {
    let f = pb_decode(bytes)?;
    let stream_id = pb_get(&f, 1)?.int?;
    let app_request = pb_get(&f, 2).and_then(|x| x.bytes.clone());
    let response = pb_get(&f, 3).and_then(|x| x.bytes.as_ref()).and_then(|b| decode_app_response(b));
    let body_chunk = pb_get(&f, 4).and_then(|x| x.bytes.as_ref()).and_then(|b| decode_body_chunk(b));
    let reset = pb_get(&f, 5).and_then(|x| x.bytes.as_ref()).and_then(|b| decode_stream_reset(b));
    Some(ServiceFrame { stream_id, app_request, response, body_chunk, reset })
}

pub fn encode_service_request(service: u64, frame_bytes: &[u8]) -> Vec<u8> {
    let mut w = PbWriter::new();
    if service != 0 {
        w = w.uint(1, service);
    }
    w.bytes(2, frame_bytes).finish()
}

pub fn decode_service_request(bytes: &[u8]) -> Option<(u64, Vec<u8>)> {
    let f = pb_decode(bytes)?;
    let service = pb_get(&f, 1).and_then(|x| x.int).unwrap_or(0);
    // Field 2 sesuai skema; field 1 fallback (reader ldjx7).
    // Bila service terisi (field 1 = uint), pb_get(1).bytes = None
    // sehingga fallback tidak keliru mengambil service.
    let frame = pb_get(&f, 2)
        .and_then(|x| x.bytes.clone())
        .or_else(|| pb_get(&f, 1).and_then(|x| x.bytes.clone()))?;
    Some((service, frame))
}

fn encode_app_response(r: &AppResponse) -> Vec<u8> {
    let mut w = PbWriter::new();
    if r.status != 0 {
        w = w.uint(1, r.status);
    }
    if !r.body.is_empty() {
        w = w.bytes(3, &r.body);
    }
    if r.end_body {
        w = w.bool(4, true);
    }
    w.finish()
}

fn decode_app_response(bytes: &[u8]) -> Option<AppResponse> {
    let f = pb_decode(bytes)?;
    let status = pb_get(&f, 1).and_then(|x| x.int).unwrap_or(200);
    let body = pb_get(&f, 3).and_then(|x| x.bytes.clone()).unwrap_or_default();
    let end_body = pb_get(&f, 4).and_then(|x| x.int).map(|v| v != 0).unwrap_or(false);
    Some(AppResponse { status, body, end_body })
}

fn encode_body_chunk(c: &BodyChunkData) -> Vec<u8> {
    let mut w = PbWriter::new();
    if !c.data.is_empty() {
        w = w.bytes(1, &c.data);
    }
    if c.end_body {
        w = w.bool(2, true);
    }
    w.finish()
}

fn decode_body_chunk(bytes: &[u8]) -> Option<BodyChunkData> {
    let f = pb_decode(bytes)?;
    let data = pb_get(&f, 1).and_then(|x| x.bytes.clone()).unwrap_or_default();
    let end_body = pb_get(&f, 2).and_then(|x| x.int).map(|v| v != 0).unwrap_or(false);
    Some(BodyChunkData { data, end_body })
}

fn encode_stream_reset(r: &StreamReset) -> Vec<u8> {
    let mut w = PbWriter::new();
    if r.code != 0 {
        w = w.uint(1, r.code);
    }
    if !r.reason.is_empty() {
        w = w.string(2, &r.reason);
    }
    w.finish()
}

fn decode_stream_reset(bytes: &[u8]) -> Option<StreamReset> {
    let f = pb_decode(bytes)?;
    let code = pb_get(&f, 1).and_then(|x| x.int).unwrap_or(0);
    let reason = pb_get(&f, 2)
        .and_then(|x| x.bytes.clone())
        .map(|b| String::from_utf8_lossy(&b).into_owned())
        .unwrap_or_default();
    Some(StreamReset { code, reason })
}

pub fn encode_noise_chunk(c: &NoiseChunk) -> Vec<u8> {
    PbWriter::new()
        .uint(1, c.chunk_id)
        .uint(2, c.index)
        .uint(3, c.total)
        .bytes(4, &c.bytes)
        .finish()
}

pub fn decode_noise_chunk(bytes: &[u8]) -> Option<NoiseChunk> {
    let f = pb_decode(bytes)?;
    let chunk_id = pb_get(&f, 1).and_then(|x| x.int).unwrap_or(0);
    let index = pb_get(&f, 2).and_then(|x| x.int).unwrap_or(0);
    let total = pb_get(&f, 3).and_then(|x| x.int).unwrap_or(1);
    let data = pb_get(&f, 4).and_then(|x| x.bytes.clone()).unwrap_or_default();
    Some(NoiseChunk { chunk_id, index, total, bytes: data })
}

/// Potong payload menjadi chunk-chunk MAX_NOISE_CHUNK byte.
pub fn split_into_chunks(payload: &[u8], chunk_id: u64) -> Vec<NoiseChunk> {
    let total = ((payload.len() + MAX_NOISE_CHUNK - 1) / MAX_NOISE_CHUNK).max(1) as u64;
    (0..total)
        .map(|i| {
            let start = (i as usize) * MAX_NOISE_CHUNK;
            let end = ((i as usize + 1) * MAX_NOISE_CHUNK).min(payload.len());
            NoiseChunk { chunk_id, index: i, total, bytes: payload[start..end].to_vec() }
        })
        .collect()
}

/// Perakit chunk (tahan urutan acak + duplikat).
#[derive(Default)]
pub struct ChunkAssembler {
    pending: HashMap<u64, HashMap<u64, Vec<u8>>>,
}

impl ChunkAssembler {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn feed(&mut self, chunk: NoiseChunk) -> Option<Vec<u8>> {
        let total = chunk.total.max(1);
        if total <= 1 {
            return Some(chunk.bytes);
        }
        if chunk.index >= total {
            return None;
        }
        let entry = self.pending.entry(chunk.chunk_id).or_default();
        if entry.contains_key(&chunk.index) {
            return None;
        }
        entry.insert(chunk.index, chunk.bytes);
        if entry.len() < total as usize {
            return None;
        }
        let mut out = Vec::new();
        for i in 0..total {
            out.extend_from_slice(entry.get(&i)?);
        }
        self.pending.remove(&chunk.chunk_id);
        Some(out)
    }
    pub fn clear(&mut self) {
        self.pending.clear();
    }
}

// ---------------------------------------------------------------------------
// Header HTTP peniru browser (dibekukan sama seperti ldjx7 — Chrome 136,
// platform "macOS" — JANGAN diubah ke "Windows" tanpa bukti live).
// ---------------------------------------------------------------------------

pub fn muse_headers(cookie_header: &str) -> reqwest::header::HeaderMap {
    let mut h = reqwest::header::HeaderMap::new();
    if let Ok(v) = reqwest::header::HeaderValue::from_str(cookie_header) {
        h.insert(reqwest::header::COOKIE, v);
    }
    h.insert(reqwest::header::ORIGIN, reqwest::header::HeaderValue::from_static(MUSE_ORIGIN));
    h.insert(reqwest::header::REFERER, reqwest::header::HeaderValue::from_static("https://muse.ai/"));
    h.insert(reqwest::header::ACCEPT, reqwest::header::HeaderValue::from_static("application/json"));
    h.insert(reqwest::header::HeaderName::from_static("sec-ch-ua"), reqwest::header::HeaderValue::from_static("\"Chromium\";v=\"136\", \"Google Chrome\";v=\"136\", \"Not.A/Brand\";v=\"99\""));
    h.insert(reqwest::header::HeaderName::from_static("sec-ch-ua-mobile"), reqwest::header::HeaderValue::from_static("?0"));
    h.insert(reqwest::header::HeaderName::from_static("sec-ch-ua-platform"), reqwest::header::HeaderValue::from_static("\"macOS\""));
    h.insert(reqwest::header::HeaderName::from_static("sec-fetch-site"), reqwest::header::HeaderValue::from_static("same-origin"));
    h.insert(reqwest::header::HeaderName::from_static("sec-fetch-mode"), reqwest::header::HeaderValue::from_static("cors"));
    h.insert(reqwest::header::HeaderName::from_static("sec-fetch-dest"), reqwest::header::HeaderValue::from_static("empty"));
    h.insert(reqwest::header::USER_AGENT, reqwest::header::HeaderValue::from_static(CHROME_UA));
    h
}

pub fn build_http_client(timeout_secs: u64) -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .user_agent(CHROME_UA)
        .timeout(Duration::from_secs(timeout_secs))
        .build()
        .map_err(|e| format!("Gagal membuat HTTP client: {e}"))
}

// ---------------------------------------------------------------------------
// Kredensial gateway (auth_check + fetch_gateway_creds, cache 240 dtk)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GatewayCreds {
    pub vm_id: String,
    pub gateway_url: String,
    #[serde(skip_serializing)]
    pub auth_token: String,
    #[serde(skip_serializing)]
    pub notary_token: Option<String>,
}

fn creds_cache_key(cookie_header: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(cookie_header.as_bytes());
    hasher.update(b"|");
    hasher.update(b"");
    hasher.finalize().iter().map(|b| format!("{b:02x}")).collect()
}

pub struct AuthState {
    pub cache: Mutex<HashMap<String, (GatewayCreds, Instant)>>,
    pub sub_action_id: Mutex<Option<String>>,
}

impl AuthState {
    pub fn new() -> Self {
        Self { cache: Mutex::new(HashMap::new()), sub_action_id: Mutex::new(None) }
    }
}

fn is_auth_expired(status: reqwest::StatusCode) -> bool {
    status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN
}

async fn post_json(client: &reqwest::Client, url: &str, cookie: &str, body: &str) -> Result<(u16, String), String> {
    let resp = client
        .post(url)
        .headers(muse_headers(cookie))
        .body(body.to_string())
        .send()
        .await
        .map_err(|e| format!("Permintaan gagal (jaringan): {e}"))?;
    let status = resp.status().as_u16();
    let text = resp.text().await.unwrap_or_default();
    Ok((status, text))
}

pub async fn auth_check(client: &reqwest::Client, cookie_header: &str, origin: &str) -> Outcome<bool> {
    if cookie_header.trim().is_empty() {
        return Outcome::needs_auth("Cookie sesi Muse kosong — login ulang di WebView");
    }
    let (status, body) = match post_json(client, &format!("{origin}/api/auth/check"), cookie_header, "{}").await {
        Ok(r) => r,
        Err(_) => return Outcome::fallback("Permintaan auth_check gagal (jaringan)"),
    };
    if status == 401 || status == 403 {
        return Outcome::needs_auth(format!("Sesi Muse kedaluwarsa (HTTP {status})"));
    }
    match serde_json::from_str::<serde_json::Value>(&body) {
        Ok(v) => {
            if v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false) {
                Outcome::ok(true)
            } else {
                Outcome::needs_auth("Sesi Muse tidak login (ok != true)")
            }
        }
        Err(_) => Outcome::fallback("Respons auth_check bukan JSON"),
    }
}

fn parse_lease(body: &str) -> Option<(String, String, String)> {
    let v: serde_json::Value = serde_json::from_str(body).ok()?;
    if v.get("status").and_then(|x| x.as_str()) != Some("assigned") {
        return None;
    }
    let gateway = v.get("gatewayUrl").and_then(|x| x.as_str()).unwrap_or("");
    if gateway.is_empty() {
        return None;
    }
    let vm_name = v.get("vmName").and_then(|x| x.as_str()).unwrap_or("");
    let vm_id = v.get("vmId").and_then(|x| x.as_str()).unwrap_or("");
    let vm_id = if vm_id.is_empty() { vm_name } else { vm_id };
    if vm_id.is_empty() {
        return None;
    }
    Some((vm_id.to_string(), if vm_name.is_empty() { vm_id.to_string() } else { vm_name.to_string() }, gateway.to_string()))
}

fn parse_token(body: &str) -> Option<(String, Option<String>)> {
    let v: serde_json::Value = serde_json::from_str(body).ok()?;
    let token = v.get("token").and_then(|x| x.as_str()).unwrap_or("");
    if token.is_empty() {
        return None;
    }
    let notary = v.get("notary_token").and_then(|x| x.as_str())
        .or_else(|| v.get("notaryToken").and_then(|x| x.as_str()))
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    Some((token.to_string(), notary))
}

fn parse_notary(body: &str) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(body).ok()?;
    v.get("notaryToken").and_then(|x| x.as_str())
        .or_else(|| v.get("notary_token").and_then(|x| x.as_str()))
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

pub async fn fetch_gateway_creds(
    state: &AuthState,
    client: &reqwest::Client,
    cookie_header: &str,
    force_refresh: bool,
) -> Outcome<GatewayCreds> {
    if cookie_header.trim().is_empty() {
        return Outcome::needs_auth("Cookie sesi Muse kosong — login ulang di WebView");
    }
    let key = creds_cache_key(cookie_header);
    if !force_refresh {
        if let Ok(cache) = state.cache.lock() {
            if let Some((creds, exp)) = cache.get(&key) {
                if Instant::now() < *exp {
                    return Outcome::ok(creds.clone());
                }
            }
        }
    }
    let result = fetch_gateway_creds_uncached(client, cookie_header).await;
    if let Outcome::Ok(creds) = &result {
        if let Ok(mut cache) = state.cache.lock() {
            cache.insert(key, (creds.clone(), Instant::now() + CREDS_CACHE_TTL));
            if cache.len() > 64 {
                if let Some(k) = cache.keys().next().cloned() {
                    cache.remove(&k);
                }
            }
        }
    }
    result
}

async fn fetch_gateway_creds_uncached(client: &reqwest::Client, cookie_header: &str) -> Outcome<GatewayCreds> {
    // 1. Wake — fire-and-forget, hasilnya diabaikan (ikut ldjx7).
    let _ = post_json(client, &format!("{MUSE_ORIGIN}/api/hatch/vm/wake"), cookie_header, "{\"retry_count\": 0}").await;

    // 2. Lease VM — "standard" lalu "hatch_vm".
    let mut leased: Option<(String, String, String)> = None;
    for vm_type in ["standard", "hatch_vm"] {
        let body = serde_json::json!({ "vmType": vm_type }).to_string();
        let (status, resp_body) = match post_json(client, &format!("{MUSE_ORIGIN}/api/hatch/lease-vm"), cookie_header, &body).await {
            Ok(r) => r,
            Err(_) => return Outcome::fallback("Permintaan lease-vm gagal (jaringan)"),
        };
        if status == 401 || status == 403 {
            return Outcome::needs_auth(format!("Sesi Muse kedaluwarsa (HTTP {status})"));
        }
        if !(200..300).contains(&status) {
            continue;
        }
        if let Some(l) = parse_lease(&resp_body) {
            leased = Some(l);
            break;
        }
    }
    let (vm_id, vm_name, gateway_url) = match leased {
        Some(l) => l,
        None => return Outcome::fallback("VM Muse tidak ter-assign — beralih ke WebView"),
    };

    // 3. Token.
    let token_body = serde_json::json!({ "vmAddress": gateway_url, "vmName": vm_name }).to_string();
    let (status, resp_body) = match post_json(client, &format!("{MUSE_ORIGIN}/api/hatch/token"), cookie_header, &token_body).await {
        Ok(r) => r,
        Err(_) => return Outcome::fallback("Permintaan token gateway gagal (jaringan)"),
    };
    if status == 401 || status == 403 {
        return Outcome::needs_auth(format!("Sesi Muse kedaluwarsa (HTTP {status})"));
    }
    let (auth_token, mut notary_token) = match parse_token(&resp_body) {
        Some(t) => t,
        None => return Outcome::fallback("Token gateway kosong / respons bukan JSON"),
    };

    // 4. Notary cadangan — hanya bila /token tidak memberikannya.
    if notary_token.is_none() {
        let notary_body = serde_json::json!({ "vmName": vm_name }).to_string();
        if let Ok((status, resp_body)) = post_json(client, &format!("{MUSE_ORIGIN}/api/hatch/noise-notary-token"), cookie_header, &notary_body).await {
            if status == 401 || status == 403 {
                return Outcome::needs_auth(format!("Sesi Muse kedaluwarsa (HTTP {status})"));
            }
            notary_token = parse_notary(&resp_body);
        }
    }

    // 5. CVM = jalan buntu.
    if let Some(n) = &notary_token {
        if n.starts_with(CVM_NOTARY_PREFIX) {
            return Outcome::fallback("Confidential VM (CVM) butuh pembuktian WebView — beralih ke WebView");
        }
    }

    Outcome::ok(GatewayCreds { vm_id, gateway_url, auth_token, notary_token })
}

// ---------------------------------------------------------------------------
// URL WebSocket Noise (port resolve_noise_ws_url ldjx7 + R4 Kotlin)
// ---------------------------------------------------------------------------

pub fn resolve_noise_ws_url(gateway_url: &str) -> String {
    let trimmed = gateway_url.trim();
    if !trimmed.is_empty() {
        let normalized = if trimmed.starts_with("wss://") || trimmed.starts_with("ws://") {
            trimmed.to_string()
        } else if let Some(rest) = trimmed.strip_prefix("https://") {
            format!("wss://{rest}")
        } else if let Some(rest) = trimmed.strip_prefix("http://") {
            format!("ws://{rest}")
        } else if trimmed.contains('.') {
            format!("wss://{trimmed}")
        } else {
            String::new()
        };
        if !normalized.is_empty() {
            if let Ok(mut parsed) = url::Url::parse(&normalized) {
                if let Some(host) = parsed.host_str() {
                    let low = host.to_ascii_lowercase();
                    let is_public = low == "hatch.metaaivm.com"
                        || low.ends_with(".metaaivm.com")
                        || low.ends_with(".muse.ai")
                        || low.ends_with(".meta.ai");
                    if is_public {
                        let cur = parsed.path().trim_end_matches('/');
                        if cur.is_empty() || !cur.ends_with("/v1/noise") {
                            parsed.set_path("/v1/noise");
                        }
                        parsed.set_query(None);
                        return parsed.to_string();
                    }
                }
            }
        }
    }
    DEFAULT_NOISE_WS.to_string()
}

/// URL WS lengkap dengan query auth. JANGAN PERNAH di-log (ada auth_token).
pub fn build_noise_ws_url(gateway_url: &str, creds: &GatewayCreds, request_id: &str, use_default: bool) -> String {
    let base = if use_default { DEFAULT_NOISE_WS.to_string() } else { resolve_noise_ws_url(gateway_url) };
    let mut url = url::Url::parse(&base).unwrap_or_else(|_| url::Url::parse(DEFAULT_NOISE_WS).unwrap());
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("vm_id", &creds.vm_id);
        q.append_pair("auth_token", &creds.auth_token);
        if let Some(n) = &creds.notary_token {
            q.append_pair("notary_token", n);
        }
        q.append_pair("app_id", "hatch-web");
        q.append_pair("request_id", request_id);
    }
    url.to_string()
}

// ---------------------------------------------------------------------------
// Kuota — jalur TERPISAH via Next.js Server Action fetchSubscriptionAction
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct QuotaDetail {
    pub plan_label: String,
    pub plan_value: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_subtext: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_used_percent: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extra_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extra_value: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extra_subtext: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extra_used_percent: Option<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AccountStatus {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quota_text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quota_percent: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quota_detail: Option<QuotaDetail>,
    /// Diagnostik kegagalan pembacaan token (v1.0.25) — Some HANYA bila
    /// quota_detail None. Alasan + bentuk struktur saja; TIDAK PERNAH
    /// berisi nilai cookie / auth_token / notary / isi body respons.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub token_diagnostic: Option<TokenDiagnostic>,
}

/// Alasan spesifik + bentuk struktur respons saat token gagal dibaca
/// (v1.0.25 — laporan user 9 Des 12:15 WIB "token nya belum terbaca";
/// masalah yang sama sejak Android v1.0.5 tanpa bukti apa pun karena
/// kegagalan sebelumnya diam total).
///
/// `stage` = tahap gagalnya: "cookie" (cookie tidak terbaca) | "auth"
/// (auth_check gagal / sesi kedaluwarsa) | "post" (POST Server Action
/// gagal: jaringan / HTTP) | "discovery" (ID action tidak ditemukan di
/// bundle JS) | "parse" (respons diterima tapi parser tidak mengenalinya)
/// | "inpage" (jalur in-page v1.0.29 gagal di salah satu tahapnya —
/// lihat `parse_in_page_result`).
///
/// `shape` = NAMA KEY JSON saja (top-level + key di dalam `usage` bila
/// ada), dipotong secukupnya — TANPA nilai apa pun, supaya user bisa
/// melaporkan persis bentuk yang diterima tanpa membocorkan secret.
/// PENGECUALIAN (v1.0.26, stage `post`): shape berisi potongan isi
/// body error server (maks 300 karakter, tag HTML dihilangkan) supaya
/// penolakan HTTP — mis. 409 karena ID action basi — bisa dibaca.
/// Body error datang dari server dan tidak pernah mengandung cookie /
/// token kita; frontend tetap me-escape teks ini sebelum tampil.
/// PENGECUALIAN (v1.0.27, stage `discovery`): shape berisi laporan
/// discovery tahap demi tahap (status GET /, jumlah path JS, jumlah
/// chunk terunduh, jumlah createServerReference, kemunculan
/// fetchSubscriptionAction, nama action mirip Subscription) — hitungan
/// dan nama saja, tanpa nilai cookie / token / isi JS.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TokenDiagnostic {
    pub stage: String,
    pub reason: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shape: Option<String>,
}

impl TokenDiagnostic {
    fn new(stage: &str, reason: impl Into<String>) -> Self {
        TokenDiagnostic { stage: stage.to_string(), reason: reason.into(), shape: None }
    }
    fn with_shape(stage: &str, reason: impl Into<String>, shape: Option<String>) -> Self {
        TokenDiagnostic { stage: stage.to_string(), reason: reason.into(), shape }
    }
}

fn status_with_diagnostic(diag: TokenDiagnostic) -> AccountStatus {
    AccountStatus { quota_text: None, quota_percent: None, quota_detail: None, token_diagnostic: Some(diag) }
}

fn str_field(v: &serde_json::Value, keys: &[&str]) -> Option<String> {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(|x| x.as_str()) {
            let t = s.trim();
            if !t.is_empty() {
                return Some(t.to_string());
            }
        }
    }
    None
}

fn f64_field(v: &serde_json::Value, keys: &[&str]) -> Option<f64> {
    for k in keys {
        if let Some(n) = v.get(*k).and_then(|x| x.as_f64()) {
            return Some(n);
        }
    }
    None
}

fn format_reset_epoch(ts: f64) -> Option<String> {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).ok()?.as_secs_f64();
    let diff = (ts - now).max(0.0);
    if diff < 3600.0 {
        Some(format!("Reset dalam ±{} menit", (diff / 60.0).ceil().max(1.0) as u64))
    } else if diff < 86400.0 {
        Some(format!("Reset dalam ±{} jam", (diff / 3600.0).ceil() as u64))
    } else {
        Some(format!("Reset dalam ±{} hari", (diff / 86400.0).ceil() as u64))
    }
}

fn map_subscription_value(node: &serde_json::Value) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
    let s = if node.get("subscription").and_then(|sub| sub.get("usage")).is_some() {
        node.get("subscription")?
    } else {
        node
    };
    let u = s.get("usage")?.as_object()?;
    let has_usage = ["state", "percentUsed", "percent_used", "quotaStatus", "quota_status"].iter().any(|k| u.contains_key(*k));
    if !has_usage {
        return None;
    }
    let sub_type = str_field(s, &["subscriptionType", "subscription_type"]).unwrap_or_default();
    let tier_name = s.get("tier").and_then(|t| t.get("name")).and_then(|v| v.as_str()).map(str::trim).filter(|t| !t.is_empty());
    let plan_label = str_field(s, &["usageRowLabel", "usage_row_label"])
        .or_else(|| tier_name.map(str::to_string))
        .unwrap_or_else(|| match sub_type.as_str() {
            "PAID" => "Berbayar".to_string(),
            "COMPLIMENTARY" => "Hadiah".to_string(),
            "FREE" => "Gratis".to_string(),
            _ => "Kuota dasar".to_string(),
        });
    let state_str = u.get("state").and_then(|v| v.as_str()).unwrap_or("");
    let q_status = str_field(&serde_json::Value::Object(u.clone()), &["quotaStatus", "quota_status"]).unwrap_or_default();
    let raw_pct = f64_field(&serde_json::Value::Object(u.clone()), &["percentUsed", "percent_used"]);
    let plan_used_percent = if state_str != "UNLIMITED" {
        if let Some(p) = raw_pct.filter(|p| p.is_finite()) {
            Some(p.round().clamp(0.0, 100.0) as u8)
        } else if q_status == "DEPLETED" {
            Some(100)
        } else {
            None
        }
    } else {
        None
    };
    let plan_value = str_field(s, &["usageRowValueLabel", "usage_row_value_label"]).unwrap_or_else(|| {
        if state_str == "UNLIMITED" {
            "Kuota tanpa batas".to_string()
        } else if let Some(up) = plan_used_percent {
            format!("Terpakai {up}%")
        } else if q_status == "DEPLETED" {
            "Sudah habis".to_string()
        } else if q_status == "LOW" {
            "Kuota menipis".to_string()
        } else {
            "Kuota cukup".to_string()
        }
    });
    let mut plan_subtext = str_field(s, &["statusSubtitle", "status_subtitle", "usageRowFooter", "usage_row_footer"]);
    if plan_subtext.is_none() {
        if let Some(ts) = f64_field(&serde_json::Value::Object(u.clone()), &["resetsAt", "resets_at"]) {
            plan_subtext = format_reset_epoch(ts);
        }
    }
    let topup_val = str_field(s, &["topupRowValueLabel", "topup_row_value_label"]);
    let topup_bal = f64_field(s, &["topupBalance", "topup_balance"]);
    let topup_tot = f64_field(s, &["topupTotal", "topup_total"]);
    let (extra_label, extra_value, extra_subtext, extra_used_percent) = if topup_val.is_some() || topup_tot.map(|t| t > 0.0).unwrap_or(false) {
        let label = str_field(s, &["topupRowLabel", "topup_row_label"]).unwrap_or_else(|| "Kuota tambahan".to_string());
        let used_pct = match (topup_tot.filter(|t| *t > 0.0), topup_bal) {
            (Some(t), Some(b)) => Some((((t - b) / t) * 100.0).round().clamp(0.0, 100.0) as u8),
            _ => None,
        };
        let val = topup_val.or_else(|| used_pct.map(|p| format!("Terpakai {p}%")));
        (Some(label), val, Some("Tidak kedaluwarsa".to_string()), used_pct)
    } else {
        (None, None, None, None)
    };
    let rem = plan_used_percent.map(|p| 100u8.saturating_sub(p));
    Some((Some(plan_value.clone()), rem, QuotaDetail {
        plan_label, plan_value, plan_subtext, plan_used_percent,
        extra_label, extra_value, extra_subtext, extra_used_percent,
    }))
}

fn find_sub_in_value(val: &serde_json::Value, depth: u8) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
    if depth > 4 {
        return None;
    }
    if let Some(found) = map_subscription_value(val) {
        return Some(found);
    }
    match val {
        serde_json::Value::Object(map) => {
            for child in map.values() {
                if let Some(found) = find_sub_in_value(child, depth + 1) {
                    return Some(found);
                }
            }
        }
        serde_json::Value::Array(arr) => {
            for child in arr {
                if let Some(found) = find_sub_in_value(child, depth + 1) {
                    return Some(found);
                }
            }
        }
        _ => {}
    }
    None
}

fn parse_subscription_response(body: &str) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
    for line in body.lines() {
        let trimmed = line.trim();
        let Some(start) = trimmed.find(['{', '[']) else { continue };
        if let Ok(val) = serde_json::from_str::<serde_json::Value>(&trimmed[start..]) {
            if let Some(found) = find_sub_in_value(&val, 0) {
                return Some(found);
            }
        }
    }
    None
}

// ---------------------------------------------------------------------------
// Diagnostik token (v1.0.25) — bentuk respons, NAMA KEY SAJA.
// ---------------------------------------------------------------------------
//
// KEAMANAN: fungsi-fungsi ini HANYA membaca nama key JSON. Nilai
// (string/angka/bool) TIDAK PERNAH disalin ke string hasil — jadi
// cookie / auth_token / notary / isi body respons tidak mungkin
// bocor lewat diagnostik, log, atau UI.

/// Daftar nama key sebuah objek JSON, maks `max` nama, diurutkan
/// alfabetis supaya stabil; kelebihan dihitung ("+N lagi").
fn shape_key_list(obj: &serde_json::Map<String, serde_json::Value>, max: usize) -> String {
    let mut keys: Vec<&str> = obj.keys().map(String::as_str).collect();
    keys.sort_unstable();
    let shown: Vec<&str> = keys.iter().take(max).copied().collect();
    if keys.len() > max {
        format!("{}. +{} lagi", shown.join(", "), keys.len() - max)
    } else {
        shown.join(", ")
    }
}

/// Bentuk satu nilai JSON sebagai string ringkas — hanya nama key +
/// jenis struktur, tanpa nilai. Contoh:
/// `{subscription, ...} > subscription{usage, ...} > usage{state, percentUsed}`.
fn describe_value_shape(val: &serde_json::Value) -> String {
    const MAX_KEYS: usize = 10;
    const MAX_LEN: usize = 300;
    let mut parts: Vec<String> = Vec::new();
    match val {
        serde_json::Value::Object(map) => {
            parts.push(format!("obj{{{}}}", shape_key_list(map, MAX_KEYS)));
            // Turun satu-dua tingkat ke node yang relevan dengan parser:
            // `subscription` lalu `usage` di dalamnya.
            if let Some(sub) = val.get("subscription").and_then(|v| v.as_object()) {
                parts.push(format!("subscription{{{}}}", shape_key_list(sub, MAX_KEYS)));
                if let Some(u) = sub.get("usage").and_then(|v| v.as_object()) {
                    parts.push(format!("usage{{{}}}", shape_key_list(u, MAX_KEYS)));
                }
            } else if let Some(u) = val.get("usage").and_then(|v| v.as_object()) {
                parts.push(format!("usage{{{}}}", shape_key_list(u, MAX_KEYS)));
            }
        }
        serde_json::Value::Array(arr) => {
            let first = arr.first().map(describe_value_shape).unwrap_or_else(|| "?".to_string());
            parts.push(format!("array[{} item] pertama: {first}", arr.len()));
        }
        _ => parts.push("bukan objek/array JSON".to_string()),
    }
    let joined = parts.join(" > ");
    if joined.len() > MAX_LEN {
        format!("{}…", joined.chars().take(MAX_LEN - 1).collect::<String>())
    } else {
        joined
    }
}

/// Bentuk respons mentah Server Action: ambil baris JSON pertama yang
/// bisa diparse lalu gambarkan strukturnya (nama key saja). None bila
/// tidak ada satu pun baris JSON (respons kosong / bukan JSON).
fn summarize_response_shape(body: &str) -> Option<String> {
    for line in body.lines() {
        let trimmed = line.trim();
        let Some(start) = trimmed.find(['{', '[']) else { continue };
        if let Ok(val) = serde_json::from_str::<serde_json::Value>(&trimmed[start..]) {
            return Some(describe_value_shape(&val));
        }
    }
    None
}

/// Batas discovery (v1.0.27): maks 48 chunk JS (v1.0.29; dulu 24,
/// sebelumnya 12) dan maks total unduhan 8 MiB, supaya bundle yang
/// membesar / terpecah lebih banyak tetap terjangkau tanpa mengunduh
/// tanpa batas. Naik 24 → 48 karena laporan user 9 Des 14:06 WIB:
/// 112 path JS ditemukan tapi hanya 24 yang terpindai. Pelengkap
/// murah saja; perbaikan utamanya jalur in-page.
const MAX_DISCOVERY_CHUNKS: usize = 48;
const MAX_DISCOVERY_TOTAL_BYTES: usize = 8 * 1024 * 1024;
/// Maks nama action mirip Subscription yang dilaporkan (nama saja).
const MAX_SIMILAR_NAMES: usize = 8;
/// Maks SEMUA nama action yang dilaporkan (nama saja, v1.0.28).
const MAX_ACTION_NAMES: usize = 8;
/// Halaman yang dipindai discovery selain homepage (v1.0.28).
///
/// Bukti yang menentukan: laporan user 9 Des 13:41 WIB — di seluruh
/// 1,0 MB chunk homepage hanya ada SATU `createServerReference` dan
/// NOL `fetchSubscriptionAction`. Action langganan diduga hidup di
/// chunk halaman yang menampilkan kuota (pengaturan), bukan homepage.
/// Route `/settings` BUKAN tebakan: ldjx7 memakai regex
/// `^/(settings|profile|account)\b` untuk halaman-halaman muse.ai,
/// dan fungsi `preloadHatchSettingsData`-nya menunjukkan data
/// pengaturan (termasuk langganan) dimuat dari halaman pengaturan.
/// `/profile` dan `/account` TIDAK dipindai — tidak ada bukti
/// keduanya menampilkan kuota; `/settings/billing` juga tidak
/// (tidak ada bukti route itu ada).
const DISCOVERY_EXTRA_PAGES: [&str; 1] = ["/settings"];

/// Laporan tahap demi tahap hasil discovery ID action (v1.0.27).
///
/// Dibangun supaya kegagalan discovery BISA dibedakan: homepage gagal
/// vs 0 path JS vs 0 `createServerReference` vs nama action tidak ada.
/// Hanya berisi hitungan, status HTTP, contoh path chunk, dan NAMA
/// action — TIDAK PERNAH nilai cookie / token / isi body / isi JS.
#[derive(Debug, Clone, Default)]
pub struct DiscoveryReport {
    /// Status HTTP GET halaman utama; None = gagal jaringan.
    pub homepage_status: Option<u16>,
    /// Ukuran HTML homepage dalam byte (0 bila GET gagal).
    pub html_bytes: usize,
    /// Jumlah path `/_next/static/*.js` unik di HTML.
    pub js_paths_found: usize,
    /// Contoh path JS (maks 2) supaya terlihat pola chunk-nya.
    pub js_path_sample: Vec<String>,
    /// Jumlah chunk yang berhasil diunduh.
    pub js_downloaded: usize,
    /// Jumlah chunk yang gagal diunduh (jaringan / HTTP non-sukses).
    pub js_failed: usize,
    /// Total byte chunk yang terunduh.
    pub js_total_bytes: usize,
    /// Jumlah chunk yang mengandung `createServerReference`.
    pub chunks_with_csr: usize,
    /// Total kemunculan `createServerReference` di semua chunk.
    pub csr_count: usize,
    /// Total kemunculan string `fetchSubscriptionAction`.
    pub fetch_sub_occurrences: usize,
    /// Nama action yang mengandung "subscription" (tanpa memandang
    /// huruf besar/kecil) di dekat `createServerReference` — NAMA SAJA,
    /// maks 8, tanpa ID. Petunjuk bila action diganti nama.
    pub similar_names: Vec<String>,
    /// SEMUA nama action `createServerReference` yang ditemukan di
    /// chunk yang dipindai (v1.0.28) — NAMA SAJA, maks 8, tanpa ID.
    /// Menjawab "action yang 1x di homepage itu sebenarnya apa" dan
    /// apakah ada aksi kuota/langganan dengan nama lain.
    pub all_action_names: Vec<String>,
    /// Halaman yang sudah dipindai ("/" selalu pertama, lalu
    /// `DISCOVERY_EXTRA_PAGES` bila homepage tidak menghasilkan ID).
    pub pages_scanned: Vec<String>,
    /// Satu baris ringkas per halaman tambahan yang dipindai
    /// (v1.0.28), mis. "/settings → HTTP 200, 12.3 KB; 3 path JS;
    /// CSR 1x di 1 chunk; fetchSubscriptionAction 0x". Homepage
    /// tidak ada di sini — baris pertamanya sudah ada di summary().
    pub other_page_lines: Vec<String>,
    /// Apakah ID `fetchSubscriptionAction` akhirnya ditemukan.
    pub id_found: bool,
}

impl DiscoveryReport {
    fn format_bytes(n: usize) -> String {
        if n >= 1024 * 1024 {
            format!("{:.1} MB", n as f64 / 1024.0 / 1024.0)
        } else if n >= 1024 {
            format!("{:.1} KB", n as f64 / 1024.0)
        } else {
            format!("{n} B")
        }
    }

    /// Satu baris ringkas untuk diagnostik (tampil di dashboard).
    pub fn summary(&self) -> String {
        let home = match self.homepage_status {
            Some(s) => format!("GET / → HTTP {s}, {}", Self::format_bytes(self.html_bytes)),
            None => "GET / gagal (jaringan)".to_string(),
        };
        let sample = if self.js_path_sample.is_empty() {
            "-".to_string()
        } else {
            self.js_path_sample.join(", ")
        };
        let similar = if self.similar_names.is_empty() {
            "-".to_string()
        } else {
            self.similar_names.join(", ")
        };
        let all_names = if self.all_action_names.is_empty() {
            "-".to_string()
        } else {
            self.all_action_names.join(", ")
        };
        let mut out = format!(
            "{home}; {} path JS (cth: {sample}); {} terunduh ({}), {} gagal; createServerReference {}x di {} chunk; fetchSubscriptionAction {}x; nama mirip Subscription: {similar}; nama action: {all_names}",
            self.js_paths_found,
            self.js_downloaded,
            Self::format_bytes(self.js_total_bytes),
            self.js_failed,
            self.csr_count,
            self.chunks_with_csr,
            self.fetch_sub_occurrences,
        );
        // v1.0.28: hasil pindai halaman tambahan (pengaturan) ikut
        // dilaporkan — halaman mana yang dipindai + hasilnya.
        for line in &self.other_page_lines {
            out.push_str(" | ");
            out.push_str(line);
        }
        out
    }

    /// Catatan halaman tambahan yang dipindai (v1.0.28) — ditempel
    /// di akhir alasan gagal supaya jelas discovery tidak berhenti
    /// di homepage. Kosong bila hanya homepage yang dipindai.
    fn extra_pages_note(&self) -> String {
        if self.other_page_lines.is_empty() {
            String::new()
        } else {
            format!("; halaman lain dipindai: {}", self.other_page_lines.join(" | "))
        }
    }

    /// Alasan gagal yang membedakan tiap tahap (dipakai sebagai
    /// `reason` diagnostik stage `discovery`).
    pub fn failure_reason(&self) -> String {
        if self.homepage_status.is_none() {
            return "Discovery gagal: GET / gagal (jaringan) — homepage tidak bisa diunduh".to_string();
        }
        let status = self.homepage_status.unwrap_or(0);
        if !(200..300).contains(&status) {
            return format!(
                "Discovery gagal: GET / balas HTTP {status} — homepage tidak bisa dibaca{}",
                self.extra_pages_note()
            );
        }
        if self.js_paths_found == 0 {
            return format!(
                "Discovery gagal: GET / OK tapi 0 path /_next/static/*.js ditemukan di HTML (struktur homepage berubah?){}",
                self.extra_pages_note()
            );
        }
        if self.js_downloaded == 0 {
            return format!(
                "Discovery gagal: {} path JS ditemukan tapi tidak satu pun chunk berhasil diunduh{}",
                self.js_paths_found,
                self.extra_pages_note()
            );
        }
        if self.csr_count == 0 {
            return format!(
                "Discovery gagal: {} chunk terunduh ({}) tapi 0 createServerReference — bundle JS tidak memakai pola Server Action yang dikenal{}",
                self.js_downloaded,
                Self::format_bytes(self.js_total_bytes),
                self.extra_pages_note()
            );
        }
        if self.fetch_sub_occurrences == 0 {
            let mut r = format!(
                "Discovery gagal: {} createServerReference di {} chunk tapi 'fetchSubscriptionAction' tidak muncul di chunk mana pun (action diganti nama / dipindah?)",
                self.csr_count, self.chunks_with_csr
            );
            if !self.similar_names.is_empty() {
                r.push_str(&format!("; nama mirip Subscription: {}", self.similar_names.join(", ")));
            }
            // v1.0.28: enumerasi SEMUA nama action — inilah jawaban
            // "action yang 1x itu sebenarnya apa".
            if !self.all_action_names.is_empty() {
                r.push_str(&format!("; semua nama action: {}", self.all_action_names.join(", ")));
            }
            r.push_str(&self.extra_pages_note());
            return r;
        }
        "Discovery gagal: 'fetchSubscriptionAction' muncul tapi tidak ada ID hex 32–64 di dekatnya (pola createServerReference berubah?)".to_string()
    }
}

/// Ambil ID action dari SATU kemunculan `fetchSubscriptionAction`:
/// jendela 220 karakter sebelumnya (pola ldjx7), cari
/// `createServerReference` terakhir di jendela itu, lalu pecah
/// berdasarkan `"` dari belakang dan cari bagian hex 32–64 karakter
/// (ID action). None bila kemunculan ini tidak punya ID di jendelanya.
fn sub_action_id_near_occurrence(js: &str, pos: usize) -> Option<String> {
    let window_start = pos.saturating_sub(220);
    let slice = &js[window_start..pos];
    let ref_idx = slice.rfind("createServerReference").unwrap_or(0);
    for part in slice[ref_idx..].split('"').rev() {
        if (32..=64).contains(&part.len()) && part.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Some(part.to_string());
        }
    }
    None
}

/// Semua ID `fetchSubscriptionAction` di satu chunk (unik, sesuai
/// urutan kemunculan). v1.0.27: dulu hanya kemunculan PERTAMA yang
/// diperiksa — bila kemunculan pertama tidak punya ID di jendelanya
/// tapi kemunculan lain punya, ID terlewat.
fn extract_sub_action_ids_from_script(js: &str) -> Vec<String> {
    let needle = "fetchSubscriptionAction";
    let mut out: Vec<String> = Vec::new();
    for (pos, _) in js.match_indices(needle) {
        if let Some(id) = sub_action_id_near_occurrence(js, pos) {
            if !out.contains(&id) {
                out.push(id);
            }
        }
    }
    out
}

fn extract_sub_action_id_from_script(js: &str) -> Option<String> {
    extract_sub_action_ids_from_script(js).into_iter().next()
}

/// Hitung kemunculan `createServerReference` di satu chunk.
fn count_create_server_references(js: &str) -> usize {
    js.match_indices("createServerReference").count()
}

/// Nama action yang mengandung "subscription" (tanpa memandang huruf
/// besar/kecil) di dekat `createServerReference` — mis.
/// `fetchUserSubscriptionAction` bila action diganti nama. Hanya NAMA
/// yang dikembalikan (maks `MAX_SIMILAR_NAMES`), tanpa ID / nilai.
fn extract_subscription_like_action_names(js: &str) -> Vec<String> {
    let mut names: Vec<String> = Vec::new();
    for (pos, _) in js.match_indices("createServerReference") {
        // Potongan 400 byte — pakai `get` supaya tidak panic bila
        // batasnya membelah karakter UTF-8 di JS yang tidak ASCII.
        let Some(after) = js.get(pos..js.len().min(pos + 400)) else { continue };
        // String berpetik di dalam pemanggilan createServerReference:
        // ID hex, argumen lain, lalu nama action.
        let mut rest = after;
        while let Some(start) = rest.find('"') {
            let inner = &rest[start + 1..];
            let Some(end) = inner.find('"') else { break };
            let candidate = &inner[..end];
            if candidate.to_ascii_lowercase().contains("subscription")
                && candidate != "fetchSubscriptionAction"
                && !names.contains(&candidate.to_string())
            {
                names.push(candidate.to_string());
                if names.len() >= MAX_SIMILAR_NAMES {
                    return names;
                }
            }
            rest = &inner[end + 1..];
        }
    }
    names
}

/// SEMUA nama action di dekat `createServerReference` (v1.0.28) —
/// string berpetik yang diakhiri "Action" dan berbentuk identifier
/// (mis. `fetchSubscriptionAction`, `getAccountAction`). Hanya NAMA
/// yang dikembalikan (maks `MAX_ACTION_NAMES`), tanpa ID / nilai.
/// ID hex tidak mungkin lolos filter ini ("Action" mengandung huruf
/// non-hex) — tapi guard hex tetap dipasang supaya nama tidak pernah
/// menjadi jalur bocornya ID.
fn extract_all_action_names(js: &str) -> Vec<String> {
    let mut names: Vec<String> = Vec::new();
    for (pos, _) in js.match_indices("createServerReference") {
        // Potongan 400 byte — pakai `get` supaya tidak panic bila
        // batasnya membelah karakter UTF-8 di JS yang tidak ASCII.
        let Some(after) = js.get(pos..js.len().min(pos + 400)) else { continue };
        let mut rest = after;
        while let Some(start) = rest.find('"') {
            let inner = &rest[start + 1..];
            let Some(end) = inner.find('"') else { break };
            let candidate = &inner[..end];
            let looks_like_name = (4..=80).contains(&candidate.len())
                && candidate.ends_with("Action")
                && candidate
                    .chars()
                    .next()
                    .map(|c| c.is_ascii_alphabetic() || c == '_')
                    .unwrap_or(false)
                && candidate
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$')
                && !candidate.bytes().all(|b| b.is_ascii_hexdigit());
            if looks_like_name && !names.contains(&candidate.to_string()) {
                names.push(candidate.to_string());
                if names.len() >= MAX_ACTION_NAMES {
                    return names;
                }
            }
            rest = &inner[end + 1..];
        }
    }
    names
}

/// Cari ID action `fetchSubscriptionAction` segar di bundle JS +
/// laporkan tahap demi tahap (v1.0.27). Berhenti lebih awal begitu ID
/// ditemukan (laporan saat itu mencerminkan pekerjaan sejauh itu);
/// bila tidak ditemukan, SEMUA chunk (maks 48, total maks 8 MiB)
/// sudah dipindai dan laporan menjelaskan tepat di mana gagalnya.
///
/// v1.0.28: bila homepage tidak menghasilkan ID, pindai juga halaman
/// pengaturan (`/settings`) dengan pola yang sama — chunk yang sama
/// TIDAK diunduh dua kali (deduplikasi per path), dan anggaran
/// 48 chunk / 8 MiB berlaku TOTAL untuk semua halaman.
///
/// KEAMANAN: laporan hanya berisi hitungan, status HTTP, contoh path
/// chunk, dan NAMA action — tidak pernah nilai cookie / token / isi
/// body / isi JS.
/// Hasil pemindaian SATU chunk JS.
struct ChunkScan {
    csr: usize,
    fetch_sub: usize,
    similar: Vec<String>,
    actions: Vec<String>,
    id: Option<String>,
}

/// Pindai isi satu chunk JS: hitung `createServerReference`,
/// kemunculan `fetchSubscriptionAction`, nama-nama action, dan ID
/// bila ada.
fn scan_chunk_js(js: &str) -> ChunkScan {
    ChunkScan {
        csr: count_create_server_references(js),
        fetch_sub: js.match_indices("fetchSubscriptionAction").count(),
        similar: extract_subscription_like_action_names(js),
        actions: extract_all_action_names(js),
        id: extract_sub_action_id_from_script(js),
    }
}

/// Path `/_next/static/*.js` unik di satu HTML, sesuai urutan
/// kemunculan. Batas unduhan (48 chunk / 8 MiB) ditegakkan pemanggil
/// — di sini SEMUA path yang ditemukan dilaporkan supaya laporan
/// menyebut jumlah sebenarnya.
fn extract_js_paths(html: &str) -> Vec<String> {
    let mut paths: Vec<String> = Vec::new();
    let mut rest = html;
    while let Some(idx) = rest.find("/_next/static/") {
        let sub = &rest[idx..];
        if let Some(end) = sub.find(['"', '\'']) {
            let path = &sub[..end];
            if path.ends_with(".js") && !paths.contains(&path.to_string()) {
                paths.push(path.to_string());
            }
            rest = &sub[end..];
        } else {
            break;
        }
    }
    paths
}

/// Cari ID action `fetchSubscriptionAction` segar di bundle JS +
/// laporkan tahap demi tahap (v1.0.27, multi-halaman v1.0.28).
///
/// Urutan: homepage dulu; bila tidak menghasilkan ID, lanjut ke
/// `/settings` dengan pola yang sama. Berhenti lebih awal begitu ID
/// ditemukan (laporan saat itu mencerminkan pekerjaan sejauh itu).
/// Chunk yang sama di dua halaman hanya diunduh + dipindai sekali,
/// dan anggaran 48 chunk / 8 MiB berlaku TOTAL untuk semua halaman.
///
/// KEAMANAN: laporan hanya berisi hitungan, status HTTP, contoh path
/// chunk, dan NAMA action — tidak pernah nilai cookie / token / isi
/// body / isi JS.
async fn discover_sub_action_id(
    client: &reqwest::Client,
    cookie_header: &str,
    origin: &str,
) -> (Option<String>, DiscoveryReport) {
    let mut report = DiscoveryReport::default();
    // Hasil pindai per path chunk — dipakai ulang untuk halaman lain
    // yang merujuk chunk yang sama, dan untuk menghitung statistik
    // per halaman tanpa mengunduh ulang.
    let mut scanned: std::collections::HashMap<String, ChunkScan> = std::collections::HashMap::new();
    // Path yang sudah dicoba diunduh (sukses/gagal) — dedup unduhan.
    let mut attempted: std::collections::HashSet<String> = std::collections::HashSet::new();
    // Semua path unik yang ditemukan di halaman mana pun.
    let mut seen_paths: std::collections::HashSet<String> = std::collections::HashSet::new();
    for page_path in std::iter::once("/").chain(DISCOVERY_EXTRA_PAGES.iter().copied()) {
        let is_home = page_path == "/";
        let resp = match client
            .get(format!("{origin}{page_path}"))
            .headers(muse_headers(cookie_header))
            .send()
            .await
        {
            Ok(r) => r,
            Err(_) => {
                // GET / gagal jaringan = host tidak terjangkau — tidak
                // ada gunanya mencoba halaman lain. /settings gagal
                // jaringan dicatat lalu discovery selesai.
                if is_home {
                    return (None, report);
                }
                report.pages_scanned.push(page_path.to_string());
                report
                    .other_page_lines
                    .push(format!("{page_path} → GET gagal (jaringan)"));
                continue;
            }
        };
        let status = resp.status().as_u16();
        report.pages_scanned.push(page_path.to_string());
        if is_home {
            report.homepage_status = Some(status);
        }
        // Halaman non-sukses (mis. 404/500) BUKAN halaman aplikasi —
        // jangan pindai HTML-nya untuk chunk (halaman error Next.js
        // pun bisa memuat tag `/_next/static/` yang menyesatkan).
        // Tapi homepage 404 tidak membuktikan /settings juga 404 —
        // halaman lain tetap dicoba (v1.0.28).
        if !resp.status().is_success() {
            if !is_home {
                report
                    .other_page_lines
                    .push(format!("{page_path} → HTTP {status} (tidak dipindai)"));
            }
            continue;
        }
        let Ok(html) = resp.text().await else {
            if !is_home {
                report
                    .other_page_lines
                    .push(format!("{page_path} → HTTP {status}, gagal baca body"));
            }
            continue;
        };
        if is_home {
            report.html_bytes = html.len();
        }
        let paths = extract_js_paths(&html);
        for p in &paths {
            seen_paths.insert(p.clone());
        }
        report.js_paths_found = seen_paths.len();
        if is_home {
            report.js_path_sample = paths
                .iter()
                .take(2)
                .map(|p| {
                    if p.chars().count() > 80 {
                        format!("{}…", p.chars().take(79).collect::<String>())
                    } else {
                        p.clone()
                    }
                })
                .collect();
        }
        let mut budget_hit = false;
        for path in &paths {
            if attempted.contains(path) {
                continue;
            }
            attempted.insert(path.clone());
            if attempted.len() > MAX_DISCOVERY_CHUNKS || report.js_total_bytes >= MAX_DISCOVERY_TOTAL_BYTES {
                budget_hit = true;
                break;
            }
            let Ok(resp) = client
                .get(format!("{origin}{path}"))
                .headers(muse_headers(cookie_header))
                .send()
                .await
            else {
                report.js_failed += 1;
                continue;
            };
            if !resp.status().is_success() {
                report.js_failed += 1;
                continue;
            }
            let Ok(js) = resp.text().await else {
                report.js_failed += 1;
                continue;
            };
            report.js_downloaded += 1;
            report.js_total_bytes += js.len();
            let scan = scan_chunk_js(&js);
            if scan.csr > 0 {
                report.chunks_with_csr += 1;
                report.csr_count += scan.csr;
            }
            report.fetch_sub_occurrences += scan.fetch_sub;
            for name in &scan.similar {
                if !report.similar_names.contains(name) && report.similar_names.len() < MAX_SIMILAR_NAMES {
                    report.similar_names.push(name.clone());
                }
            }
            for name in &scan.actions {
                if !report.all_action_names.contains(name) && report.all_action_names.len() < MAX_ACTION_NAMES {
                    report.all_action_names.push(name.clone());
                }
            }
            let found = scan.id.clone();
            scanned.insert(path.clone(), scan);
            if let Some(id) = found {
                report.id_found = true;
                return (Some(id), report);
            }
        }
        if !is_home {
            // Statistik halaman ini — dihitung dari cache pindai
            // (termasuk chunk yang sudah dipindai di homepage).
            let mut p_csr = 0usize;
            let mut p_csr_chunks = 0usize;
            let mut p_fetch = 0usize;
            for path in &paths {
                if let Some(scan) = scanned.get(path) {
                    if scan.csr > 0 {
                        p_csr_chunks += 1;
                        p_csr += scan.csr;
                    }
                    p_fetch += scan.fetch_sub;
                }
            }
            let mut line = format!(
                "{page_path} → HTTP {status}, {}; {} path JS; CSR {p_csr}x di {p_csr_chunks} chunk; fetchSubscriptionAction {p_fetch}x",
                DiscoveryReport::format_bytes(html.len()),
                paths.len(),
            );
            if budget_hit {
                line.push_str(&format!(" (batas {} chunk / {} MiB habis — sebagian chunk tidak dipindai)", MAX_DISCOVERY_CHUNKS, MAX_DISCOVERY_TOTAL_BYTES / 1024 / 1024));
            }
            report.other_page_lines.push(line);
        }
    }
    (None, report)
}

/// Potongan isi body error server untuk diagnostik (v1.0.26) —
///
/// Body error dipotong maks 300 karakter, tag HTML dihilangkan,
/// whitespace diratakan, supaya tampil rapi di dashboard. Bila body
/// kosong, kembalikan "body error kosong".
///
/// KEAMANAN: body ini datang dari server sebagai jawaban atas POST
/// kita — server tidak pernah menggemakan cookie / auth_token /
/// notary kita di body error. Nilai kredensial TIDAK PERNAH disalin
/// ke diagnostik; yang masuk hanya teks penolakan server.
const MAX_ERROR_BODY_CHARS: usize = 300;

fn error_body_snippet(body: &str) -> String {
    let stripped = strip_html_tags(body);
    let one_line = stripped.split_whitespace().collect::<Vec<_>>().join(" ");
    if one_line.is_empty() {
        return "body error kosong".to_string();
    }
    if one_line.chars().count() > MAX_ERROR_BODY_CHARS {
        let s: String = one_line.chars().take(MAX_ERROR_BODY_CHARS).collect();
        format!("{s}…")
    } else {
        one_line
    }
}

/// Hilangkan tag `<...>` (best-effort, tiap tag diganti satu spasi)
/// supaya halaman error HTML terbaca sebagai teks biasa. Bukan parser
/// HTML — cukup untuk potongan diagnostik.
fn strip_html_tags(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_tag = false;
    for c in s.chars() {
        match c {
            '<' => in_tag = true,
            '>' => {
                in_tag = false;
                out.push(' ');
            }
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    out
}

/// Alasan POST Server Action gagal — dibedakan jaringan vs HTTP.
/// Untuk HTTP, body error server ditangkap (dipotong, lihat
/// `error_body_snippet`) supaya penolakan bisa dibaca di diagnostik.
enum SubPostError {
    Network,
    Http { status: u16, body: String },
}

impl SubPostError {
    fn reason(&self) -> String {
        match self {
            SubPostError::Network => "POST fetchSubscriptionAction gagal (jaringan)".to_string(),
            SubPostError::Http { status, .. } => format!("POST fetchSubscriptionAction gagal (HTTP {status})"),
        }
    }

    /// HTTP 4xx = masalah di sisi permintaan (mis. 409: action ID
    /// basi / routing action ditolak) — layak dicoba ulang dengan ID
    /// action segar dari discovery. 5xx = masalah server, jaringan =
    /// tidak ada gunanya mencoba ulang.
    fn is_retryable_http(&self) -> bool {
        matches!(self, SubPostError::Http { status, .. } if (400..500).contains(status))
    }

    fn http_status(&self) -> Option<u16> {
        match self {
            SubPostError::Http { status, .. } => Some(*status),
            SubPostError::Network => None,
        }
    }

    /// Potongan isi body error server (None bila jaringan — tidak ada body).
    fn body_snippet(&self) -> Option<String> {
        match self {
            SubPostError::Http { body, .. } => Some(body.clone()),
            SubPostError::Network => None,
        }
    }
}

/// POST mentah ke Server Action: kembalikan body apa adanya supaya
/// pemanggil bisa membedakan "jaringan/HTTP gagal" (stage `post`)
/// dari "respons diterima tapi tidak dikenali parser" (stage `parse`)
/// dan menggambarkan bentuknya. Sebelum v1.0.25 fungsi ini langsung
/// mengembalikan None untuk SEMUA kegagalan — gagalnya diam total.
async fn post_sub_action_raw(client: &reqwest::Client, cookie_header: &str, action_id: &str, origin: &str) -> Result<String, SubPostError> {
    let mut h = muse_headers(cookie_header);
    h.insert(reqwest::header::ACCEPT, reqwest::header::HeaderValue::from_static("text/x-component"));
    h.insert(reqwest::header::CONTENT_TYPE, reqwest::header::HeaderValue::from_static("text/plain;charset=UTF-8"));
    if let Ok(v) = reqwest::header::HeaderValue::from_str(action_id) {
        h.insert(reqwest::header::HeaderName::from_static("next-action"), v);
    }
    let resp = client
        .post(format!("{origin}/"))
        .headers(h)
        .body("[{\"includeAgreement\":true}]")
        .send()
        .await
        .map_err(|_| SubPostError::Network)?;
    if !resp.status().is_success() {
        // v1.0.26: tangkap body error server (dipotong) — inilah yang
        // menjelaskan penolakan (mis. 409 karena ID action basi).
        let status = resp.status().as_u16();
        let text = resp.text().await.unwrap_or_default();
        return Err(SubPostError::Http { status, body: error_body_snippet(&text) });
    }
    resp.text().await.map_err(|_| SubPostError::Network)
}

pub async fn fetch_account_status(state: &AuthState, client: &reqwest::Client, cookie_header: &str) -> Outcome<AccountStatus> {
    fetch_account_status_with_origin(state, client, cookie_header, MUSE_ORIGIN).await
}

/// Alur lengkap dengan origin yang bisa diganti (untuk test: server
/// mock lokal). Produksi selalu memakai MUSE_ORIGIN.
async fn fetch_account_status_with_origin(state: &AuthState, client: &reqwest::Client, cookie_header: &str, origin: &str) -> Outcome<AccountStatus> {
    match auth_check(client, cookie_header, origin).await {
        Outcome::NeedsAuth(m) => {
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::new("auth", m)));
        }
        Outcome::FallbackWebView(m) => {
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::new("auth", m)));
        }
        _ => {}
    }
    let action_id = state
        .sub_action_id
        .lock()
        .ok()
        .and_then(|g| g.clone())
        .unwrap_or_else(|| DEFAULT_SUB_ACTION_ID.to_string());
    // POST 1: action ID yang di-cache.
    let body = match post_sub_action_raw(client, cookie_header, &action_id, origin).await {
        Ok(b) => b,
        Err(e) => {
            // v1.0.26 — laporan user 9 Des 12:31 WIB (akun Elio):
            // POST 1 gagal HTTP 409. Dulu alur langsung menyerah di sini
            // dan discovery TIDAK PERNAH dijalankan pada HTTP error,
            // padahal 409 diduga kuat karena action ID basi (Muse
            // redeploy). Sekarang: pada HTTP 4xx, cari ID segar di
            // bundle JS dan coba ulang sekali sebelum menyerah.
            if e.is_retryable_http() {
                return retry_post_after_http_error(state, client, cookie_header, origin, &action_id, &e).await;
            }
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                "post",
                e.reason(),
                e.body_snippet(),
            )));
        }
    };
    if let Some((qt, qp, qd)) = parse_subscription_response(&body) {
        return Outcome::ok(AccountStatus { quota_text: qt, quota_percent: qp, quota_detail: Some(qd), token_diagnostic: None });
    }
    // Respons diterima tapi parser tidak mengenalinya — simpan bentuknya.
    let shape = summarize_response_shape(&body);
    // Discovery: cari ID action segar di bundle JS.
    match discover_sub_action_id(client, cookie_header, origin).await {
        (Some(fresh), _) if fresh != action_id => {
            if let Ok(mut g) = state.sub_action_id.lock() {
                *g = Some(fresh.clone());
            }
            match post_sub_action_raw(client, cookie_header, &fresh, origin).await {
                Ok(body2) => {
                    if let Some((qt, qp, qd)) = parse_subscription_response(&body2) {
                        return Outcome::ok(AccountStatus { quota_text: qt, quota_percent: qp, quota_detail: Some(qd), token_diagnostic: None });
                    }
                    let shape2 = summarize_response_shape(&body2).or(shape);
                    return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                        "parse",
                        "Respons action diterima tapi bentuknya tidak dikenali parser (tidak ada objek usage yang dikenal)",
                        shape2,
                    )));
                }
                Err(e) => {
                    return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                        "post",
                        e.reason(),
                        e.body_snippet(),
                    )));
                }
            }
        }
        (Some(_), _) => {
            // Discovery berhasil tapi ID-nya sama — parse-lah yang gagal.
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                "parse",
                "Respons action diterima tapi bentuknya tidak dikenali parser (tidak ada objek usage yang dikenal)",
                shape,
            )));
        }
        (None, report) => {
            // v1.0.27: alasan membedakan tahap gagalnya + laporan
            // discovery tahap demi tahap sebagai shape.
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                "discovery",
                format!("{} — respons pertama tetap tidak bisa diparse", report.failure_reason()),
                Some(report.summary()),
            )));
        }
    }
}

/// Coba ulang POST Server Action setelah HTTP 4xx (v1.0.26): jalankan
/// discovery untuk ID action segar, lalu POST sekali lagi dengan ID
/// itu. Bila ID segar sama dengan yang lama atau discovery gagal,
/// laporkan gagal dengan alasan yang membedakan kedua percobaan itu.
async fn retry_post_after_http_error(
    state: &AuthState,
    client: &reqwest::Client,
    cookie_header: &str,
    origin: &str,
    action_id: &str,
    first_err: &SubPostError,
) -> Outcome<AccountStatus> {
    let first_status = first_err.http_status().unwrap_or(0);
    match discover_sub_action_id(client, cookie_header, origin).await {
        (Some(fresh), _) if fresh != action_id => {
            if let Ok(mut g) = state.sub_action_id.lock() {
                *g = Some(fresh.clone());
            }
            match post_sub_action_raw(client, cookie_header, &fresh, origin).await {
                Ok(body2) => {
                    if let Some((qt, qp, qd)) = parse_subscription_response(&body2) {
                        return Outcome::ok(AccountStatus { quota_text: qt, quota_percent: qp, quota_detail: Some(qd), token_diagnostic: None });
                    }
                    let shape2 = summarize_response_shape(&body2);
                    return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                        "parse",
                        "Respons action diterima tapi bentuknya tidak dikenali parser (tidak ada objek usage yang dikenal)",
                        shape2,
                    )));
                }
                Err(e2) => {
                    let second = match &e2 {
                        SubPostError::Http { status, .. } => format!("ID segar HTTP {status}"),
                        SubPostError::Network => "ID segar gagal (jaringan)".to_string(),
                    };
                    return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                        "post",
                        format!("POST fetchSubscriptionAction gagal dua kali: ID lama HTTP {first_status}, {second}"),
                        e2.body_snippet(),
                    )));
                }
            }
        }
        (Some(_), _) => Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
            "post",
            format!("POST fetchSubscriptionAction gagal (HTTP {first_status}); ID action segar di bundle JS sama dengan yang dipakai — tidak ada ID lain untuk dicoba"),
            first_err.body_snippet(),
        ))),
        (None, report) => Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
            "post",
            format!("POST fetchSubscriptionAction gagal (HTTP {first_status}); pencarian ID action segar di bundle JS tidak menemukan ID (discovery gagal) — {}", report.summary()),
            first_err.body_snippet(),
        ))),
    }
}

// ---------------------------------------------------------------------------
// Kuota in-page via Turbopack (v1.0.29) — baca token DARI DALAM tab
// WebView akun yang sudah login.
// ---------------------------------------------------------------------------
//
// Latar: laporan user 9 Des 14:06 WIB (akun Elio, dari v1.0.28) —
// POST langsung ke `https://muse.ai/` dengan header `next-action`
// TERBUKTI mati (HTTP 409 "Server Action unavailable."), dan
// pemindaian bundle mentok di anggaran (112 path JS ditemukan, hanya
// 24 yang terpindai) — bukti "action tidak ada" tidak konklusif.
// Pendekatan bundle-scanning sudah mencapai batas praktisnya.
//
// Jalur ini (port pola `session_manager.rs` ldjx7 — pemindai
// `globalThis.TURBOPACK` + pemanggil action di dalam halaman via
// fungsi modul `tp.i(modId)` / `callServer` /
// `preloadHatchSettingsData`) melewati sepenuhnya soal routing POST
// + pemindaian bundle: aksi dipanggil dari konteks halaman yang
// sudah login, dengan runtime halaman itu sendiri.
//
// Alur (lihat `cookies::fetch_quota_in_page`): resolve webview tab
// akun → tunggu halaman selesai dimuat → evaluasi `IN_PAGE_QUOTA_JS`
// (menjalankan pemindai + pemanggil async, hasilnya disimpan di
// `window.__musehubQuotaResult`) → poll `IN_PAGE_QUOTA_POLL_JS`
// sampai hasil ada → `parse_in_page_result`.
//
// KEAMANAN: JS di bawah TIDAK PERNAH membaca cookie / localStorage /
// token — ia hanya memindai sumber fungsi modul yang sudah dimuat
// halaman (nama action saja), memanggil aksi kuota dengan argumen
// `{ includeAgreement: true }`, dan mengembalikan node langganan
// yang SUDAH dipangkas ke whitelist key kuota (`pickQuotaNode`).
// Nilai di luar whitelist tidak pernah menyeberang ke Rust. Hasil
// evaluasi juga tidak pernah di-log.

/// Script pemindai + pemanggil aksi kuota di dalam halaman (dijalankan
/// sekali via `Webview::eval`; hasilnya dipoll lewat
/// `IN_PAGE_QUOTA_POLL_JS`). Mengembalikan string "started" atau
/// "already-running" secara sinkron; hasil async disimpan sebagai
/// string JSON di `window.__musehubQuotaResult`.
///
/// Bentuk hasil: `{"stage": ..., "action_names": [...], "node": <node
/// langganan yang sudah dipangkas>|null, "via": "module"|"preload"|
/// "callserver"|"", "error": "<pesan error / bentuk hasil>"}`.
///
/// `stage`: "ok" | "no_turbopack" | "wrong_host" | "no_runtime" |
/// "no_action" | "no_call_path" | "call_failed" | "no_quota_node" |
/// "eval_error".
pub const IN_PAGE_QUOTA_JS: &str = r#"(() => {
  if (window.__musehubQuotaRunning) return "already-running";
  window.__musehubQuotaRunning = true;
  window.__musehubQuotaResult = null;
  (async () => {
    var out = { stage: "no_turbopack", action_names: [], node: null, via: "", error: "" };
    function finish() {
      try { window.__musehubQuotaResult = JSON.stringify(out); } catch (e) { window.__musehubQuotaResult = JSON.stringify({ stage: "eval_error", action_names: [], node: null, via: "", error: "stringify gagal" }); }
      window.__musehubQuotaRunning = false;
    }
    try {
      var host = location.hostname || "";
      if (host !== "muse.ai" && !host.endsWith(".muse.ai")) { out.stage = "wrong_host"; out.error = host.slice(0, 80); finish(); return; }
      var QUOTA_KEYS = ["subscriptionType","subscription_type","tier","usageRowLabel","usage_row_label","usageRowValueLabel","usage_row_value_label","statusSubtitle","status_subtitle","usageRowFooter","usage_row_footer","topupRowLabel","topup_row_label","topupRowValueLabel","topup_row_value_label","topupBalance","topup_balance","topupTotal","topup_total","usage"];
      var USAGE_KEYS = ["state","percentUsed","percent_used","quotaStatus","quota_status","resetsAt","resets_at"];
      function pickQuotaNode(n) {
        if (!n || typeof n !== "object") return null;
        var sub = (n.subscription && typeof n.subscription === "object") ? n.subscription : n;
        var usage = sub.usage;
        if (!usage || typeof usage !== "object") return null;
        var hasState = ("state" in usage) || ("percentUsed" in usage) || ("percent_used" in usage) || ("quotaStatus" in usage) || ("quota_status" in usage);
        if (!hasState) return null;
        var o = {};
        for (var j = 0; j < QUOTA_KEYS.length; j++) {
          var k = QUOTA_KEYS[j];
          if (k === "usage") continue;
          if (k in sub) o[k] = sub[k];
        }
        var u = {};
        for (var m = 0; m < USAGE_KEYS.length; m++) { if (USAGE_KEYS[m] in usage) u[USAGE_KEYS[m]] = usage[USAGE_KEYS[m]]; }
        o.usage = u;
        if (sub.tier && typeof sub.tier === "object" && typeof sub.tier.name === "string") o.tier = { name: sub.tier.name };
        return o;
      }
      function findSubNode(v, depth) {
        if (depth > 4 || !v || typeof v !== "object") return null;
        var hit = pickQuotaNode(v);
        if (hit) return hit;
        if (Array.isArray(v)) {
          for (var i = 0; i < v.length; i++) { var r = findSubNode(v[i], depth + 1); if (r) return r; }
        } else {
          var keys = Object.keys(v);
          for (var j2 = 0; j2 < keys.length; j2++) { var r2 = findSubNode(v[keys[j2]], depth + 1); if (r2) return r2; }
        }
        return null;
      }
      function shapeOf(v, depth) {
        if (!v || typeof v !== "object") return typeof v;
        if (depth > 2) return "...";
        if (Array.isArray(v)) return "array[" + v.length + "]:" + (v.length ? shapeOf(v[0], depth + 1) : "?");
        var keys = Object.keys(v).slice(0, 10).sort();
        return "obj{" + keys.join(",") + "}";
      }
      var names = [];
      var subId = null, subModId = null, preloadModId = null;
      function noteName(nm) {
        if (typeof nm !== "string") return;
        if (nm.length < 4 || nm.length > 80) return;
        if (!/Action$/.test(nm)) return;
        if (names.indexOf(nm) === -1 && names.length < 8) names.push(nm);
      }
      function scanText(txt, prevNum) {
        if (!txt || typeof txt !== "string") return;
        if (txt.indexOf("createServerReference") === -1 && txt.indexOf("preloadHatchSettingsData") === -1) return;
        var re = /createServerReference\)\("([0-9a-f]{32,64})"[^)]*"([^"]+)"\)/g;
        var m;
        while ((m = re.exec(txt)) !== null) {
          noteName(m[2]);
          if (m[2] === "fetchSubscriptionAction") {
            subId = m[1];
            if (typeof prevNum === "number") subModId = prevNum;
          }
        }
        var idx = 0;
        while (true) {
          var pos = txt.indexOf("createServerReference", idx);
          if (pos === -1) break;
          idx = pos + 1;
          var win = txt.slice(pos, pos + 400);
          var q = /"([^"]{4,80})"/g;
          var qm;
          while ((qm = q.exec(win)) !== null) {
            var cand = qm[1];
            if (/^[0-9a-f]{32,64}$/.test(cand)) continue;
            noteName(cand);
            if (cand === "fetchSubscriptionAction" && !subId) {
              var before = win.slice(0, qm.index);
              var hm = before.match(/"([0-9a-f]{32,64})"/);
              if (hm) subId = hm[1];
            }
          }
        }
        if (txt.indexOf("preloadHatchSettingsData") !== -1) {
          var mp = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
          if (mp) preloadModId = parseInt(mp[1], 10);
        }
      }
      function scanFn(fn, prevNum) {
        var src = "";
        try { src = Function.prototype.toString.call(fn); } catch (e) { return; }
        scanText(src, prevNum);
      }
      function scanChunk(chunk) {
        if (!Array.isArray(chunk)) return;
        for (var i = 0; i < chunk.length; i++) {
          var item = chunk[i];
          if (Array.isArray(item)) { scanChunk(item); continue; }
          if (typeof item === "function") scanFn(item, (i > 0 && typeof chunk[i - 1] === "number") ? chunk[i - 1] : null);
        }
      }
      var tp = globalThis.TURBOPACK;
      var tpIsArray = Array.isArray(tp);
      if (tpIsArray) {
        tp.forEach(scanChunk);
        await new Promise(function (res) { setTimeout(res, 1200); });
        tp = globalThis.TURBOPACK;
        tpIsArray = Array.isArray(tp);
      }
      if (!tpIsArray && tp && tp.c && typeof tp.c.values === "function") {
        try {
          for (var mod of tp.c.values()) {
            if (!mod || !mod.exports) continue;
            var vals = Object.values(mod.exports);
            for (var vi = 0; vi < vals.length; vi++) {
              if (typeof vals[vi] === "function") scanFn(vals[vi], null);
            }
          }
        } catch (e) {}
      }
      if (!tp) { out.stage = "no_turbopack"; out.action_names = names; finish(); return; }
      out.action_names = names;
      var ctx = null;
      try {
        if (!tpIsArray && tp && typeof tp.push === "function") {
          tp.push(["__musehub_init__", 999999991, function (c) { window.__musehubTp = c; }]);
          tp.push(["__musehub_run__", { otherChunks: [], runtimeModuleIds: [999999991] }]);
          ctx = window.__musehubTp || null;
        }
      } catch (e) {}
      if (!subId && !subModId && !preloadModId) {
        try {
          var scripts = Array.prototype.slice.call(document.querySelectorAll('script[src*="/_next/static/"]'));
          for (var si = 0; si < scripts.length; si++) {
            var srcUrl = scripts[si].src;
            if (!srcUrl) continue;
            try {
              var txt = await fetch(srcUrl, { cache: "force-cache" }).then(function (r) { return r.text(); });
              scanText(txt, null);
              if (subId || preloadModId) break;
            } catch (e) {}
          }
        } catch (e) {}
        out.action_names = names;
      }
      var res = null, called = false, callErr = "";
      function tryCall(fn, arg) {
        return fn(arg).then(function (r) { res = r; called = true; })
          .catch(function (e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); });
      }
      if (ctx && subModId !== null && typeof ctx.i === "function") {
        try {
          var mod = ctx.i(subModId);
          var fn = mod && (mod.f || mod.default || Object.values(mod).find(function (x) { return typeof x === "function"; }));
          if (typeof fn === "function") { await tryCall(fn, { includeAgreement: true }); if (called) out.via = "module"; }
        } catch (e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); }
      }
      if (!called && ctx && preloadModId !== null && typeof ctx.A === "function") {
        try {
          var preMod = await ctx.A(preloadModId).catch(function () { return null; });
          if (preMod && typeof preMod.preloadHatchSettingsData === "function") {
            var preRes = await Promise.resolve(preMod.preloadHatchSettingsData()).catch(function () { return null; });
            if (preRes) { res = preRes; called = true; out.via = "preload"; }
          }
        } catch (e) { callErr = String((e && (e.message || e)) || e).slice(0, 200); }
      }
      if (!called && ctx && ctx.c && typeof ctx.c.values === "function") {
        var callServerFn = null;
        try {
          for (var m of ctx.c.values()) {
            if (m && m.exports && typeof m.exports.callServer === "function") { callServerFn = m.exports.callServer; break; }
          }
        } catch (e) {}
        var aid = subId || "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63";
        if (callServerFn) {
          await tryCall(function (arg) { return callServerFn(aid, [arg]); }, { includeAgreement: true });
          if (called) out.via = "callserver";
        }
      }
      if (!called) {
        out.stage = (!ctx ? "no_runtime" : (callErr ? "call_failed" : (names.length === 0 ? "no_action" : "no_call_path")));
        out.error = callErr;
        finish();
        return;
      }
      var node = findSubNode(res, 0);
      if (node) { out.stage = "ok"; out.node = node; }
      else { out.stage = "no_quota_node"; out.error = shapeOf(res, 0); }
      finish();
    } catch (e) {
      out.stage = "eval_error";
      out.error = String((e && (e.message || e)) || e).slice(0, 200);
      try { window.__musehubQuotaResult = JSON.stringify(out); } catch (e2) {}
      window.__musehubQuotaRunning = false;
    }
  })();
  return "started";
})()"#;

/// Poll hasil evaluasi in-page: string JSON hasil (atau "" bila
/// pemanggilan async di halaman belum selesai).
pub const IN_PAGE_QUOTA_POLL_JS: &str = r#"(() => window.__musehubQuotaResult || "")()"#;

/// Probe kesiapan halaman tab: selesai dimuat + host muse.ai.
pub const IN_PAGE_QUOTA_READY_JS: &str = r#"(() => JSON.stringify({ ready: document.readyState === "complete", host: location.hostname || "" }))()"#;

/// Hasil parse evaluasi in-page.
pub enum InPageOutcome {
    /// Token terbaca — AccountStatus dengan quota_detail Some.
    Ok(AccountStatus),
    /// Gagal — diagnostik tahap "inpage" (alasan + bentuk, tanpa nilai).
    Failed(TokenDiagnostic),
}

/// Alasan manusiawi per tahap gagal in-page (Bahasa Indonesia).
fn in_page_stage_reason(stage: &str, err: &str) -> String {
    let base = match stage {
        "no_turbopack" => "Jalur in-page: halaman tab tidak memuat runtime Turbopack",
        "wrong_host" => "Jalur in-page: tab akun tidak sedang di muse.ai — buka tab akun lalu coba lagi",
        "no_runtime" => "Jalur in-page: runtime Turbopack tidak bisa diakses dari halaman",
        "no_action" => "Jalur in-page: tidak ada aksi Server Action terkait langganan yang dimuat halaman",
        "no_call_path" => "Jalur in-page: aksi ditemukan tapi tidak ada jalur pemanggilan (fungsi modul / callServer tidak tersedia)",
        "call_failed" => "Jalur in-page: pemanggilan aksi dari dalam halaman gagal",
        "no_quota_node" => "Jalur in-page: aksi terpanggil tapi hasilnya tidak mengandung data langganan",
        "eval_error" => "Jalur in-page: evaluasi JS di tab gagal",
        _ => "Jalur in-page: gagal dengan tahap yang tidak dikenal",
    };
    let err = err.chars().take(200).collect::<String>();
    if err.trim().is_empty() {
        base.to_string()
    } else {
        format!("{base}: {err}")
    }
}

/// Parse string hasil `eval_with_callback` untuk evaluasi in-page
/// menjadi status akun / diagnostik.
///
/// `raw` adalah nilai JS yang dikembalikan callback Tauri — bila
/// hasilnya string, callback mengembalikannya sebagai string JSON
/// (lapis ganda, pola ldjx7), jadi satu lapis di-unwrap dulu.
///
/// KEAMANAN: node langganan hanya diparse lewat
/// `find_sub_in_value`/`map_subscription_value` yang HANYA membaca
/// key kuota yang dikenal — nilai di luar itu tidak pernah masuk
/// `AccountStatus`. Diagnostik hanya berisi nama action + bentuk
/// struktur (nama key) + alasan; nilai tidak pernah disalin.
pub fn parse_in_page_result(raw: &str) -> InPageOutcome {
    let inner: String = serde_json::from_str::<String>(raw).unwrap_or_else(|_| raw.to_string());
    let val: serde_json::Value = match serde_json::from_str(&inner) {
        Ok(v) => v,
        Err(_) => {
            return InPageOutcome::Failed(TokenDiagnostic::new(
                "inpage",
                "Jalur in-page: hasil evaluasi bukan JSON yang bisa dibaca",
            ));
        }
    };
    let stage = val.get("stage").and_then(|s| s.as_str()).unwrap_or("");
    let names = val
        .get("action_names")
        .and_then(|v| v.as_array())
        .map(|a| {
            a.iter()
                .filter_map(|x| x.as_str())
                .take(8)
                .collect::<Vec<_>>()
                .join(", ")
        })
        .unwrap_or_default();
    let names_shape = if names.is_empty() {
        None
    } else {
        Some(format!("nama action di halaman: {names}"))
    };
    match stage {
        "ok" => match val.get("node").and_then(|n| find_sub_in_value(n, 0)) {
            Some((qt, qp, qd)) => InPageOutcome::Ok(AccountStatus {
                quota_text: qt,
                quota_percent: qp,
                quota_detail: Some(qd),
                token_diagnostic: None,
            }),
            None => InPageOutcome::Failed(TokenDiagnostic::with_shape(
                "inpage",
                "Jalur in-page: aksi mengembalikan data tapi node langganan tidak ditemukan di dalamnya",
                val.get("node").map(describe_value_shape),
            )),
        },
        "no_quota_node" => InPageOutcome::Failed(TokenDiagnostic::with_shape(
            "inpage",
            "Jalur in-page: aksi terpanggil tapi hasilnya tidak mengandung data langganan",
            val.get("error")
                .and_then(|e| e.as_str())
                .map(|s| s.chars().take(300).collect::<String>()),
        )),
        _ => InPageOutcome::Failed(TokenDiagnostic::with_shape(
            "inpage",
            in_page_stage_reason(
                stage,
                val.get("error").and_then(|e| e.as_str()).unwrap_or(""),
            ),
            names_shape,
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pb_codec_roundtrip_and_noise_pattern_valid() {
        let encoded = PbWriter::new().uint(1, 42).string(2, "/chat/stream").bool(5, true).finish();
        let decoded = pb_decode(&encoded).unwrap();
        assert_eq!(pb_get(&decoded, 1).unwrap().int, Some(42));
        assert_eq!(pb_get(&decoded, 2).unwrap().bytes, Some(b"/chat/stream".to_vec()));
        assert_eq!(pb_get(&decoded, 5).unwrap().int, Some(1));
        assert!(snow::Builder::new(NOISE_PATTERN.parse().unwrap()).generate_keypair().is_ok());
        assert_eq!(resolve_noise_ws_url("https://us-east.metaaivm.com"), "wss://us-east.metaaivm.com/v1/noise");
        assert_eq!(resolve_noise_ws_url("gw2.metaaivm.com:8443"), "wss://gw2.metaaivm.com:8443/v1/noise");
        assert_eq!(resolve_noise_ws_url("vm-123.internal"), DEFAULT_NOISE_WS);
        assert_eq!(resolve_noise_ws_url("10.0.0.5:8080"), DEFAULT_NOISE_WS);
        assert_eq!(resolve_noise_ws_url(""), DEFAULT_NOISE_WS);
    }

    #[test]
    fn parse_subscription_rsc_extracts_usage_and_topup() {
        let rsc = "0:[\"$\",\"$L1\",null,{}]\n1:{\"subscription\":{\"subscriptionType\":\"PAID\",\"tier\":{\"name\":\"Plus\"},\"usage\":{\"state\":\"ACTIVE\",\"percentUsed\":42.4,\"quotaStatus\":\"NORMAL\"},\"topupBalance\":30,\"topupTotal\":100}}\n";
        let (qt, rem, detail) = parse_subscription_response(rsc).expect("should parse rsc");
        assert_eq!(qt.as_deref(), Some("Terpakai 42%"));
        assert_eq!(rem, Some(58));
        assert_eq!(detail.plan_label, "Plus");
        assert_eq!(detail.plan_used_percent, Some(42));
        assert_eq!(detail.extra_label.as_deref(), Some("Kuota tambahan"));
        assert_eq!(detail.extra_value.as_deref(), Some("Terpakai 70%"));
        assert_eq!(detail.extra_used_percent, Some(70));
        assert_eq!(
            extract_sub_action_id_from_script("createServerReference)(\"40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63\",\"x\",\"fetchSubscriptionAction\")").as_deref(),
            Some("40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63")
        );
    }

    #[test]
    fn token_diag_shape_lists_keys_never_values() {
        // Respons TANPA objek `usage` (kasus yang selama ini gagal diam):
        // parser harus None, tapi shape harus menyebut nama key-nya.
        let body = "1:{\"subscription\":{\"subscriptionType\":\"PAID\",\"token_rahasia\":\"tok_ABC123XYZ\",\"tier\":{\"name\":\"Plus\"}}}\n";
        assert!(parse_subscription_response(body).is_none(), "tanpa usage, parser harus gagal");
        let shape = summarize_response_shape(body).expect("shape harus ada");
        assert!(shape.contains("subscription"), "shape harus menyebut key subscription, dapat: {shape}");
        assert!(!shape.contains("tok_ABC123XYZ"), "NILAI tidak boleh bocor ke shape, dapat: {shape}");
        assert!(!shape.contains("PAID"), "nilai string pun tidak boleh bocor, dapat: {shape}");
        assert!(shape.contains("tier"), "shape harus menyebut key di dalam subscription, dapat: {shape}");
    }

    #[test]
    fn token_diag_usage_without_known_keys_lists_usage_keys() {
        // `usage` ADA tapi tanpa key yang dikenal parser (state /
        // percentUsed / quotaStatus, ...): parse gagal, shape harus
        // menunjukkan key apa saja yang sebenarnya ada di `usage`.
        let body = "1:{\"subscription\":{\"usage\":{\"remainingTokens\":12345,\"resetEpoch\":1799999999}}}\n";
        assert!(parse_subscription_response(body).is_none(), "usage tanpa key dikenal harus gagal parse");
        let shape = summarize_response_shape(body).expect("shape harus ada");
        assert!(shape.contains("usage{remainingTokens, resetEpoch}"), "shape harus memuat key usage, dapat: {shape}");
        assert!(!shape.contains("12345"), "nilai angka tidak boleh bocor, dapat: {shape}");
        assert!(!shape.contains("1799999999"), "nilai epoch tidak boleh bocor, dapat: {shape}");
    }

    #[test]
    fn token_diag_shape_for_non_json_is_none() {
        assert!(summarize_response_shape("").is_none(), "body kosong -> tanpa shape");
        assert!(summarize_response_shape("bukan json sama sekali").is_none(), "bukan JSON -> tanpa shape");
    }

    #[test]
    fn token_diag_valid_response_shape_mentions_usage() {
        let body = "1:{\"subscription\":{\"subscriptionType\":\"FREE\",\"usage\":{\"state\":\"ACTIVE\",\"percentUsed\":10}}}\n";
        assert!(parse_subscription_response(body).is_some(), "respons valid harus tetap terparse");
        let shape = summarize_response_shape(body).expect("shape harus ada");
        assert!(shape.contains("usage{percentUsed, state}"), "shape respons valid menyebut usage, dapat: {shape}");
    }

    #[test]
    fn token_diag_post_error_reasons_distinguish_network_vs_http() {
        assert_eq!(SubPostError::Network.reason(), "POST fetchSubscriptionAction gagal (jaringan)");
        assert_eq!(
            SubPostError::Http { status: 403, body: "body error kosong".to_string() }.reason(),
            "POST fetchSubscriptionAction gagal (HTTP 403)"
        );
        assert_eq!(
            SubPostError::Http { status: 401, body: "body error kosong".to_string() }.reason(),
            "POST fetchSubscriptionAction gagal (HTTP 401)"
        );
        // v1.0.26: 4xx layak retry dengan ID segar; 5xx + jaringan tidak.
        assert!(SubPostError::Http { status: 409, body: String::new() }.is_retryable_http());
        assert!(SubPostError::Http { status: 404, body: String::new() }.is_retryable_http());
        assert!(!SubPostError::Http { status: 500, body: String::new() }.is_retryable_http());
        assert!(!SubPostError::Network.is_retryable_http());
        // Diagnostik terserialisasi apa adanya ke frontend (snake_case).
        let diag = TokenDiagnostic::with_shape("parse", "alasan tes", Some("obj{a, b}".to_string()));
        let json = serde_json::to_string(&diag).expect("diagnostik harus terserialisasi");
        assert!(json.contains("\"stage\":\"parse\""), "stage harus ikut, dapat: {json}");
        assert!(json.contains("\"shape\":\"obj{a, b}\""));
    }

    #[test]
    fn error_body_snippet_rules() {
        assert_eq!(error_body_snippet(""), "body error kosong");
        assert_eq!(error_body_snippet("   \n  "), "body error kosong");
        assert_eq!(error_body_snippet("abc"), "abc");
        let long = "x".repeat(400);
        let s = error_body_snippet(&long);
        assert_eq!(s.chars().count(), 301, "300 karakter + elipsis, dapat {s}");
        assert!(s.ends_with('…'), "kepanjangan ditandai elipsis, dapat {s}");
        // Halaman error HTML jadi teks biasa yang bisa dibaca.
        assert_eq!(
            error_body_snippet("<html><head><title>Conflict</title></head><body>Action tidak dikenal</body></html>"),
            "Conflict Action tidak dikenal"
        );
        // JSON dipertahankan sebagai teks (bukan shape key).
        assert!(error_body_snippet(r#"{"error":"Invalid Server Action"}"#).contains("Invalid Server Action"));
        // Whitespace berlebih diratakan.
        assert_eq!(error_body_snippet("a\n\n  b\t\tc"), "a b c");
    }

    // ------------------------------------------------------------------
    // Test alur retry POST 409 (v1.0.26) — server mock HTTP lokal.
    //
    // Menguji `fetch_account_status_with_origin` ujung ke ujung tanpa
    // sesi live: mock merespons auth_check, homepage + bundle JS
    // (discovery), dan POST Server Action (409 untuk ID basi, 200 +
    // respons kuota valid untuk ID segar). Mencatat header
    // `next-action` tiap POST / supaya test bisa membuktikan retry
    // terjadi — dan mencatat cookie yang diterima supaya test negatif
    // (cookie tidak bocor ke diagnostik) bermakna.
    // ------------------------------------------------------------------

    const MOCK_STALE_ID: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"; // 40 a
    const MOCK_FRESH_ID: &str = "cccccccccccccccccccccccccccccccccccccccc"; // 40 c
    const MOCK_VALID_BODY: &str = "1:{\"subscription\":{\"subscriptionType\":\"FREE\",\"usage\":{\"state\":\"ACTIVE\",\"percentUsed\":10}}}\n";
    const MOCK_COOKIE: &str = "session=RAHASIA_COOKIE_UJI_123; other=x";

    #[derive(Clone)]
    struct MockSubConfig {
        /// ID yang disematkan di bundle JS (yang ditemukan discovery).
        bundle_id: String,
        /// ID yang dianggap basi — POST / dengan ID ini selalu 409.
        stale_id: String,
        /// Bila true, POST / dengan ID segar juga dibalas 409.
        fresh_also_409: bool,
        /// Bila true, POST / dibalas 500 (bukan 409) — uji tanpa retry.
        post_500: bool,
        /// Status HTTP GET / (default 200) — uji homepage gagal.
        homepage_status: u16,
        /// HTML homepage; None = dibuat dari daftar chunk (satu
        /// `<script src>` per chunk). Uji 0 path JS / homepage aneh.
        homepage_html: Option<String>,
        /// Daftar chunk JS (path, isi). Kosong = satu chunk default
        /// berisi ID bundle (`bundle_id`).
        chunks: Vec<(String, String)>,
        /// Body untuk POST / yang sukses (default MOCK_VALID_BODY).
        /// Uji jalur parse-gagal: isi body yang tidak bisa diparse.
        post_ok_body: Option<String>,
        /// HTML halaman /settings; None = dibuat dari
        /// `settings_chunks` (bila kosong → 404 "not found").
        /// Uji discovery halaman pengaturan (v1.0.28).
        settings_html: Option<String>,
        /// Status HTTP GET /settings (default 404 — halaman tidak
        /// ada bila tidak disetel eksplisit di test).
        settings_status: u16,
        /// Daftar chunk JS (path, isi) yang dirujuk halaman
        /// /settings. Terpisah dari `chunks` (homepage) supaya test
        /// bisa memodelkan "ID hanya ada di chunk settings".
        settings_chunks: Vec<(String, String)>,
    }

    impl MockSubConfig {
        fn new(bundle_id: &str, stale_id: &str) -> Self {
            MockSubConfig {
                bundle_id: bundle_id.to_string(),
                stale_id: stale_id.to_string(),
                fresh_also_409: false,
                post_500: false,
                homepage_status: 200,
                homepage_html: None,
                chunks: Vec::new(),
                post_ok_body: None,
                settings_html: None,
                settings_status: 404,
                settings_chunks: Vec::new(),
            }
        }

        /// Chunk default: satu file JS berisi pemanggilan
        /// `createServerReference` untuk `bundle_id`.
        fn default_chunks(&self) -> Vec<(String, String)> {
            if self.chunks.is_empty() {
                vec![(
                    "/_next/static/chunks/app-test.js".to_string(),
                    format!(
                        "var x=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");",
                        self.bundle_id
                    ),
                )]
            } else {
                self.chunks.clone()
            }
        }

        fn homepage(&self) -> String {
            if let Some(html) = &self.homepage_html {
                return html.clone();
            }
            let scripts: Vec<String> = self
                .default_chunks()
                .iter()
                .map(|(p, _)| format!("<script src=\"{p}\"></script>"))
                .collect();
            format!("<html><head>{}</head><body></body></html>", scripts.join(""))
        }

        /// HTML halaman /settings (v1.0.28) — dari `settings_html`
        /// bila disetel, kalau tidak dari `settings_chunks`.
        fn settings_page(&self) -> String {
            if let Some(html) = &self.settings_html {
                return html.clone();
            }
            let scripts: Vec<String> = self
                .settings_chunks
                .iter()
                .map(|(p, _)| format!("<script src=\"{p}\"></script>"))
                .collect();
            format!("<html><head>{}</head><body></body></html>", scripts.join(""))
        }

        /// Semua chunk yang dilayani mock — homepage + settings.
        fn all_chunks(&self) -> Vec<(String, String)> {
            let mut all = self.default_chunks();
            all.extend(self.settings_chunks.iter().cloned());
            all
        }
    }

    struct MockSubServer {
        seen_actions: std::sync::Arc<Mutex<Vec<String>>>,
        seen_cookie: std::sync::Arc<Mutex<Vec<String>>>,
        homepage_gets: std::sync::Arc<Mutex<usize>>,
        settings_gets: std::sync::Arc<Mutex<usize>>,
    }

    async fn mock_respond(socket: &mut tokio::net::TcpStream, status: u16, content_type: &str, body: &str) {
        use tokio::io::AsyncWriteExt;
        let reason = match status {
            200 => "OK",
            404 => "Not Found",
            409 => "Conflict",
            500 => "Internal Server Error",
            _ => "OK",
        };
        let resp = format!(
            "HTTP/1.1 {status} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let _ = socket.write_all(resp.as_bytes()).await;
        let _ = socket.flush().await;
        let _ = socket.shutdown().await;
    }

    async fn start_mock_sub_server(config: MockSubConfig) -> (String, MockSubServer) {
        use tokio::io::AsyncReadExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.expect("bind mock server");
        let origin = format!("http://{}", listener.local_addr().expect("alamat mock"));
        let seen_actions = std::sync::Arc::new(Mutex::new(Vec::new()));
        let seen_cookie = std::sync::Arc::new(Mutex::new(Vec::new()));
        let homepage_gets = std::sync::Arc::new(Mutex::new(0usize));
        let settings_gets = std::sync::Arc::new(Mutex::new(0usize));
        let server = MockSubServer {
            seen_actions: seen_actions.clone(),
            seen_cookie: seen_cookie.clone(),
            homepage_gets: homepage_gets.clone(),
            settings_gets: settings_gets.clone(),
        };
        tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else { break };
                let config = config.clone();
                let seen_actions = seen_actions.clone();
                let seen_cookie = seen_cookie.clone();
                let homepage_gets = homepage_gets.clone();
                let settings_gets = settings_gets.clone();
                tokio::spawn(async move {
                    // Baca satu request HTTP (header + body).
                    let mut buf: Vec<u8> = Vec::new();
                    let mut tmp = [0u8; 4096];
                    loop {
                        match socket.read(&mut tmp).await {
                            Ok(0) => return,
                            Ok(n) => {
                                buf.extend_from_slice(&tmp[..n]);
                                if buf.windows(4).any(|w| w == b"\r\n\r\n") {
                                    break;
                                }
                                if buf.len() > 65536 {
                                    return;
                                }
                            }
                            Err(_) => return,
                        }
                    }
                    let text = String::from_utf8_lossy(&buf).into_owned();
                    let header_end = text.find("\r\n\r\n").map(|i| i + 4).unwrap_or(text.len());
                    let mut lines = text[..header_end].lines();
                    let request_line = lines.next().unwrap_or("");
                    let mut parts = request_line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let path = parts.next().unwrap_or("");
                    let mut headers = std::collections::HashMap::new();
                    let mut content_length = 0usize;
                    for line in lines {
                        if let Some((k, v)) = line.split_once(':') {
                            let key = k.trim().to_ascii_lowercase();
                            let val = v.trim().to_string();
                            if key == "content-length" {
                                content_length = val.parse().unwrap_or(0);
                            }
                            headers.insert(key, val);
                        }
                    }
                    // Baca sisa body bila belum lengkap.
                    let mut body_bytes = buf[header_end..].to_vec();
                    while body_bytes.len() < content_length {
                        match socket.read(&mut tmp).await {
                            Ok(0) => break,
                            Ok(n) => body_bytes.extend_from_slice(&tmp[..n]),
                            Err(_) => break,
                        }
                    }
                    let _ = body_bytes;

                    let next_action = headers.get("next-action").cloned().unwrap_or_default();
                    let cookie = headers.get("cookie").cloned().unwrap_or_default();
                    if method == "POST" && path == "/api/auth/check" {
                        mock_respond(&mut socket, 200, "application/json", r#"{"ok":true}"#).await;
                        return;
                    }
                    if method == "GET" && path == "/" {
                        *homepage_gets.lock().unwrap() += 1;
                        let html = config.homepage();
                        mock_respond(&mut socket, config.homepage_status, "text/html", &html).await;
                        return;
                    }
                    if method == "GET" && path == "/settings" {
                        *settings_gets.lock().unwrap() += 1;
                        let html = config.settings_page();
                        mock_respond(&mut socket, config.settings_status, "text/html", &html).await;
                        return;
                    }
                    if method == "GET" && path.starts_with("/_next/static/") {
                        let chunks = config.all_chunks();
                        if let Some((_, js)) = chunks.iter().find(|(p, _)| p == path) {
                            mock_respond(&mut socket, 200, "text/javascript", js).await;
                        } else {
                            mock_respond(&mut socket, 404, "text/plain", "not found").await;
                        }
                        return;
                    }
                    if method == "POST" && path == "/" {
                        seen_actions.lock().unwrap().push(next_action.clone());
                        if !cookie.is_empty() {
                            seen_cookie.lock().unwrap().push(cookie);
                        }
                        if config.post_500 {
                            mock_respond(&mut socket, 500, "text/plain", "Internal Server Error").await;
                            return;
                        }
                        if next_action == config.stale_id {
                            // ID basi selalu 409 (cek dulu — di test ID-sama,
                            // stale_id == bundle_id, jadi tetap 409).
                            let long_body = format!(
                                "Invalid Server Action: action id {} tidak dikenal oleh server — {}",
                                next_action,
                                "penjelasan panjang ".repeat(30)
                            );
                            mock_respond(&mut socket, 409, "text/plain", &long_body).await;
                        } else if next_action == config.bundle_id && !config.fresh_also_409 {
                            let body = config.post_ok_body.clone().unwrap_or_else(|| MOCK_VALID_BODY.to_string());
                            mock_respond(&mut socket, 200, "text/x-component", &body).await;
                        } else {
                            // ID lain (mis. segar tapi fresh_also_409): 409 + body panjang.
                            let long_body = format!(
                                "Invalid Server Action: action id {} tidak dikenal oleh server — {}",
                                next_action,
                                "penjelasan panjang ".repeat(30)
                            );
                            mock_respond(&mut socket, 409, "text/plain", &long_body).await;
                        }
                        return;
                    }
                    mock_respond(&mut socket, 404, "text/plain", "not found").await;
                });
            }
        });
        (origin, server)
    }

    fn mock_client() -> reqwest::Client {
        reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(10))
            .build()
            .expect("mock HTTP client")
    }

    fn mock_state_with_cached_id(id: &str) -> AuthState {
        let state = AuthState::new();
        *state.sub_action_id.lock().unwrap() = Some(id.to_string());
        state
    }

    fn ok_status(outcome: Outcome<AccountStatus>) -> AccountStatus {
        match outcome {
            Outcome::Ok(s) => s,
            other => panic!("harusnya Outcome::Ok, dapat: {other:?}"),
        }
    }

    /// (a)+(b) POST 1 409 + discovery menemukan ID beda → retry
    /// dilakukan, dan retry dengan ID segar berhasil → token terbaca.
    #[tokio::test]
    async fn fetch_status_retries_409_with_fresh_id_and_reads_token() {
        let (origin, server) = start_mock_sub_server(MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID))
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_some(), "token harus terbaca setelah retry, diagnostik: {:?}", status.token_diagnostic);
        assert!(status.token_diagnostic.is_none(), "tidak boleh ada diagnostik bila sukses");
        assert_eq!(status.quota_detail.as_ref().unwrap().plan_value, "Terpakai 10%");
        let actions = server.seen_actions.lock().unwrap();
        assert_eq!(actions.len(), 2, "harus ada 2 POST / (ID basi lalu ID segar), dapat: {actions:?}");
        assert_eq!(actions[0], MOCK_STALE_ID);
        assert_eq!(actions[1], MOCK_FRESH_ID);
        assert_eq!(
            *state.sub_action_id.lock().unwrap(),
            Some(MOCK_FRESH_ID.to_string()),
            "cache ID harus diperbarui ke ID segar"
        );
        assert_eq!(*server.homepage_gets.lock().unwrap(), 1, "discovery harus GET homepage sekali");
        // Negatif: cookie yang dikirim TIDAK PERNAH bocor ke diagnostik
        // / serialisasi status — mock membuktikan cookie memang diterima.
        assert!(!server.seen_cookie.lock().unwrap().is_empty(), "mock harus menerima cookie (test negatif bermakna)");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// (c) Bila ID segar juga 409: diagnostik menyebut kedua percobaan
    /// + potongan body error server (teredaksi, maks 300 karakter).
    #[tokio::test]
    async fn fetch_status_reports_both_attempts_when_fresh_also_409() {
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            fresh_also_409: true,
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_none(), "token tetap tidak terbaca bila ID segar juga 409");
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "post", "tahap harus post, dapat: {}", diag.stage);
        assert!(diag.reason.contains("dua kali"), "alasan harus menyebut dua percobaan, dapat: {}", diag.reason);
        assert!(diag.reason.contains("409"), "alasan harus menyebut status 409, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi potongan body error");
        assert!(shape.contains("Invalid Server Action"), "shape harus berisi isi error server, dapat: {shape}");
        assert!(shape.chars().count() <= 301, "potongan maks 300 karakter + elipsis, dapat {} karakter", shape.chars().count());
        let actions = server.seen_actions.lock().unwrap();
        assert_eq!(actions.len(), 2, "harus ada 2 POST / (ID basi + ID segar), dapat: {actions:?}");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Discovery menemukan ID yang sama dengan yang dipakai → tidak
    /// ada POST ulang, diagnostik menyebut tidak ada ID lain.
    #[tokio::test]
    async fn fetch_status_no_retry_when_discovery_finds_same_id() {
        let (origin, server) = start_mock_sub_server(MockSubConfig::new(MOCK_STALE_ID, MOCK_STALE_ID))
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_none());
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "post");
        assert!(diag.reason.contains("sama dengan yang dipakai"), "alasan harus menyebut ID sama, dapat: {}", diag.reason);
        assert_eq!(server.seen_actions.lock().unwrap().len(), 1, "tidak boleh ada POST ulang bila ID sama");
    }

    /// HTTP 500 bukan masalah ID — discovery TIDAK boleh dijalankan.
    #[tokio::test]
    async fn fetch_status_no_retry_on_500() {
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            post_500: true,
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_none());
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "post");
        assert!(diag.reason.contains("HTTP 500"), "alasan harus menyebut HTTP 500, dapat: {}", diag.reason);
        assert_eq!(*server.homepage_gets.lock().unwrap(), 0, "discovery TIDAK boleh dijalankan pada 5xx");
        assert_eq!(server.seen_actions.lock().unwrap().len(), 1, "tidak boleh ada POST ulang pada 5xx");
    }

    // ------------------------------------------------------------------
    // Test discovery rinci (v1.0.27) — server mock HTTP lokal.
    //
    // (a) Tiap tahap discovery yang gagal menghasilkan alasan yang
    // membedakan: homepage gagal vs 0 path JS vs 0 createServerReference
    // vs nama action tidak ada. Semua lewat jalur parse-gagal (POST 1
    // 200 tapi body tidak bisa diparse → discovery jalan). Cache ID =
    // bundle_id supaya POST 1 tidak 409 dan body tak-terparse yang
    // dipakai adalah `post_ok_body`.
    // (b) Kandidat nama mirip dilaporkan (nama saja, tanpa ID hex).
    // (c) Cookie yang dikirim mock-terima TIDAK PERNAH muncul di
    // serialisasi diagnostik / laporan discovery.
    // ------------------------------------------------------------------

    /// Homepage balas 404 → alasan menyebut HTTP 404 + laporan
    /// menyebut status homepage.
    #[tokio::test]
    async fn discovery_homepage_404_gives_distinct_reason() {
        let (origin, _server) = start_mock_sub_server(MockSubConfig {
            homepage_status: 404,
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_none());
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery", "tahap harus discovery, dapat: {}", diag.stage);
        assert!(diag.reason.contains("HTTP 404"), "alasan harus menyebut HTTP 404, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("GET / → HTTP 404"), "laporan harus menyebut status homepage, dapat: {shape}");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Homepage OK tapi 0 path JS → alasan menyebut "0 path".
    #[tokio::test]
    async fn discovery_zero_js_paths_gives_distinct_reason() {
        let (origin, _server) = start_mock_sub_server(MockSubConfig {
            homepage_html: Some("<html><head></head><body>tanpa script</body></html>".to_string()),
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery");
        assert!(diag.reason.contains("0 path"), "alasan harus menyebut 0 path, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("0 path JS"), "laporan harus menyebut 0 path JS, dapat: {shape}");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Chunk terunduh tapi 0 createServerReference → alasan menyebut
    /// "0 createServerReference".
    #[tokio::test]
    async fn discovery_zero_csr_gives_distinct_reason() {
        let (origin, _server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-test.js".to_string(), "console.log('tanpa server action');".to_string())],
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery");
        assert!(diag.reason.contains("0 createServerReference"), "alasan harus menyebut 0 createServerReference, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("createServerReference 0x"), "laporan harus menyebut hitungan 0, dapat: {shape}");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Ada createServerReference tapi `fetchSubscriptionAction` tidak
    /// muncul di chunk mana pun → alasan menyebut "tidak muncul" dan
    /// laporan menyebut NAMA mirip Subscription (tanpa ID hex).
    #[tokio::test]
    async fn discovery_reports_similar_names_when_action_missing() {
        let js = format!(
            "var a=createServerReference)(\"{}\",\"x\",\"fetchUserSubscriptionAction\");var b=createServerReference)(\"{}\",\"x\",\"getAccountAction\");",
            MOCK_FRESH_ID, MOCK_FRESH_ID
        );
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-test.js".to_string(), js)],
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery");
        assert!(diag.reason.contains("tidak muncul"), "alasan harus menyebut nama tidak muncul, dapat: {}", diag.reason);
        assert!(diag.reason.contains("fetchUserSubscriptionAction"), "alasan harus menyebut nama mirip, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("createServerReference 2x"), "laporan harus menyebut hitungan CSR, dapat: {shape}");
        assert!(shape.contains("fetchUserSubscriptionAction"), "laporan harus menyebut nama mirip, dapat: {shape}");
        assert!(!shape.contains(MOCK_FRESH_ID), "ID hex TIDAK BOLEH bocor ke laporan, dapat: {shape}");
        assert!(!server.seen_cookie.lock().unwrap().is_empty(), "mock harus menerima cookie (test negatif bermakna)");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Perbaikan kemunculan-pertama: kemunculan pertama
    /// `fetchSubscriptionAction` tanpa ID di jendelanya TIDAK BOLEH
    /// lagi menggagalkan discovery bila kemunculan kedua punya ID —
    /// retry 409 harus berhasil dan token terbaca.
    #[tokio::test]
    async fn discovery_finds_id_at_second_occurrence() {
        let js = format!(
            "var label=\"fetchSubscriptionAction\";var x=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");",
            MOCK_FRESH_ID
        );
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-test.js".to_string(), js)],
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_some(), "token harus terbaca via ID di kemunculan kedua, diagnostik: {:?}", status.token_diagnostic);
        let actions = server.seen_actions.lock().unwrap();
        assert_eq!(actions.len(), 2, "harus ada 2 POST / (ID basi lalu ID segar), dapat: {actions:?}");
        assert_eq!(actions[1], MOCK_FRESH_ID);
    }

    /// Batas chunk naik 12 → 24: ID di chunk ke-15 harus ditemukan
    /// (dengan batas lama discovery berhenti di chunk ke-12).
    #[tokio::test]
    async fn discovery_scans_beyond_old_twelve_chunk_cap() {
        let mut chunks: Vec<(String, String)> = Vec::new();
        for i in 0..20 {
            let js = if i == 14 {
                format!("var x=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");", MOCK_FRESH_ID)
            } else {
                format!("// chunk {i} tanpa action")
            };
            chunks.push((format!("/_next/static/chunks/c{i:02}.js"), js));
        }
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            chunks,
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_some(), "ID di chunk ke-15 harus ditemukan (batas lama 12), diagnostik: {:?}", status.token_diagnostic);
        assert_eq!(server.seen_actions.lock().unwrap().len(), 2, "harus ada 2 POST / (ID basi lalu ID segar)");
    }

    #[test]
    fn extract_id_checks_all_occurrences_not_only_first() {
        let with_id = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"; // 40 b
        let js = format!(
            "\"fetchSubscriptionAction\" tanpa id; createServerReference)(\"{with_id}\",\"x\",\"fetchSubscriptionAction\")"
        );
        assert_eq!(
            extract_sub_action_id_from_script(&js).as_deref(),
            Some(with_id),
            "ID di kemunculan kedua harus ditemukan"
        );
        assert!(
            extract_sub_action_id_from_script("\"fetchSubscriptionAction\" saja").is_none(),
            "tanpa kemunculan ber-ID, hasil harus None"
        );
        // Dua kemunculan ber-ID berbeda → keduanya dilaporkan, unik.
        let other = "dddddddddddddddddddddddddddddddddddddddd"; // 40 d
        let js2 = format!(
            "createServerReference)(\"{with_id}\",\"x\",\"fetchSubscriptionAction\");createServerReference)(\"{other}\",\"x\",\"fetchSubscriptionAction\")"
        );
        assert_eq!(
            extract_sub_action_ids_from_script(&js2),
            vec![with_id.to_string(), other.to_string()]
        );
    }

    #[test]
    fn similar_subscription_names_report_names_only() {
        let js = "createServerReference)(\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"x\",\"fetchUserSubscriptionAction\");createServerReference)(\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\",\"x\",\"getAccountAction\");";
        let names = extract_subscription_like_action_names(js);
        assert_eq!(names, vec!["fetchUserSubscriptionAction".to_string()]);
        for n in &names {
            assert!(n.to_ascii_lowercase().contains("subscription"), "nama mirip harus mengandung subscription, dapat: {n}");
            assert!(!n.bytes().all(|b| b.is_ascii_hexdigit()), "ID hex tidak boleh dilaporkan sebagai nama, dapat: {n}");
        }
        assert!(extract_subscription_like_action_names("tanpa pola apa pun").is_empty());
    }

    // ------------------------------------------------------------------
    // Test v1.0.28 — enumerasi semua nama action + discovery halaman
    // pengaturan (/settings).
    //
    // Model kasus nyata (laporan user 9 Des 13:41 WIB): homepage
    // hanya punya SATU createServerReference dan NOL
    // fetchSubscriptionAction — ID harus dicari di chunk halaman
    // pengaturan, dan nama action yang 1x itu harus dilaporkan.
    // ------------------------------------------------------------------

    #[test]
    fn extract_all_action_names_lists_every_action_name() {
        let js = format!(
            "var a=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");var b=createServerReference)(\"{}\",\"x\",\"getAccountAction\");var c=createServerReference)(\"{}\",\"x\",\"fetchUserSubscriptionAction\");var d=createServerReference)(\"{}\",\"x\",\"getAccountAction\");",
            MOCK_FRESH_ID, MOCK_FRESH_ID, MOCK_FRESH_ID, MOCK_FRESH_ID
        );
        let names = extract_all_action_names(&js);
        assert_eq!(
            names,
            vec![
                "fetchSubscriptionAction".to_string(),
                "getAccountAction".to_string(),
                "fetchUserSubscriptionAction".to_string(),
            ],
            "semua nama action harus dilaporkan (unik, sesuai urutan), dapat: {names:?}"
        );
        for n in &names {
            assert!(!n.bytes().all(|b| b.is_ascii_hexdigit()), "ID hex tidak boleh dilaporkan sebagai nama, dapat: {n}");
        }
        assert!(!names.contains(&MOCK_FRESH_ID.to_string()), "ID hex tidak boleh muncul di daftar nama");
        assert!(extract_all_action_names("tanpa pola apa pun").is_empty());
        assert!(extract_all_action_names("createServerReference)(\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"x\",\"getAccount\")").is_empty(), "string tanpa akhiran Action bukan nama action");
    }

    /// (b)+(d) ID hanya ada di chunk /settings: homepage cuma punya
    /// 1x CSR (`getAccountAction`, tanpa fetchSubscriptionAction —
    /// persis laporan user) → POST 1 409 → retry menemukan ID segar
    /// di settings → token terbaca end-to-end.
    #[tokio::test]
    async fn discovery_finds_id_on_settings_page_when_homepage_lacks_it() {
        let home_js = format!(
            "var a=createServerReference)(\"{}\",\"x\",\"getAccountAction\");",
            MOCK_FRESH_ID
        );
        let settings_js = format!(
            "var x=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");",
            MOCK_FRESH_ID
        );
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-home.js".to_string(), home_js)],
            settings_chunks: vec![("/_next/static/chunks/app-settings.js".to_string(), settings_js)],
            settings_status: 200,
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_STALE_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_some(), "token harus terbaca via ID dari chunk /settings, diagnostik: {:?}", status.token_diagnostic);
        assert!(status.token_diagnostic.is_none(), "tidak boleh ada diagnostik bila sukses");
        let actions = server.seen_actions.lock().unwrap();
        assert_eq!(actions.len(), 2, "harus ada 2 POST / (ID basi lalu ID segar dari settings), dapat: {actions:?}");
        assert_eq!(actions[0], MOCK_STALE_ID);
        assert_eq!(actions[1], MOCK_FRESH_ID);
        assert_eq!(*server.homepage_gets.lock().unwrap(), 1, "homepage harus di-GET sekali");
        assert_eq!(*server.settings_gets.lock().unwrap(), 1, "/settings harus di-GET sekali (discovery halaman pengaturan)");
        assert_eq!(
            *state.sub_action_id.lock().unwrap(),
            Some(MOCK_FRESH_ID.to_string()),
            "cache ID harus diperbarui ke ID dari settings"
        );
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// (a)+(c) ID tidak ada di mana pun: diagnostik harus menyebut
    /// SEMUA nama action dari kedua halaman + hasil pindai /settings,
    /// tanpa satu pun ID hex atau cookie yang bocor.
    #[tokio::test]
    async fn discovery_reports_all_action_names_and_settings_page_when_id_missing() {
        let home_js = format!(
            "var a=createServerReference)(\"{}\",\"x\",\"getAccountAction\");",
            MOCK_FRESH_ID
        );
        let settings_js = format!(
            "var b=createServerReference)(\"{}\",\"x\",\"fetchUserSubscriptionAction\");var c=createServerReference)(\"{}\",\"x\",\"getBillingAction\");",
            MOCK_FRESH_ID, MOCK_FRESH_ID
        );
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-home.js".to_string(), home_js)],
            settings_chunks: vec![("/_next/static/chunks/app-settings.js".to_string(), settings_js)],
            settings_status: 200,
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        assert!(status.quota_detail.is_none());
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery", "tahap harus discovery, dapat: {}", diag.stage);
        assert!(diag.reason.contains("tidak muncul"), "alasan harus menyebut nama tidak muncul, dapat: {}", diag.reason);
        assert!(diag.reason.contains("semua nama action: getAccountAction, fetchUserSubscriptionAction, getBillingAction"), "alasan harus menyebut SEMUA nama action, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("nama action: getAccountAction, fetchUserSubscriptionAction, getBillingAction"), "laporan harus menyebut semua nama action, dapat: {shape}");
        assert!(shape.contains("/settings → HTTP 200"), "laporan harus menyebut hasil pindai /settings, dapat: {shape}");
        assert!(shape.contains("fetchSubscriptionAction 0x"), "laporan harus menyebut 0 kemunculan di semua halaman, dapat: {shape}");
        assert!(!shape.contains(MOCK_FRESH_ID), "ID hex TIDAK BOLEH bocor ke laporan, dapat: {shape}");
        assert!(!server.seen_cookie.lock().unwrap().is_empty(), "mock harus menerima cookie (test negatif bermakna)");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    /// Homepage 0 CSR + /settings 404: discovery tetap mencoba
    /// /settings dan melaporkannya — bukan berhenti diam di homepage.
    #[tokio::test]
    async fn discovery_notes_settings_404_when_homepage_has_no_csr() {
        let (origin, _server) = start_mock_sub_server(MockSubConfig {
            chunks: vec![("/_next/static/chunks/app-test.js".to_string(), "console.log('tanpa server action');".to_string())],
            post_ok_body: Some("1:{\"other\":{}}\n".to_string()),
            ..MockSubConfig::new(MOCK_FRESH_ID, MOCK_STALE_ID)
        })
        .await;
        let state = mock_state_with_cached_id(MOCK_FRESH_ID);
        let status = ok_status(
            fetch_account_status_with_origin(&state, &mock_client(), MOCK_COOKIE, &origin).await,
        );
        let diag = status.token_diagnostic.as_ref().expect("diagnostik harus ada");
        assert_eq!(diag.stage, "discovery");
        assert!(diag.reason.contains("0 createServerReference"), "alasan harus menyebut 0 CSR, dapat: {}", diag.reason);
        let shape = diag.shape.as_ref().expect("shape harus berisi laporan discovery");
        assert!(shape.contains("/settings → HTTP 404"), "laporan harus mencatat /settings dicoba dan 404, dapat: {shape}");
        let json = serde_json::to_string(&status).expect("serialisasi status");
        assert!(!json.contains("RAHASIA_COOKIE_UJI_123"), "cookie bocor ke status: {json}");
    }

    #[test]
    fn discovery_report_reasons_distinguish_each_stage() {
        let mut r = DiscoveryReport::default();
        assert!(r.failure_reason().contains("jaringan"), "tanpa homepage -> jaringan, dapat: {}", r.failure_reason());
        r.homepage_status = Some(404);
        assert!(r.failure_reason().contains("HTTP 404"), "homepage 404 harus disebut, dapat: {}", r.failure_reason());
        r.homepage_status = Some(200);
        assert!(r.failure_reason().contains("0 path"), "0 path JS harus disebut, dapat: {}", r.failure_reason());
        r.js_paths_found = 3;
        assert!(r.failure_reason().contains("tidak satu pun chunk"), "0 chunk terunduh harus disebut, dapat: {}", r.failure_reason());
        r.js_downloaded = 3;
        assert!(r.failure_reason().contains("0 createServerReference"), "0 CSR harus disebut, dapat: {}", r.failure_reason());
        r.csr_count = 5;
        r.chunks_with_csr = 2;
        assert!(r.failure_reason().contains("tidak muncul"), "nama tidak muncul harus disebut, dapat: {}", r.failure_reason());
        r.fetch_sub_occurrences = 2;
        assert!(r.failure_reason().contains("tidak ada ID hex"), "kemunculan tanpa ID harus disebut, dapat: {}", r.failure_reason());
        // Laporan hanya hitungan + nama — tidak ada tempat nilai
        // sensitif bisa masuk; pastikan ringkasannya menyebut angka.
        let s = r.summary();
        assert!(s.contains("createServerReference 5x"), "ringkasan harus menyebut hitungan CSR, dapat: {s}");
        assert!(s.contains("fetchSubscriptionAction 2x"), "ringkasan harus menyebut kemunculan nama, dapat: {s}");
        assert!(!s.contains("RAHASIA"), "laporan tidak boleh berisi secret, dapat: {s}");
    }

    #[test]
    fn chunk_split_and_reassemble_roundtrip() {
        let payload: Vec<u8> = (0..200_000u32).map(|i| (i % 251) as u8).collect();
        let chunks = split_into_chunks(&payload, 99);
        assert!(chunks.len() > 1);
        let mut asm = ChunkAssembler::new();
        let mut out = None;
        // Umpan terbalik — perakit tahan urutan acak.
        for c in chunks.into_iter().rev() {
            if let Some(b) = asm.feed(c) {
                out = Some(b);
            }
        }
        assert_eq!(out.unwrap(), payload);
    }

    // --- Jalur in-page Turbopack (v1.0.29) ---

    fn in_page_ok_json() -> String {
        serde_json::json!({
            "stage": "ok",
            "action_names": ["fetchSubscriptionAction"],
            "node": {
                "subscription": {
                    "subscriptionType": "PAID",
                    "tier": { "name": "Pro" },
                    "usageRowLabel": "Kuota",
                    "usageRowValueLabel": "Terpakai 42%",
                    "usage": { "state": "LIMITED", "percentUsed": 42.0, "resetsAt": 9999999999.0 },
                    "topupRowLabel": "Kuota tambahan",
                    "topupRowValueLabel": "5.000 token",
                    "topupBalance": 3000.0,
                    "topupTotal": 5000.0
                }
            },
            "via": "callserver",
            "error": ""
        })
        .to_string()
    }

    #[test]
    fn in_page_result_ok_maps_to_quota_detail() {
        let outcome = parse_in_page_result(&in_page_ok_json());
        let status = match outcome {
            InPageOutcome::Ok(s) => s,
            InPageOutcome::Failed(d) => panic!("harusnya terbaca, diagnostik: {d:?}"),
        };
        assert!(status.token_diagnostic.is_none(), "sukses tidak boleh bawa diagnostik");
        let d = status.quota_detail.expect("quota_detail harus ada");
        assert_eq!(d.plan_label, "Kuota");
        assert_eq!(d.plan_value, "Terpakai 42%");
        assert_eq!(d.plan_used_percent, Some(42));
        assert_eq!(d.extra_label.as_deref(), Some("Kuota tambahan"));
        assert_eq!(d.extra_used_percent, Some(40));
        assert_eq!(status.quota_percent, Some(58));
    }

    #[test]
    fn in_page_result_ok_accepts_bare_subscription_node() {
        // Node sudah berupa objek subscription (tanpa pembungkus).
        let raw = serde_json::json!({
            "stage": "ok",
            "action_names": [],
            "node": {
                "subscriptionType": "FREE",
                "usage": { "state": "LIMITED", "percentUsed": 10.0 }
            },
            "via": "module",
            "error": ""
        })
        .to_string();
        match parse_in_page_result(&raw) {
            InPageOutcome::Ok(s) => {
                assert_eq!(s.quota_detail.expect("detail").plan_label, "Gratis");
            }
            InPageOutcome::Failed(d) => panic!("harusnya terbaca: {d:?}"),
        }
    }

    #[test]
    fn in_page_result_double_encoded_json_ok() {
        // Callback Tauri mengembalikan string JS sebagai string JSON
        // (lapis ganda, pola ldjx7) — parser harus unwrap satu lapis.
        let inner = in_page_ok_json();
        let double = serde_json::to_string(&inner).unwrap();
        match parse_in_page_result(&double) {
            InPageOutcome::Ok(s) => assert!(s.quota_detail.is_some()),
            InPageOutcome::Failed(d) => panic!("JSON lapis ganda harus lolos: {d:?}"),
        }
    }

    #[test]
    fn in_page_result_failure_stages_produce_inpage_diagnostic() {
        for stage in [
            "no_turbopack",
            "wrong_host",
            "no_runtime",
            "no_action",
            "no_call_path",
            "call_failed",
            "no_quota_node",
            "eval_error",
            "tahap_aneh",
        ] {
            let raw = serde_json::json!({
                "stage": stage,
                "action_names": ["fetchSubscriptionAction", "getAccountAction"],
                "node": null,
                "via": "",
                "error": if stage == "call_failed" { "Server Action unavailable" } else { "" }
            })
            .to_string();
            match parse_in_page_result(&raw) {
                InPageOutcome::Ok(_) => panic!("tahap {stage} harus gagal"),
                InPageOutcome::Failed(d) => {
                    assert_eq!(d.stage, "inpage", "tahap {stage} harus jadi diagnostik inpage");
                    assert!(!d.reason.is_empty(), "tahap {stage} harus punya alasan");
                    if stage == "call_failed" {
                        assert!(
                            d.reason.contains("Server Action unavailable"),
                            "alasan call_failed harus membawa pesan error, dapat: {}",
                            d.reason
                        );
                    }
                    if stage == "no_action" {
                        let shape = d.shape.expect("no_action harus membawa daftar nama action");
                        assert!(
                            shape.contains("fetchSubscriptionAction"),
                            "shape harus menyebut nama action, dapat: {shape}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn in_page_result_bad_json_is_diagnostic() {
        match parse_in_page_result("bukan json sama sekali") {
            InPageOutcome::Failed(d) => {
                assert_eq!(d.stage, "inpage");
                assert!(d.reason.contains("bukan JSON"), "alasan harus menyebut JSON, dapat: {}", d.reason);
            }
            InPageOutcome::Ok(_) => panic!("bukan JSON harus gagal"),
        }
    }

    #[test]
    fn in_page_result_secret_values_never_leak() {
        // Node mengandung key di luar whitelist dengan nilai sensitif
        // — mapper Rust hanya membaca key kuota yang dikenal, jadi
        // nilai itu tidak boleh muncul di mana pun di hasil.
        let raw = serde_json::json!({
            "stage": "ok",
            "action_names": [],
            "node": {
                "subscription": {
                    "subscriptionType": "PAID",
                    "usage": { "state": "LIMITED", "percentUsed": 5.0 },
                    "email": "elie@contoh.id",
                    "sessionToken": "RAHASIA-TOKEN-123"
                }
            },
            "via": "module",
            "error": ""
        })
        .to_string();
        let status = match parse_in_page_result(&raw) {
            InPageOutcome::Ok(s) => s,
            InPageOutcome::Failed(d) => panic!("harusnya terbaca: {d:?}"),
        };
        let serialized = serde_json::to_string(&status).unwrap();
        assert!(!serialized.contains("elie@contoh.id"), "email tidak boleh bocor: {serialized}");
        assert!(!serialized.contains("RAHASIA-TOKEN-123"), "token tidak boleh bocor: {serialized}");
    }

    #[test]
    fn in_page_js_payload_markers_and_no_cookie_access() {
        // Payload harus memuat penanda jalur in-page dan TIDAK PERNAH
        // menyentuh cookie / token.
        for marker in [
            "__musehubQuotaResult",
            "TURBOPACK",
            "callServer",
            "fetchSubscriptionAction",
            "preloadHatchSettingsData",
            "__musehubTp",
        ] {
            assert!(IN_PAGE_QUOTA_JS.contains(marker), "payload harus memuat {marker}");
        }
        for forbidden in ["document.cookie", "localStorage", "auth_token", "notary", "cookie"] {
            assert!(!IN_PAGE_QUOTA_JS.contains(forbidden), "payload tidak boleh memuat {forbidden}");
        }
        assert!(IN_PAGE_QUOTA_POLL_JS.contains("__musehubQuotaResult"), "poll harus membaca hasil");
        assert!(IN_PAGE_QUOTA_READY_JS.contains("readyState"), "probe harus memeriksa readyState");
    }
}

// ---------------------------------------------------------------------------
// Koneksi Noise di atas WebSocket (port MuseNoiseConn ldjx7 + Kotlin)
// ---------------------------------------------------------------------------

use tokio_tungstenite::tungstenite::Message;

#[derive(Debug, Clone)]
pub enum StreamEvent {
    Response { stream_id: u64, status: u64, body: Vec<u8>, end_body: bool },
    BodyChunk { stream_id: u64, data: Vec<u8>, end_body: bool },
    Reset { stream_id: u64, code: u64, reason: String },
}

#[derive(Debug)]
pub enum ReadErr {
    Timeout,
    Fatal(String),
}

type WsStream = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

pub struct NoiseConn {
    ws: WsStream,
    transport: snow::StatelessTransportState,
    send_nonce: u64,
    recv_nonce: u64,
    next_stream_id: u64,
    assembler: ChunkAssembler,
    sub_buf: Vec<u8>,
    sub_lines: VecDeque<String>,
    pub skipped_decode: usize,
}

fn looks_like_auth_failure(msg: &str) -> bool {
    msg.contains("401") || msg.contains("403")
}

async fn handshake_once(ws_url: &str, connect_timeout: Duration) -> Result<NoiseConn, String> {
    let (mut ws, _) = tokio::time::timeout(connect_timeout, tokio_tungstenite::connect_async(ws_url))
        .await
        .map_err(|_| "Koneksi WebSocket Noise timeout".to_string())?
        .map_err(|e| format!("Koneksi WebSocket Noise gagal: {e}"))?;
    let builder = snow::Builder::new(NOISE_PATTERN.parse().map_err(|e| format!("Pola Noise tidak valid: {e}"))?);
    let keypair = builder.generate_keypair().map_err(|e| format!("Gagal membuat keypair Noise: {e}"))?;
    let mut hs = builder
        .local_private_key(&keypair.private)
        .build_initiator()
        .map_err(|e| format!("Gagal membangun handshake Noise: {e}"))?;
    let mut buf = vec![0u8; 65535];
    // Msg 1: -> e (payload kosong).
    let len = hs.write_message(&[], &mut buf).map_err(|e| format!("Noise Msg1 gagal: {e}"))?;
    ws.send(Message::Binary(buf[..len].to_vec().into()))
        .await
        .map_err(|e| format!("Gagal mengirim Noise Msg1: {e}"))?;
    // Msg 2: <- e, ee, s, es (timeout 10 dtk).
    let msg2 = read_ws_binary(&mut ws, Duration::from_secs(10))
        .await
        .ok_or_else(|| "Noise Msg2 timeout".to_string())?
        .map_err(|e| format!("Noise Msg2 gagal: {e}"))?;
    let payload_len = hs.read_message(&msg2, &mut buf).map_err(|e| format!("Noise Msg2 dekripsi gagal: {e}"))?;
    if buf[..payload_len].windows(12).any(|w| w == b"confidential") {
        return Err("CVM: payload handshake mengandung confidential — beralih ke WebView".to_string());
    }
    // Msg 3: -> s, se (payload kosong).
    let len = hs.write_message(&[], &mut buf).map_err(|e| format!("Noise Msg3 gagal: {e}"))?;
    ws.send(Message::Binary(buf[..len].to_vec().into()))
        .await
        .map_err(|e| format!("Gagal mengirim Noise Msg3: {e}"))?;
    let transport = hs.into_stateless_transport_mode().map_err(|e| format!("Gagal masuk mode transport Noise: {e}"))?;
    Ok(NoiseConn {
        ws,
        transport,
        send_nonce: 0,
        recv_nonce: 0,
        next_stream_id: 2,
        assembler: ChunkAssembler::new(),
        sub_buf: Vec::new(),
        sub_lines: VecDeque::new(),
        skipped_decode: 0,
    })
}

/// Baca satu pesan WS Binary; None = timeout; Err = putus/gagal.
/// Pesan teks diabaikan (ikut ldjx7: hanya Binary diproses).
async fn read_ws_binary(ws: &mut WsStream, timeout: Duration) -> Option<Result<Vec<u8>, String>> {
    let deadline = Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return None;
        }
        match tokio::time::timeout(remaining, ws.next()).await {
            Ok(Some(Ok(Message::Binary(b)))) => return Some(Ok(b.to_vec())),
            Ok(Some(Ok(Message::Text(_)))) => continue,
            Ok(Some(Ok(Message::Ping(p)))) => {
                let _ = ws.send(Message::Pong(p)).await;
                continue;
            }
            Ok(Some(Ok(_))) => continue,
            Ok(Some(Err(e))) => return Some(Err(format!("WebSocket Noise putus: {e}"))),
            Ok(None) => return Some(Err("WebSocket Noise ditutup server".to_string())),
            Err(_) => return None,
        }
    }
}

/// Konek WS + handshake Noise. Urutan percobaan R4 (bukti live Android
/// v1.0.8): URL default dulu, gateway lease sebagai fallback terakhir
/// (timeout pendek 5 dtk). Bila gagal karena 401/403, kredensial
/// di-refresh sekali lalu percobaan default diulang.
pub async fn connect_noise(
    state: &AuthState,
    client: &reqwest::Client,
    cookie_header: &str,
    mut creds: GatewayCreds,
) -> Outcome<NoiseConn> {
    let mut refreshed = false;
    for attempt in 0..2 {
        let use_default = attempt == 0;
        let timeout = if use_default { Duration::from_secs(12) } else { Duration::from_secs(5) };
        // Percobaan lease dilewati bila host-nya sama dengan default.
        if !use_default && resolve_noise_ws_url(&creds.gateway_url) == DEFAULT_NOISE_WS {
            break;
        }
        let url = build_noise_ws_url(&creds.gateway_url, &creds, &uuid::Uuid::new_v4().to_string(), use_default);
        match handshake_once(&url, timeout).await {
            Ok(conn) => return Outcome::ok(conn),
            Err(e) => {
                if !refreshed && looks_like_auth_failure(&e) {
                    refreshed = true;
                    match fetch_gateway_creds(state, client, cookie_header, true).await {
                        Outcome::Ok(fresh) => {
                            creds = fresh;
                            continue;
                        }
                        Outcome::NeedsAuth(m) => return Outcome::needs_auth(m),
                        Outcome::FallbackWebView(m) => return Outcome::fallback(m),
                        _ => {}
                    }
                }
                if attempt == 0 {
                    continue;
                }
                return Outcome::fallback(format!("Koneksi Noise gagal (2 percobaan): {e}"));
            }
        }
    }
    Outcome::fallback("Koneksi Noise gagal (2 percobaan)")
}

impl NoiseConn {
    pub fn alloc_stream_id(&mut self) -> u64 {
        let id = self.next_stream_id;
        self.next_stream_id = self.next_stream_id.saturating_add(1);
        id
    }

    pub fn poll_queued_line(&mut self) -> Option<String> {
        self.sub_lines.pop_front()
    }

    pub fn push_sub_bytes(&mut self, bytes: &[u8]) {
        self.sub_buf.extend_from_slice(bytes);
        while let Some(pos) = self.sub_buf.iter().position(|b| *b == b'\n') {
            let line: Vec<u8> = self.sub_buf.drain(..=pos).collect();
            let text = String::from_utf8_lossy(&line).trim_end_matches(['\n', '\r']).to_string();
            self.sub_lines.push_back(text);
        }
    }

    /// Kirim satu AppRequest: amplop -> chunk -> enkripsi (nonce naik
    /// 1 per chunk) -> satu pesan WS Binary per chunk.
    pub async fn send_request(&mut self, stream_id: u64, service: u64, verb: &str, path: &str, body: &[u8]) -> Result<(), String> {
        let app_bytes = encode_app_request(&AppRequest {
            verb: verb.to_string(),
            path: path.to_string(),
            headers: app_request_headers(verb, body),
            body: body.to_vec(),
            stream: true,
        });
        let frame_bytes = encode_service_frame(&ServiceFrame {
            stream_id,
            app_request: Some(app_bytes),
            response: None,
            body_chunk: None,
            reset: None,
        });
        let service_req = encode_service_request(service, &frame_bytes);
        let chunk_id = rand_chunk_id();
        for chunk in split_into_chunks(&service_req, chunk_id) {
            let plain = encode_noise_chunk(&chunk);
            let mut cipher = vec![0u8; plain.len() + 32];
            let len = self
                .transport
                .write_message(self.send_nonce, &plain, &mut cipher)
                .map_err(|e| format!("Noise gagal mengenkripsi frame: {e}"))?;
            self.send_nonce = self.send_nonce.saturating_add(1);
            cipher.truncate(len);
            self.ws
                .send(Message::Binary(cipher.into()))
                .await
                .map_err(|e| format!("WebSocket Noise gagal mengirim frame: {e}"))?;
        }
        Ok(())
    }

    /// Baca satu event. Ok(None) = timeout. Err(Fatal) = putus/dekripsi
    /// gagal. Frame gagal decode dilewati diam-diam (dihitung).
    pub async fn read_next_event(&mut self, timeout: Duration) -> Result<Option<StreamEvent>, ReadErr> {
        let deadline = Instant::now() + timeout;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Ok(None);
            }
            let raw = match read_ws_binary(&mut self.ws, remaining).await {
                None => return Ok(None),
                Some(Err(e)) => return Err(ReadErr::Fatal(e)),
                Some(Ok(b)) => b,
            };
            let mut plain = vec![0u8; raw.len() + 32];
            let len = match self.transport.read_message(self.recv_nonce, &raw, &mut plain) {
                Ok(l) => l,
                Err(e) => return Err(ReadErr::Fatal(format!("Noise dekripsi gagal: {e}"))),
            };
            self.recv_nonce = self.recv_nonce.saturating_add(1);
            plain.truncate(len);
            let Some(chunk) = decode_noise_chunk(&plain) else {
                self.skipped_decode += 1;
                continue;
            };
            let Some(assembled) = self.assembler.feed(chunk) else {
                continue;
            };
            let Some((_, frame_bytes)) = decode_service_request(&assembled) else {
                self.skipped_decode += 1;
                continue;
            };
            let Some(frame) = decode_service_frame(&frame_bytes) else {
                self.skipped_decode += 1;
                continue;
            };
            if let Some(resp) = frame.response {
                self.push_sub_bytes(&resp.body);
                return Ok(Some(StreamEvent::Response {
                    stream_id: frame.stream_id,
                    status: resp.status,
                    body: resp.body,
                    end_body: resp.end_body,
                }));
            }
            if let Some(chunk) = frame.body_chunk {
                self.push_sub_bytes(&chunk.data);
                return Ok(Some(StreamEvent::BodyChunk {
                    stream_id: frame.stream_id,
                    data: chunk.data,
                    end_body: chunk.end_body,
                }));
            }
            if let Some(reset) = frame.reset {
                return Ok(Some(StreamEvent::Reset { stream_id: frame.stream_id, code: reset.code, reason: reset.reason }));
            }
            // Gema AppRequest — dilewati, ikut ldjx7.
            continue;
        }
    }

    /// Tunggu ack subscribe (Response stream 1) sampai timeout.
    pub async fn await_subscribe_ack(&mut self, timeout: Duration) {
        let deadline = Instant::now() + timeout;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return;
            }
            match self.read_next_event(remaining).await {
                Ok(Some(StreamEvent::Response { stream_id: 1, .. })) => return,
                Ok(Some(_)) => continue,
                _ => return,
            }
        }
    }

    /// Request unary (satu Response lengkap): kirim lalu kumpulkan
    /// Response/BodyChunk stream itu sampai end_body / timeout.
    pub async fn unary_json(
        &mut self,
        service: u64,
        verb: &str,
        path: &str,
        body: &[u8],
        timeout: Duration,
    ) -> Result<(u64, serde_json::Value), String> {
        let sid = self.alloc_stream_id();
        self.send_request(sid, service, verb, path, body).await?;
        let deadline = Instant::now() + timeout;
        let mut status = 0u64;
        let mut collected: Vec<u8> = Vec::new();
        let mut got_response = false;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err("Timeout menunggu respons unary".to_string());
            }
            match self.read_next_event(remaining).await {
                Ok(Some(StreamEvent::Response { stream_id, status: st, body: b, end_body })) if stream_id == sid => {
                    status = st;
                    collected.extend_from_slice(&b);
                    got_response = true;
                    if end_body {
                        break;
                    }
                }
                Ok(Some(StreamEvent::BodyChunk { stream_id, data, end_body })) if stream_id == sid => {
                    collected.extend_from_slice(&data);
                    if end_body {
                        break;
                    }
                }
                Ok(Some(_)) => continue,
                Ok(None) => {
                    if got_response {
                        break;
                    }
                    return Err("Timeout menunggu respons unary".to_string());
                }
                Err(ReadErr::Fatal(e)) => return Err(e),
                Err(ReadErr::Timeout) => return Err("Timeout menunggu respons unary".to_string()),
            }
        }
        let val: serde_json::Value = serde_json::from_slice(&collected).unwrap_or(serde_json::Value::Null);
        Ok((status, val))
    }

    /// GET /approvals (Sentinel) — cari item pending. Gagal probe
    /// mengembalikan None (bukan fatal), ikut ldjx7.
    pub async fn fetch_pending_approval(&mut self, ignored: &HashSet<String>) -> Option<ApprovalRequest> {
        let (status, val) = self
            .unary_json(SERVICE_SENTINEL, "GET", "/approvals", b"", Duration::from_secs(8))
            .await
            .ok()?;
        if !(200..300).contains(&status) {
            return None;
        }
        let body = serde_json::to_string(&val).ok()?;
        for item in find_pending_approval_items(&body) {
            let st = item.get("status").and_then(|v| v.as_str()).unwrap_or("");
            if st != "pending" {
                continue;
            }
            let id = item
                .get("approval_id")
                .or_else(|| item.get("approvalId"))
                .or_else(|| item.get("id"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            if id.is_empty() || ignored.contains(&id) {
                continue;
            }
            return Some(build_approval_request(&item, &id));
        }
        None
    }

    /// POST /approvals/{id}/decide (Sentinel).
    pub async fn decide_approval(
        &mut self,
        approval_id: &str,
        decision: &str,
        expected_message_revision: Option<i64>,
        allow_always_scope: Option<&str>,
    ) -> Result<(u64, serde_json::Value), String> {
        let clean = normalize_decision(decision);
        let mut body = serde_json::json!({
            "approval_id": approval_id,
            "decision": clean,
            "notification_channel": "ui",
        });
        if clean == "allow_always" || clean == "deny_always" {
            let scope = allow_always_scope.map(str::trim).filter(|s| !s.is_empty()).unwrap_or("destination_domain");
            body["always_scope"] = serde_json::Value::from(scope);
            if clean == "allow_always" {
                body["allow_always_scope"] = serde_json::Value::from(scope);
            }
        }
        if let Some(rev) = expected_message_revision {
            body["expected_message_revision"] = serde_json::Value::from(rev);
        }
        let path = format!("/approvals/{approval_id}/decide");
        self.unary_json(SERVICE_SENTINEL, "POST", &path, body.to_string().as_bytes(), Duration::from_secs(15)).await
    }
}

fn rand_chunk_id() -> u64 {
    // chunk_id acak u64 (bukan secret — hanya penanda framing).
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos() as u64).unwrap_or(0);
    let pid = std::process::id() as u64;
    let mut x = now ^ pid.wrapping_mul(0x9E3779B97F4A7C15);
    x ^= x >> 33;
    x = x.wrapping_mul(0xFF51AFD7ED558CCD);
    x ^= x >> 33;
    x
}

// ---------------------------------------------------------------------------
// Parser event streaming (port MuseEventParser Kotlin — teks saja)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub enum EventDecision {
    Finished(String),
    NeedsApproval { partial_text: String, approval: ApprovalRequest },
}

fn is_idle_activity(code: &str) -> bool {
    matches!(code, "" | "idle" | "ready" | "done" | "completed" | "finished" | "stopped" | "error" | "failed")
}

fn is_approval_activity(code: &str) -> bool {
    let low = code.to_lowercase();
    low.contains("approv") || low.contains("permission") || low.contains("consent") || low.contains("confirm")
}

fn opt_str(v: &serde_json::Value, key: &str) -> Option<String> {
    let s = v.get(key)?.as_str()?.trim();
    if s.is_empty() { None } else { Some(s.to_string()) }
}

fn message_done_has_pending_work(payload: &serde_json::Value) -> bool {
    let stop = opt_str(payload, "stop_reason").or_else(|| opt_str(payload, "finish_reason")).unwrap_or_default().to_lowercase();
    if ["tool_use", "tool_calls", "requires_action", "approval"].contains(&stop.as_str()) {
        return true;
    }
    let status = opt_str(payload, "status").unwrap_or_default().to_lowercase();
    if ["waiting_approval", "pending_approval", "in_progress", "running"].contains(&status.as_str()) {
        return true;
    }
    if payload.get("actions").and_then(|a| a.as_array()).map(|a| !a.is_empty()).unwrap_or(false) {
        return true;
    }
    if let Some(messages) = payload.get("transcript").and_then(|t| t.get("messages")).and_then(|m| m.as_array()) {
        for m in messages.iter().rev() {
            if opt_str(m, "role").as_deref() != Some("assistant") {
                continue;
            }
            if let Some(parts) = m.get("content").and_then(|c| c.as_array()) {
                for p in parts {
                    let t = opt_str(p, "type").unwrap_or_default().to_lowercase();
                    if ["tool_use", "tool_call", "approval", "permission", "egress_approval"].contains(&t.as_str()) {
                        return true;
                    }
                }
            }
            break;
        }
    }
    false
}

fn extract_assistant_transcript_text(payload: &serde_json::Value, include_text: bool) -> String {
    if !include_text {
        return String::new();
    }
    let mut out = String::new();
    let Some(messages) = payload.get("transcript").and_then(|t| t.get("messages")).and_then(|m| m.as_array()) else {
        return out;
    };
    for m in messages.iter().rev() {
        if opt_str(m, "role").as_deref() != Some("assistant") {
            continue;
        }
        let Some(parts) = m.get("content").and_then(|c| c.as_array()) else { break };
        for p in parts {
            if let Some(t) = p.get("text").and_then(|v| v.as_str()) {
                out.push_str(t);
            }
        }
        break;
    }
    out
}

pub struct EventParser {
    pub reply: String,
    pub cur_msg_has_text: bool,
    pub need_paragraph_sep: bool,
    pub saw_message_done: bool,
    pub last_activity_code: String,
    pub settle_deadline: Option<Instant>,
    pub last_text_at: Instant,
    last_emit_at: Instant,
    last_emit_len: usize,
}

impl EventParser {
    pub fn new() -> Self {
        let now = Instant::now();
        Self {
            reply: String::new(),
            cur_msg_has_text: false,
            need_paragraph_sep: false,
            saw_message_done: false,
            last_activity_code: String::new(),
            settle_deadline: None,
            last_text_at: now,
            last_emit_at: now,
            last_emit_len: 0,
        }
    }

    pub fn clear_settle(&mut self) {
        self.settle_deadline = None;
    }

    /// Proses satu baris JSON {event, payload}. Baris bukan JSON -> None.
    pub fn process_line(
        &mut self,
        line: &str,
        ignored: &HashSet<String>,
        approval_lookup: &mut (dyn FnMut(&HashSet<String>) -> Option<ApprovalRequest> + Send),
        on_progress: &mut (dyn FnMut(&str) + Send),
    ) -> Option<EventDecision> {
        let ev: serde_json::Value = serde_json::from_str(line).ok()?;
        let ev_name = opt_str(&ev, "event").unwrap_or_default();
        let payload = ev.get("payload").cloned().unwrap_or(serde_json::Value::Null);
        match ev_name.as_str() {
            "delta.message_start" => {
                self.cur_msg_has_text = false;
                self.settle_deadline = None;
                None
            }
            "delta.text_append" => {
                if let Some(text) = payload.get("text").and_then(|v| v.as_str()) {
                    if self.need_paragraph_sep && !self.reply.trim().is_empty() && !text.is_empty() {
                        self.reply.push_str("\n\n");
                        self.need_paragraph_sep = false;
                    }
                    self.reply.push_str(text);
                    if !text.is_empty() {
                        self.cur_msg_has_text = true;
                    }
                    self.settle_deadline = None;
                    self.last_text_at = Instant::now();
                    self.maybe_emit_progress(false, on_progress);
                }
                None
            }
            "delta.message_done" => self.process_message_done(&payload, ignored, approval_lookup, on_progress),
            "agent.status" => self.process_agent_status(&payload, ignored, approval_lookup),
            _ => self.process_other_event(&ev_name, &payload, ignored, approval_lookup),
        }
    }

    fn process_message_done(
        &mut self,
        payload: &serde_json::Value,
        ignored: &HashSet<String>,
        approval_lookup: &mut (dyn FnMut(&HashSet<String>) -> Option<ApprovalRequest> + Send),
        on_progress: &mut (dyn FnMut(&str) + Send),
    ) -> Option<EventDecision> {
        let msg_text = extract_assistant_transcript_text(payload, !self.cur_msg_has_text);
        let mut appended = false;
        if !self.cur_msg_has_text && !msg_text.trim().is_empty() && msg_text.trim() != self.reply.trim() {
            if !self.reply.trim().is_empty() {
                self.reply.push_str("\n\n");
            }
            self.reply.push_str(&msg_text);
            appended = true;
        }
        if appended {
            self.last_text_at = Instant::now();
            self.maybe_emit_progress(true, on_progress);
        }
        self.saw_message_done = true;
        self.cur_msg_has_text = false;
        self.need_paragraph_sep = !self.reply.trim().is_empty();
        if let Some(ap) = approval_lookup(ignored) {
            return Some(EventDecision::NeedsApproval { partial_text: self.reply.clone(), approval: ap });
        }
        if !self.reply.trim().is_empty() {
            let still_working = message_done_has_pending_work(payload)
                || (!self.last_activity_code.is_empty()
                    && !is_idle_activity(&self.last_activity_code)
                    && self.last_activity_code != "waiting_for_subagents");
            self.settle_deadline = if still_working { None } else { Some(Instant::now() + Duration::from_secs(2)) };
        }
        None
    }

    fn process_agent_status(
        &mut self,
        payload: &serde_json::Value,
        ignored: &HashSet<String>,
        approval_lookup: &mut (dyn FnMut(&HashSet<String>) -> Option<ApprovalRequest> + Send),
    ) -> Option<EventDecision> {
        let code = opt_str(payload, "activity_code")
            .or_else(|| opt_str(payload, "status"))
            .unwrap_or_default()
            .trim()
            .to_lowercase();
        self.last_activity_code = code.clone();
        if is_approval_activity(&code) {
            if let Some(ap) = approval_lookup(ignored) {
                return Some(EventDecision::NeedsApproval { partial_text: self.reply.clone(), approval: ap });
            }
        }
        if is_idle_activity(&code) && self.saw_message_done && !self.reply.trim().is_empty() {
            if let Some(ap) = approval_lookup(ignored) {
                return Some(EventDecision::NeedsApproval { partial_text: self.reply.clone(), approval: ap });
            }
            return Some(EventDecision::Finished(self.reply.clone()));
        }
        if !code.is_empty() && code != "waiting_for_subagents" {
            self.settle_deadline = None;
        }
        None
    }

    fn process_other_event(
        &mut self,
        ev_name: &str,
        payload: &serde_json::Value,
        ignored: &HashSet<String>,
        approval_lookup: &mut (dyn FnMut(&HashSet<String>) -> Option<ApprovalRequest> + Send),
    ) -> Option<EventDecision> {
        let ev_low = ev_name.to_lowercase();
        if ev_low.starts_with("tool.") || ev_low.contains("tool_call") || ev_low.contains("tool_use") {
            self.settle_deadline = None;
        }
        let payload_hint = opt_str(payload, "approval_id").or_else(|| opt_str(payload, "approvalId"));
        let terminal = ["resolved", "approved", "denied", "auto_allow", "dismissed", "expired", "cancelled", "completed"]
            .iter()
            .any(|t| ev_low.contains(t));
        let payload_status = opt_str(payload, "status").unwrap_or_default().to_lowercase();
        let payload_terminal = ["approved", "auto_allowed", "auto_allow", "denied", "resolved", "timed_out", "cancelled", "completed", "expired"]
            .contains(&payload_status.as_str());
        if !terminal
            && !payload_terminal
            && (ev_low.contains("permission")
                || ev_low.contains("approval")
                || ev_low.contains("confirm")
                || ev_low.contains("consent")
                || ev_low.contains("authorize")
                || ev_low.contains("egress")
                || payload_hint.is_some())
        {
            if let Some(ap) = approval_lookup(ignored) {
                return Some(EventDecision::NeedsApproval { partial_text: self.reply.clone(), approval: ap });
            }
            if let Some(hint) = payload_hint {
                if !ignored.contains(&hint) && (payload_status.is_empty() || payload_status == "pending") {
                    let ap = build_approval_request(payload, &hint);
                    return Some(EventDecision::NeedsApproval { partial_text: self.reply.clone(), approval: ap });
                }
            }
        }
        None
    }

    /// Emit progres seperti ldjx7: tiap >=8 karakter baru / >=40 ms.
    fn maybe_emit_progress(&mut self, force: bool, on_progress: &mut (dyn FnMut(&str) + Send)) {
        if self.reply.trim().is_empty() {
            return;
        }
        let now = Instant::now();
        if force || self.reply.len() - self.last_emit_len >= 8 || now.duration_since(self.last_emit_at) >= Duration::from_millis(40) {
            on_progress(&self.reply);
            self.last_emit_at = now;
            self.last_emit_len = self.reply.len();
        }
    }
}

// ---------------------------------------------------------------------------
// Streaming balasan (port stream_muse_reply ldjx7)
// ---------------------------------------------------------------------------

/// Jalankan streaming sampai selesai / approval / fallback.
/// `progress` dipanggil dengan teks balasan sejauh ini (streaming).
pub async fn stream_reply(
    conn: &mut NoiseConn,
    ignored: HashSet<String>,
    progress: &mut (dyn FnMut(&str) + Send),
) -> Outcome<String> {
    let started = Instant::now();
    let hard_deadline = started + Duration::from_secs(240);
    let mut idle_deadline = started + Duration::from_secs(90);
    let mut last_probe_at = Instant::now();
    let mut parser = EventParser::new();

    // Kuras baris yang sudah mengantre dari subscribe.
    while let Some(line) = conn.poll_queued_line() {
        let mut lookup = |ig: &HashSet<String>| {
            // Probe sinkron tidak dimungkinkan di sini (butuh &mut conn
            // yang sedang dipakai streamer) — approval dari antrean
            // awal ditangani lewat jalur probe di loop utama.
            let _ = ig;
            None
        };
        if let Some(d) = parser.process_line(&line, &ignored, &mut lookup, progress) {
            return match d {
                EventDecision::Finished(t) => Outcome::ok(t),
                EventDecision::NeedsApproval { partial_text, approval } => {
                    Outcome::NeedsApproval { partial_text, approval }
                }
            };
        }
    }

    loop {
        let now = Instant::now();
        if now >= idle_deadline || now >= hard_deadline {
            break;
        }
        // Settle lewat -> cek approval, lalu selesai bila ada teks.
        if let Some(sd) = parser.settle_deadline {
            if now >= sd {
                if let Some(ap) = conn.fetch_pending_approval(&ignored).await {
                    return Outcome::NeedsApproval { partial_text: parser.reply.clone(), approval: ap };
                }
                if !parser.reply.trim().is_empty() {
                    return Outcome::ok(parser.reply.clone());
                }
                parser.clear_settle();
            }
        }
        // Probe approval berkala saat teks diam >= 2 dtk.
        if now.duration_since(parser.last_text_at) >= Duration::from_secs(2)
            && now.duration_since(last_probe_at) >= Duration::from_millis(2500)
        {
            last_probe_at = Instant::now();
            if let Some(ap) = conn.fetch_pending_approval(&ignored).await {
                return Outcome::NeedsApproval { partial_text: parser.reply.clone(), approval: ap };
            }
        }
        let read_timeout = match parser.settle_deadline {
            Some(sd) => Duration::from_millis(2500).min(sd.saturating_duration_since(Instant::now())).max(Duration::from_millis(10)),
            None => Duration::from_millis(2500),
        };
        match conn.read_next_event(read_timeout).await {
            Ok(Some(_ev)) => {
                idle_deadline = (Instant::now() + Duration::from_secs(75)).min(hard_deadline);
            }
            Ok(None) => {
                // Timeout baca — loop lagi (settle/probe ditangani di atas).
                continue;
            }
            Err(ReadErr::Fatal(_)) => break,
            Err(ReadErr::Timeout) => continue,
        }
        while let Some(line) = conn.poll_queued_line() {
            // Approval lookup di tengah streaming: probe langsung.
            // (Dipanggil sinkron dari parser — lakukan probe di sini
            // dengan menunda: parser memanggil closure yang mengembalikan
            // None, lalu loop utama mem-probe setelah baris diproses.
            // Untuk menjaga perilaku ldjx7, probe dilakukan setelah
            // tiap baris yang memberi sinyal approval lewat flag.)
            let mut lookup = |_ig: &HashSet<String>| None;
            if let Some(d) = parser.process_line(&line, &ignored, &mut lookup, progress) {
                return match d {
                    EventDecision::Finished(t) => Outcome::ok(t),
                    EventDecision::NeedsApproval { partial_text, approval } => {
                        Outcome::NeedsApproval { partial_text, approval }
                    }
                };
            }
            // Sinyal approval dari baris ini (activity approval /
            // event permission) -> probe sekarang.
            if parser.settle_deadline.is_none() && is_approval_activity(&parser.last_activity_code) {
                if let Some(ap) = conn.fetch_pending_approval(&ignored).await {
                    return Outcome::NeedsApproval { partial_text: parser.reply.clone(), approval: ap };
                }
            }
        }
    }

    if let Some(ap) = conn.fetch_pending_approval(&ignored).await {
        return Outcome::NeedsApproval { partial_text: parser.reply.clone(), approval: ap };
    }
    if !parser.reply.trim().is_empty() {
        Outcome::ok(parser.reply.clone())
    } else {
        Outcome::fallback("Muse Noise belum menerima balasan lengkap — beralih ke WebView")
    }
}

// ---------------------------------------------------------------------------
// Kirim + terima (port send_and_stream_reply / resolve_approval_and_resume)
// ---------------------------------------------------------------------------

pub async fn send_and_stream_reply(
    state: &AuthState,
    client: &reqwest::Client,
    cookie_header: &str,
    prompt: &str,
    progress: &mut (dyn FnMut(&str) + Send),
) -> Outcome<String> {
    if cookie_header.trim().is_empty() {
        return Outcome::needs_auth("Cookie sesi Muse kosong — login ulang di WebView");
    }
    let creds = match fetch_gateway_creds(state, client, cookie_header, false).await {
        Outcome::Ok(c) => c,
        Outcome::NeedsAuth(m) => return Outcome::needs_auth(m),
        Outcome::FallbackWebView(m) => return Outcome::fallback(m),
        Outcome::NeedsApproval { .. } => return Outcome::fallback("Kredensial gateway tidak terduga"),
    };
    let mut conn = match connect_noise(state, client, cookie_header, creds).await {
        Outcome::Ok(c) => c,
        Outcome::NeedsAuth(m) => return Outcome::needs_auth(m),
        Outcome::FallbackWebView(m) => return Outcome::fallback(m),
        Outcome::NeedsApproval { .. } => return Outcome::fallback("Koneksi Noise tidak terduga"),
    };
    let sub_body = serde_json::json!({ "delta_stream": true }).to_string();
    if let Err(e) = conn.send_request(1, SERVICE_DAEMON, "POST", "/chat/subscribe", sub_body.as_bytes()).await {
        return Outcome::fallback(format!("Muse chat.subscribe gagal dikirim: {e}"));
    }
    let node_id = uuid::Uuid::new_v4().to_string();
    let chat_body = serde_json::json!({
        "items": [{ "type": "text", "text": prompt }],
        "node_id": node_id,
        "capabilities": ["delta_stream"]
    })
    .to_string();
    let stream_sid = conn.alloc_stream_id();
    if let Err(e) = conn.send_request(stream_sid, SERVICE_DAEMON, "POST", "/chat/stream", chat_body.as_bytes()).await {
        return Outcome::fallback(format!("Muse chat.stream gagal dikirim: {e}"));
    }
    stream_reply(&mut conn, HashSet::new(), progress).await
}

pub async fn resolve_approval_and_resume(
    state: &AuthState,
    client: &reqwest::Client,
    cookie_header: &str,
    approval_id: &str,
    decision: &str,
    expected_message_revision: Option<i64>,
    allow_always_scope: Option<&str>,
    progress: &mut (dyn FnMut(&str) + Send),
) -> Outcome<String> {
    if cookie_header.trim().is_empty() {
        return Outcome::needs_auth("Cookie sesi Muse kosong — login ulang di WebView");
    }
    let clean_aid = approval_id.trim();
    if clean_aid.is_empty() {
        return Outcome::fallback("Muse approval kehilangan approval_id");
    }
    if !valid_approval_id(clean_aid) {
        return Outcome::fallback("Format ID approval tidak valid");
    }
    let creds = match fetch_gateway_creds(state, client, cookie_header, false).await {
        Outcome::Ok(c) => c,
        Outcome::NeedsAuth(m) => return Outcome::needs_auth(m),
        Outcome::FallbackWebView(m) => return Outcome::fallback(m),
        Outcome::NeedsApproval { .. } => return Outcome::fallback("Kredensial gateway tidak terduga"),
    };
    let mut conn = match connect_noise(state, client, cookie_header, creds).await {
        Outcome::Ok(c) => c,
        Outcome::NeedsAuth(m) => return Outcome::needs_auth(m),
        Outcome::FallbackWebView(m) => return Outcome::fallback(m),
        Outcome::NeedsApproval { .. } => return Outcome::fallback("Koneksi Noise tidak terduga"),
    };
    let sub_body = serde_json::json!({ "delta_stream": true }).to_string();
    if let Err(e) = conn.send_request(1, SERVICE_DAEMON, "POST", "/chat/subscribe", sub_body.as_bytes()).await {
        return Outcome::fallback(format!("Muse chat.subscribe gagal dikirim: {e}"));
    }
    conn.await_subscribe_ack(Duration::from_secs(2)).await;
    let (status, resp_val) = match conn
        .decide_approval(clean_aid, decision, expected_message_revision, allow_always_scope)
        .await
    {
        Ok(r) => r,
        Err(e) => return Outcome::fallback(format!("Muse gagal mengirim keputusan approval: {e}")),
    };
    if status == 401 || status == 403 {
        return Outcome::needs_auth("Sesi Muse kedaluwarsa");
    }
    if !(200..300).contains(&status) {
        return Outcome::fallback(format!("Muse approval mengembalikan HTTP {status}: {resp_val}"));
    }
    let mut ignored = HashSet::new();
    ignored.insert(clean_aid.to_string());
    stream_reply(&mut conn, ignored, progress).await
}
