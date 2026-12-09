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
/// bundle JS) | "parse" (respons diterima tapi parser tidak mengenalinya).
///
/// `shape` = NAMA KEY JSON saja (top-level + key di dalam `usage` bila
/// ada), dipotong secukupnya — TANPA nilai apa pun, supaya user bisa
/// melaporkan persis bentuk yang diterima tanpa membocorkan secret.
/// PENGECUALIAN (v1.0.26, stage `post`): shape berisi potongan isi
/// body error server (maks 300 karakter, tag HTML dihilangkan) supaya
/// penolakan HTTP — mis. 409 karena ID action basi — bisa dibaca.
/// Body error datang dari server dan tidak pernah mengandung cookie /
/// token kita; frontend tetap me-escape teks ini sebelum tampil.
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

fn extract_sub_action_id_from_script(js: &str) -> Option<String> {
    let needle = "fetchSubscriptionAction";
    let pos = js.find(needle)?;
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

async fn discover_sub_action_id(client: &reqwest::Client, cookie_header: &str, origin: &str) -> Option<String> {
    let html = client.get(format!("{origin}/")).headers(muse_headers(cookie_header)).send().await.ok()?.text().await.ok()?;
    let mut paths: Vec<String> = Vec::new();
    let mut rest = html.as_str();
    while let Some(idx) = rest.find("/_next/static/") {
        let sub = &rest[idx..];
        if let Some(end) = sub.find(['"', '\'']) {
            let path = &sub[..end];
            if path.ends_with(".js") && !paths.contains(&path.to_string()) {
                paths.push(path.to_string());
                if paths.len() >= 12 {
                    break;
                }
            }
            rest = &sub[end..];
        } else {
            break;
        }
    }
    for path in paths {
        if let Ok(resp) = client.get(format!("{origin}{path}")).headers(muse_headers(cookie_header)).send().await {
            if let Ok(js) = resp.text().await {
                if let Some(id) = extract_sub_action_id_from_script(&js) {
                    return Some(id);
                }
            }
        }
    }
    None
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
        Some(fresh) if fresh != action_id => {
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
        Some(_) => {
            // Discovery berhasil tapi ID-nya sama — parse-lah yang gagal.
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                "parse",
                "Respons action diterima tapi bentuknya tidak dikenali parser (tidak ada objek usage yang dikenal)",
                shape,
            )));
        }
        None => {
            return Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
                "discovery",
                "ID action fetchSubscriptionAction tidak ditemukan di bundle JS (discovery gagal) — respons pertama tetap tidak bisa diparse",
                shape,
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
        Some(fresh) if fresh != action_id => {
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
        Some(_) => Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
            "post",
            format!("POST fetchSubscriptionAction gagal (HTTP {first_status}); ID action segar di bundle JS sama dengan yang dipakai — tidak ada ID lain untuk dicoba"),
            first_err.body_snippet(),
        ))),
        None => Outcome::ok(status_with_diagnostic(TokenDiagnostic::with_shape(
            "post",
            format!("POST fetchSubscriptionAction gagal (HTTP {first_status}); pencarian ID action segar di bundle JS tidak menemukan ID (discovery gagal)"),
            first_err.body_snippet(),
        ))),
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
    }

    struct MockSubServer {
        seen_actions: std::sync::Arc<Mutex<Vec<String>>>,
        seen_cookie: std::sync::Arc<Mutex<Vec<String>>>,
        homepage_gets: std::sync::Arc<Mutex<usize>>,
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
        let server = MockSubServer {
            seen_actions: seen_actions.clone(),
            seen_cookie: seen_cookie.clone(),
            homepage_gets: homepage_gets.clone(),
        };
        tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else { break };
                let config = config.clone();
                let seen_actions = seen_actions.clone();
                let seen_cookie = seen_cookie.clone();
                let homepage_gets = homepage_gets.clone();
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
                        let html = "<html><head><script src=\"/_next/static/chunks/app-test.js\"></script></head><body></body></html>";
                        mock_respond(&mut socket, 200, "text/html", html).await;
                        return;
                    }
                    if method == "GET" && path == "/_next/static/chunks/app-test.js" {
                        let js = format!(
                            "var x=createServerReference)(\"{}\",\"x\",\"fetchSubscriptionAction\");",
                            config.bundle_id
                        );
                        mock_respond(&mut socket, 200, "text/javascript", &js).await;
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
                            mock_respond(&mut socket, 200, "text/x-component", MOCK_VALID_BODY).await;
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
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            bundle_id: MOCK_FRESH_ID.to_string(),
            stale_id: MOCK_STALE_ID.to_string(),
            fresh_also_409: false,
            post_500: false,
        })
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
            bundle_id: MOCK_FRESH_ID.to_string(),
            stale_id: MOCK_STALE_ID.to_string(),
            fresh_also_409: true,
            post_500: false,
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
        let (origin, server) = start_mock_sub_server(MockSubConfig {
            bundle_id: MOCK_STALE_ID.to_string(),
            stale_id: MOCK_STALE_ID.to_string(),
            fresh_also_409: false,
            post_500: false,
        })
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
            bundle_id: MOCK_FRESH_ID.to_string(),
            stale_id: MOCK_STALE_ID.to_string(),
            fresh_also_409: false,
            post_500: true,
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
