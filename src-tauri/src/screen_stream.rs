//! Native Android Screen Stream client core (100% Rust, `str0m` 0.14 WebRTC).
//!
//! Architecture:
//! - Signaling over My-Server Backend WebSocket (`/api/v1/screen-stream/ws`) following
//!   the active LAN/WAN server route resolved by `ServerStore` + `route_cache`.
//! - Multi-candidate ICE discovery: Direct LAN -> ZeroTier / STUN P2P WAN -> Optional TURN Relay.
//! - Zero third-party mesh daemons outside ZeroTier; no OpenSSL dependencies.
//! - Automatic ICE restart + signaling reconnection on Wi-Fi <-> 5G network handover.
//! - Bounded drop-oldest ring buffers passing Annex-B H.264 video NALs and Opus audio packets
//!   across JNI into Kotlin (`NativeRemoteScreenActivity.kt`).
//! - Guaranteed `InputEvent::ReleaseAll` cleanup on disconnect, handover, and shutdown.

use crate::proxy::CachedRoute;
use crate::servers::{is_private_or_local_url, resolve_server_route, ServerStore};
use futures_util::{FutureExt, SinkExt, StreamExt};
use myserver_stream_proto::input::{InputEvent, InputPacket};
use myserver_stream_proto::security::PermissionMode;
use myserver_stream_proto::signaling::{
    IceServerEntry, MonitorInfo, PlatformKind, SignalingMessage, TargetKind,
};
use myserver_stream_proto::telemetry::{RouteTier, StreamStatsSnapshot};
use myserver_stream_proto::PROTOCOL_VERSION;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::panic::AssertUnwindSafe;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Once, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use str0m::change::{SdpAnswer, SdpOffer, SdpPendingOffer};
use str0m::channel::ChannelId;
use str0m::media::{Direction, Frequency, KeyframeRequestKind, MediaKind, MediaTime, Mid, Pt};
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input, Output, Rtc};
use tokio::net::UdpSocket as TokioUdpSocket;
use tokio::sync::{mpsc, Notify, RwLock};
use tokio_tungstenite::tungstenite::Message as WsMessage;
use tokio_tungstenite::{connect_async, connect_async_tls_with_config, Connector};
use url::Url;

static CRYPTO_PROVIDER_ONCE: Once = Once::new();

fn ensure_crypto_providers() {
    CRYPTO_PROVIDER_ONCE.call_once(|| {
        str0m::crypto::from_feature_flags().install_process_default();
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
}

#[derive(Debug)]
struct LanInsecureCertVerifier;

impl rustls::client::danger::ServerCertVerifier for LanInsecureCertVerifier {
    fn verify_server_cert(
        &self,
        _end_entity: &rustls::pki_types::CertificateDer<'_>,
        _intermediates: &[rustls::pki_types::CertificateDer<'_>],
        _server_name: &rustls::pki_types::ServerName<'_>,
        _ocsp_response: &[u8],
        _now: rustls::pki_types::UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        Ok(rustls::client::danger::ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &rustls::crypto::ring::default_provider().signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &rustls::crypto::ring::default_provider().signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        rustls::crypto::ring::default_provider()
            .signature_verification_algorithms
            .supported_schemes()
    }
}

async fn connect_ws_tls_flexible(
    ws_url: &str,
) -> Result<
    tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
    String,
> {
    ensure_crypto_providers();
    let http_equiv = ws_url
        .replacen("wss://", "https://", 1)
        .replacen("ws://", "http://", 1);
    if ws_url.starts_with("wss://") && is_private_or_local_url(&http_equiv) {
        let cfg = rustls::ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(LanInsecureCertVerifier))
            .with_no_client_auth();
        let connector = Connector::Rustls(Arc::new(cfg));
        let (ws_stream, _) = connect_async_tls_with_config(ws_url, None, false, Some(connector))
            .await
            .map_err(|e| format!("Signaling LAN WSS connect failed: {e}"))?;
        Ok(ws_stream)
    } else {
        let (ws_stream, _) = connect_async(ws_url)
            .await
            .map_err(|e| format!("Signaling WS connect failed: {e}"))?;
        Ok(ws_stream)
    }
}

pub fn pick_matching_local_addr(candidates: &[SocketAddr], remote_ip: IpAddr) -> SocketAddr {
    if let IpAddr::V4(rem_v4) = remote_ip {
        let ro = rem_v4.octets();
        if let Some(found) = candidates.iter().find(|c| match c.ip() {
            IpAddr::V4(lv4) => {
                let lo = lv4.octets();
                lo[0] == ro[0] && lo[1] == ro[1] && lo[2] == ro[2]
            }
            _ => false,
        }) {
            return *found;
        }
        if let Some(found) = candidates.iter().find(|c| match c.ip() {
            IpAddr::V4(lv4) => {
                let lo = lv4.octets();
                lo[0] == ro[0] && lo[1] == ro[1]
            }
            _ => false,
        }) {
            return *found;
        }
    }
    candidates
        .iter()
        .copied()
        .find(|c| !c.ip().is_loopback() && !c.ip().is_unspecified())
        .or_else(|| candidates.first().copied())
        .unwrap_or_else(|| SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0))
}

fn split_annex_b_nals_android(bitstream: &[u8]) -> Vec<&[u8]> {
    let mut starts: Vec<(usize, usize)> = Vec::new();
    let mut i = 0usize;
    let n = bitstream.len();
    while i + 3 <= n {
        if bitstream[i] == 0 && bitstream[i + 1] == 0 {
            if i + 4 <= n && bitstream[i + 2] == 0 && bitstream[i + 3] == 1 {
                starts.push((i, i + 4));
                i += 4;
                continue;
            }
            if bitstream[i + 2] == 1 {
                starts.push((i, i + 3));
                i += 3;
                continue;
            }
        }
        i += 1;
    }
    let mut out = Vec::with_capacity(starts.len());
    for idx in 0..starts.len() {
        let start = starts[idx].1;
        let end = if idx + 1 < starts.len() {
            starts[idx + 1].0
        } else {
            n
        };
        if start < end {
            out.push(&bitstream[start..end]);
        }
    }
    out
}

fn extract_sps_pps_prefix_android(bitstream: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    for nal in split_annex_b_nals_android(bitstream) {
        if !nal.is_empty() && matches!(nal[0] & 0x1F, 7 | 8) {
            out.extend_from_slice(&[0, 0, 0, 1]);
            out.extend_from_slice(nal);
        }
    }
    out
}

fn has_sps_pps_android(bitstream: &[u8]) -> bool {
    split_annex_b_nals_android(bitstream)
        .iter()
        .any(|nal| !nal.is_empty() && matches!(nal[0] & 0x1F, 7 | 8))
}

fn has_idr_android(bitstream: &[u8]) -> bool {
    split_annex_b_nals_android(bitstream)
        .iter()
        .any(|nal| !nal.is_empty() && (nal[0] & 0x1F) == 5)
}

fn has_slice_nal_android(bitstream: &[u8]) -> bool {
    split_annex_b_nals_android(bitstream)
        .iter()
        .any(|nal| !nal.is_empty() && matches!(nal[0] & 0x1F, 1..=5))
}

fn extract_sps_profile_idc_android(bitstream: &[u8]) -> Option<u8> {
    for nal in split_annex_b_nals_android(bitstream) {
        if nal.len() >= 2 && (nal[0] & 0x1F) == 7 {
            return Some(nal[1]);
        }
    }
    None
}

fn pick_h264_pt_for_writer(rtc: &mut Rtc, mid: Mid, preferred_profile_idc: Option<u8>) -> Option<Pt> {
    let writer = rtc.writer(mid)?;
    let mut best_pm1_exact: Option<Pt> = None;
    let mut best_pm1_cb: Option<Pt> = None;
    let mut best_pm1_any: Option<Pt> = None;
    let mut best_any: Option<Pt> = None;
    for p in writer.payload_params() {
        let spec = p.spec();
        if spec.codec != str0m::format::Codec::H264 {
            continue;
        }
        if best_any.is_none() {
            best_any = Some(p.pt());
        }
        if spec.format.packetization_mode == Some(1) {
            if best_pm1_any.is_none() {
                best_pm1_any = Some(p.pt());
            }
            if let Some(plid) = spec.format.profile_level_id {
                let prof = ((plid >> 16) & 0xFF) as u8;
                if let Some(want) = preferred_profile_idc {
                    if prof == want && best_pm1_exact.is_none() {
                        best_pm1_exact = Some(p.pt());
                    }
                }
                if plid == 0x42e01f && best_pm1_cb.is_none() {
                    best_pm1_cb = Some(p.pt());
                }
            }
        }
    }
    best_pm1_exact
        .or(best_pm1_cb)
        .or(best_pm1_any)
        .or(best_any)
}

pub const VIDEO_RING_CAPACITY: usize = 12;
pub const AUDIO_RING_CAPACITY: usize = 24;
pub const VIDEO_FLAG_KEYFRAME: u32 = 1 << 0;
pub const VIDEO_FLAG_CODEC_CONFIG: u32 = 1 << 1;
const KEYFRAME_COOLDOWN_MS: u64 = 600;
const STUN_MAGIC_COOKIE: u32 = 0x2112_A442;
const STUN_BINDING_REQUEST: u16 = 0x0001;
const STUN_BINDING_RESPONSE: u16 = 0x0101;
const STUN_ATTR_XOR_MAPPED_ADDRESS: u16 = 0x0020;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScreenClientConfig {
    #[serde(default)]
    pub backend_origin: String,
    pub auth_token: String,
    pub device_id: String,
    #[serde(default = "default_device_name")]
    pub device_name: String,
    pub host_device_id: String,
    #[serde(default)]
    pub host_device_name: String,
    #[serde(default = "default_mode")]
    pub mode: String,
    #[serde(default)]
    pub guest_ticket: Option<String>,
    #[serde(default)]
    pub pin_code: Option<String>,
    #[serde(default)]
    pub local_ips: Vec<String>,
}

fn default_device_name() -> String {
    "My-Server Android".to_string()
}

fn default_mode() -> String {
    "control".to_string()
}

impl ScreenClientConfig {
    fn permission_mode(&self) -> PermissionMode {
        if self.mode.eq_ignore_ascii_case("view_only") {
            PermissionMode::ViewOnly
        } else {
            PermissionMode::Control
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct ClientSessionSnapshot {
    pub active: bool,
    pub state: String,
    pub session_id: Option<String>,
    pub host_device_id: String,
    pub host_device_name: String,
    pub route_tier: RouteTier,
    pub fps: f32,
    pub net_rtt_ms: f32,
    pub jitter_ms: f32,
    pub packet_loss_pct: f32,
    pub capture_ms: f32,
    pub encode_ms: f32,
    pub bitrate_kbps: u32,
    pub dropped_frames: u64,
    pub active_codec: String,
    pub active_gpu: String,
    pub monitors: Vec<MonitorInfo>,
    pub last_error: Option<String>,
    pub updated_at_ms: u64,
}

impl Default for ClientSessionSnapshot {
    fn default() -> Self {
        Self {
            active: false,
            state: "idle".to_string(),
            session_id: None,
            host_device_id: String::new(),
            host_device_name: String::new(),
            route_tier: RouteTier::Unknown,
            fps: 0.0,
            net_rtt_ms: 0.0,
            jitter_ms: 0.0,
            packet_loss_pct: 0.0,
            capture_ms: 0.0,
            encode_ms: 0.0,
            bitrate_kbps: 0,
            dropped_frames: 0,
            active_codec: "H.264".to_string(),
            active_gpu: String::new(),
            monitors: Vec::new(),
            last_error: None,
            updated_at_ms: now_unix_ms(),
        }
    }
}

#[derive(Debug)]
pub struct MediaRingBuffer {
    capacity: usize,
    is_video: bool,
    inner: Mutex<RingInner>,
}

#[derive(Debug)]
struct RingInner {
    queue: VecDeque<Vec<u8>>,
    dropped: u64,
    needs_keyframe: bool,
    awaiting_idr: bool,
}

impl MediaRingBuffer {
    pub fn new(capacity: usize, is_video: bool) -> Self {
        Self {
            capacity: capacity.max(2),
            is_video,
            inner: Mutex::new(RingInner {
                queue: VecDeque::with_capacity(capacity.max(2)),
                dropped: 0,
                needs_keyframe: false,
                awaiting_idr: false,
            }),
        }
    }

    pub fn push(&self, chunk: Vec<u8>) {
        if let Ok(mut guard) = self.inner.lock() {
            while guard.queue.len() >= self.capacity {
                guard.queue.pop_front();
                guard.dropped = guard.dropped.saturating_add(1);
                if self.is_video {
                    guard.needs_keyframe = true;
                }
            }
            guard.queue.push_back(chunk);
        }
    }

    /// GOP-safe video enqueue: never evicts a single mid-GOP P-frame and gates corrupt/orphan
    /// P-frames until a fresh IDR arrives. Returns `true` when the caller should request a PLI.
    pub fn push_video_frame(
        &self,
        chunk: Vec<u8>,
        is_keyframe: bool,
        is_config: bool,
        contiguous: bool,
    ) -> bool {
        let Ok(mut guard) = self.inner.lock() else {
            return false;
        };
        if is_keyframe {
            if is_config {
                let stale = guard.queue.len() as u64;
                guard.queue.clear();
                guard.dropped = guard.dropped.saturating_add(stale);
            } else {
                let before = guard.queue.len();
                guard.queue.retain(|c| {
                    c.len() >= 12
                        && (u32::from_be_bytes([c[8], c[9], c[10], c[11]])
                            & VIDEO_FLAG_CODEC_CONFIG)
                            != 0
                });
                while guard.queue.len() > 2 {
                    guard.queue.pop_front();
                }
                let evicted = before.saturating_sub(guard.queue.len()) as u64;
                guard.dropped = guard.dropped.saturating_add(evicted);
            }
            guard.awaiting_idr = false;
            guard.needs_keyframe = false;
            guard.queue.push_back(chunk);
            return false;
        }
        if is_config {
            if guard.queue.len() >= self.capacity {
                let evicted = guard.queue.len() as u64;
                guard.queue.clear();
                guard.dropped = guard.dropped.saturating_add(evicted);
                guard.awaiting_idr = true;
                guard.needs_keyframe = true;
            }
            guard.queue.push_back(chunk);
            return guard.awaiting_idr;
        }
        if !contiguous {
            guard.awaiting_idr = true;
            guard.needs_keyframe = true;
            guard.dropped = guard.dropped.saturating_add(1);
            return true;
        }
        if guard.awaiting_idr {
            guard.dropped = guard.dropped.saturating_add(1);
            return true;
        }
        if guard.queue.len() >= self.capacity {
            let evicted = guard.queue.len() as u64;
            guard.queue.clear();
            guard.dropped = guard.dropped.saturating_add(evicted + 1);
            guard.awaiting_idr = true;
            guard.needs_keyframe = true;
            return true;
        }
        guard.queue.push_back(chunk);
        false
    }

    pub fn pop(&self) -> Option<Vec<u8>> {
        self.inner.lock().ok().and_then(|mut g| g.queue.pop_front())
    }

    pub fn clear(&self) {
        if let Ok(mut guard) = self.inner.lock() {
            guard.queue.clear();
            guard.needs_keyframe = false;
            guard.awaiting_idr = false;
        }
    }

    pub fn dropped_count(&self) -> u64 {
        self.inner.lock().map(|g| g.dropped).unwrap_or(0)
    }

    pub fn take_needs_keyframe(&self) -> bool {
        if let Ok(mut guard) = self.inner.lock() {
            let val = guard.needs_keyframe;
            guard.needs_keyframe = false;
            val
        } else {
            false
        }
    }

    #[cfg(test)]
    pub fn len(&self) -> usize {
        self.inner.lock().map(|g| g.queue.len()).unwrap_or(0)
    }
}

/// Packs a video frame for JNI transfer: `[8B pts_us BE][4B flags BE][payload...]`.
pub fn pack_video_chunk(pts_us: u64, flags: u32, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(12 + payload.len());
    out.extend_from_slice(&pts_us.to_be_bytes());
    out.extend_from_slice(&flags.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

/// Packs an audio packet for JNI transfer: `[8B pts_us BE][payload...]`.
pub fn pack_audio_chunk(pts_us: u64, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + payload.len());
    out.extend_from_slice(&pts_us.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

/// Scans Annex-B H.264 start codes (`00 00 01` / `00 00 00 01`) to detect SPS/PPS and IDR NALs.
pub fn inspect_h264_nal_flags(data: &[u8]) -> u32 {
    let mut flags = 0u32;
    let len = data.len();
    let mut i = 0usize;
    while i + 3 < len {
        let start_len = if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            3usize
        } else if i + 4 < len
            && data[i] == 0
            && data[i + 1] == 0
            && data[i + 2] == 0
            && data[i + 3] == 1
        {
            4usize
        } else {
            i += 1;
            continue;
        };

        let nal_pos = i + start_len;
        if nal_pos < len {
            let nal_type = data[nal_pos] & 0x1F;
            if nal_type == 5 {
                flags |= VIDEO_FLAG_KEYFRAME;
            } else if nal_type == 7 || nal_type == 8 {
                flags |= VIDEO_FLAG_CODEC_CONFIG;
            }
        }
        i = nal_pos + 1;
    }
    flags
}

enum ClientCmd {
    SendInput(Vec<u8>),
    ReleaseAll,
    SelectMonitor(String),
    RequestKeyframe,
    NetworkChanged {
        local_ips: Vec<String>,
        reason: String,
    },
    Stop,
}

struct SessionHandle {
    cmd_tx: mpsc::UnboundedSender<ClientCmd>,
    video_ring: Arc<MediaRingBuffer>,
    audio_ring: Arc<MediaRingBuffer>,
    state: Arc<Mutex<ClientSessionSnapshot>>,
}

struct ScreenStreamRuntime {
    servers: Mutex<Option<Arc<RwLock<ServerStore>>>>,
    route_cache: Mutex<Option<Arc<RwLock<HashMap<String, CachedRoute>>>>>,
    active_session: Mutex<Option<SessionHandle>>,
    active_hosts: Mutex<HashMap<String, HostHandle>>,
    audio_focus_stream: Mutex<Option<String>>,
    last_audio_demand: AtomicBool,
    host_signal_queue: Mutex<VecDeque<String>>,
    tokio_rt: Mutex<Option<tokio::runtime::Runtime>>,
}

static RUNTIME: OnceLock<ScreenStreamRuntime> = OnceLock::new();

fn runtime() -> &'static ScreenStreamRuntime {
    RUNTIME.get_or_init(|| ScreenStreamRuntime {
        servers: Mutex::new(None),
        route_cache: Mutex::new(None),
        active_session: Mutex::new(None),
        active_hosts: Mutex::new(HashMap::new()),
        audio_focus_stream: Mutex::new(None),
        last_audio_demand: AtomicBool::new(false),
        host_signal_queue: Mutex::new(VecDeque::with_capacity(64)),
        tokio_rt: Mutex::new(None),
    })
}

pub fn init_runtime(
    servers: Arc<RwLock<ServerStore>>,
    route_cache: Arc<RwLock<HashMap<String, CachedRoute>>>,
) {
    ensure_crypto_providers();
    let rt = runtime();
    if let Ok(mut g) = rt.servers.lock() {
        *g = Some(servers);
    }
    if let Ok(mut g) = rt.route_cache.lock() {
        *g = Some(route_cache);
    }
}

fn spawn_client_task(fut: impl std::future::Future<Output = ()> + Send + 'static) {
    let rt = runtime();
    let mut rt_guard = match rt.tokio_rt.lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    if rt_guard.is_none() {
        let built = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("myserver-screen-rtc")
            .build();
        if let Ok(r) = built {
            *rt_guard = Some(r);
        }
    }
    if let Some(handle) = rt_guard.as_ref() {
        handle.spawn(fut);
    }
}

pub fn start_client(cfg: ScreenClientConfig) -> Result<(), String> {
    if cfg.auth_token.trim().is_empty() {
        return Err("Missing auth token for screen stream.".to_string());
    }
    if cfg.host_device_id.trim().is_empty() {
        return Err("Missing host_device_id for screen stream.".to_string());
    }
    stop_client();

    let video_ring = Arc::new(MediaRingBuffer::new(VIDEO_RING_CAPACITY, true));
    let audio_ring = Arc::new(MediaRingBuffer::new(AUDIO_RING_CAPACITY, false));
    let mut initial = ClientSessionSnapshot::default();
    initial.active = true;
    initial.state = "connecting".to_string();
    initial.host_device_id = cfg.host_device_id.clone();
    initial.host_device_name = if cfg.host_device_name.trim().is_empty() {
        cfg.host_device_id.clone()
    } else {
        cfg.host_device_name.clone()
    };
    let state = Arc::new(Mutex::new(initial));
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<ClientCmd>();

    let handle = SessionHandle {
        cmd_tx,
        video_ring: Arc::clone(&video_ring),
        audio_ring: Arc::clone(&audio_ring),
        state: Arc::clone(&state),
    };

    if let Ok(mut g) = runtime().active_session.lock() {
        *g = Some(handle);
    }

    let video_clone = Arc::clone(&video_ring);
    let audio_clone = Arc::clone(&audio_ring);
    let state_clone = Arc::clone(&state);
    spawn_client_task(async move {
        let caught = AssertUnwindSafe(run_client_loop(
            cfg,
            cmd_rx,
            video_clone,
            audio_clone,
            Arc::clone(&state_clone),
        ))
        .catch_unwind()
        .await;
        let res = match caught {
            Ok(inner) => inner,
            Err(panic_payload) => {
                let msg = if let Some(s) = panic_payload.downcast_ref::<&str>() {
                    (*s).to_string()
                } else if let Some(s) = panic_payload.downcast_ref::<String>() {
                    s.clone()
                } else {
                    "Unexpected panic in screen client".to_string()
                };
                Err(format!("client panic: {msg}"))
            }
        };
        if let Ok(mut s) = state_clone.lock() {
            s.active = false;
            if let Err(err) = res {
                if s.last_error.is_none() {
                    s.last_error = Some(err);
                }
                s.state = "error".to_string();
            } else if s.state != "error" && s.state != "revoked" && s.state != "declined" {
                s.state = "idle".to_string();
            }
            s.updated_at_ms = now_unix_ms();
        }
    });

    Ok(())
}

pub fn stop_client() {
    let prev = runtime().active_session.lock().ok().and_then(|mut g| g.take());
    if let Some(handle) = prev {
        let _ = handle.cmd_tx.send(ClientCmd::ReleaseAll);
        let _ = handle.cmd_tx.send(ClientCmd::Stop);
        handle.video_ring.clear();
        handle.audio_ring.clear();
        if let Ok(mut s) = handle.state.lock() {
            s.active = false;
            s.state = "idle".to_string();
            s.updated_at_ms = now_unix_ms();
        }
    }
}

pub fn notify_network_changed(local_ips: Vec<String>, reason: String) -> bool {
    let rt = runtime();
    let mut client_ok = false;
    if let Ok(guard) = rt.active_session.lock() {
        if let Some(handle) = guard.as_ref() {
            client_ok = handle
                .cmd_tx
                .send(ClientCmd::NetworkChanged {
                    local_ips: local_ips.clone(),
                    reason,
                })
                .is_ok();
        }
    }
    let mut host_ok = false;
    if let Ok(guard) = rt.active_hosts.lock() {
        for handle in guard.values() {
            if handle
                .cmd_tx
                .send(HostCmd::NetworkChanged {
                    local_ips: local_ips.clone(),
                })
                .is_ok()
            {
                host_ok = true;
            }
        }
    }
    client_ok || host_ok
}

pub fn send_input_packet(bytes: Vec<u8>) -> bool {
    let rt = runtime();
    let guard = match rt.active_session.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    if let Some(handle) = guard.as_ref() {
        handle.cmd_tx.send(ClientCmd::SendInput(bytes)).is_ok()
    } else {
        false
    }
}

pub fn release_all_inputs() -> bool {
    let rt = runtime();
    let guard = match rt.active_session.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    if let Some(handle) = guard.as_ref() {
        handle.cmd_tx.send(ClientCmd::ReleaseAll).is_ok()
    } else {
        false
    }
}

pub fn select_monitor(monitor_id: String) -> bool {
    let rt = runtime();
    let guard = match rt.active_session.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    if let Some(handle) = guard.as_ref() {
        handle
            .cmd_tx
            .send(ClientCmd::SelectMonitor(monitor_id))
            .is_ok()
    } else {
        false
    }
}

pub fn request_keyframe() -> bool {
    let rt = runtime();
    let guard = match rt.active_session.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    if let Some(handle) = guard.as_ref() {
        handle.cmd_tx.send(ClientCmd::RequestKeyframe).is_ok()
    } else {
        false
    }
}

pub fn poll_video_frame() -> Option<Vec<u8>> {
    let rt = runtime();
    let ring = rt
        .active_session
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|h| Arc::clone(&h.video_ring)))?;
    ring.pop()
}

pub fn poll_audio_packet() -> Option<Vec<u8>> {
    let rt = runtime();
    let ring = rt
        .active_session
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|h| Arc::clone(&h.audio_ring)))?;
    ring.pop()
}

pub fn get_state_snapshot() -> ClientSessionSnapshot {
    let rt = runtime();
    let guard = match rt.active_session.lock() {
        Ok(g) => g,
        Err(_) => return ClientSessionSnapshot::default(),
    };
    if let Some(handle) = guard.as_ref() {
        if let Ok(mut s) = handle.state.lock() {
            s.dropped_frames = handle.video_ring.dropped_count();
            return s.clone();
        }
    }
    ClientSessionSnapshot::default()
}

pub fn get_state_json() -> String {
    serde_json::to_string(&get_state_snapshot()).unwrap_or_else(|_| "{}".to_string())
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn is_loopback_origin(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return true;
    }
    if let Ok(url) = Url::parse(trimmed) {
        if let Some(host) = url.host_str() {
            let lower = host.to_ascii_lowercase();
            return lower == "127.0.0.1" || lower == "localhost" || lower == "::1" || lower == "[::1]";
        }
    }
    false
}

/// Resolves the active real LAN/WAN server base URL (bypassing Android's 127.0.0.1 WebView proxy).
pub async fn resolve_signaling_base_url(configured_origin: &str) -> String {
    let trimmed = configured_origin.trim().trim_end_matches('/');
    if !is_loopback_origin(trimmed) {
        return trimmed.to_string();
    }

    let (servers_opt, cache_opt) = {
        let rt = runtime();
        let s = rt.servers.lock().ok().and_then(|g| g.clone());
        let c = rt.route_cache.lock().ok().and_then(|g| g.clone());
        (s, c)
    };

    if let Some(servers) = servers_opt {
        let active_opt = {
            let store = servers.read().await;
            store.get_active()
        };
        if let Some(profile) = active_opt {
            if let Some(ref cache_arc) = cache_opt {
                let cached = {
                    let cache = cache_arc.read().await;
                    cache.get(&profile.id).cloned()
                };
                if let Some(entry) = cached {
                    if !entry.base_url.trim().is_empty() {
                        return entry.base_url.trim_end_matches('/').to_string();
                    }
                }
            }
            if let Some(ref ab) = profile.active_base_url {
                if !ab.trim().is_empty() {
                    return ab.trim_end_matches('/').to_string();
                }
            }
            let resolved = resolve_server_route(&profile).await;
            if !resolved.active_base_url.trim().is_empty() {
                if let Some(ref cache_arc) = cache_opt {
                    let mut cache = cache_arc.write().await;
                    cache.insert(
                        resolved.server_id.clone(),
                        CachedRoute {
                            route_name: resolved.active_route.clone(),
                            base_url: resolved.active_base_url.clone(),
                            checked_at: Instant::now(),
                        },
                    );
                }
                return resolved.active_base_url.trim_end_matches('/').to_string();
            }
            return profile.base_url.trim_end_matches('/').to_string();
        }
    }

    trimmed.to_string()
}

pub fn http_to_ws_url(
    http_base: &str,
    token: &str,
    device_id: &str,
    device_name: &str,
) -> Result<String, String> {
    let trimmed = http_base.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return Err("Empty signaling base URL.".to_string());
    }
    let ws_base = if let Some(rest) = trimmed.strip_prefix("https://") {
        format!("wss://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
        format!("ws://{rest}")
    } else if trimmed.starts_with("wss://") || trimmed.starts_with("ws://") {
        trimmed.to_string()
    } else {
        format!("wss://{trimmed}")
    };

    let mut url = Url::parse(&format!("{ws_base}/api/v1/screen-stream/ws"))
        .map_err(|e| format!("Invalid signaling WS URL '{ws_base}': {e}"))?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("token", token);
        q.append_pair("device_id", device_id);
        q.append_pair("device_name", device_name);
        q.append_pair("platform", "android");
        q.append_pair("role", "client");
    }
    Ok(url.to_string())
}

fn is_rfc1918(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 10
        || (o[0] == 172 && (16..=31).contains(&o[1]))
        || (o[0] == 192 && o[1] == 168)
}

fn is_cgnat_or_zerotier(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (64..=127).contains(&o[1])
}

/// Classifies the active ICE route tier (strictly LAN / ZeroTier-STUN P2P / TURN Relay).
pub fn classify_route_tier(local: IpAddr, remote: IpAddr, is_relayed: bool) -> RouteTier {
    if is_relayed {
        return RouteTier::Relay;
    }
    match (local, remote) {
        (IpAddr::V4(l), IpAddr::V4(r)) => {
            if is_cgnat_or_zerotier(l) || is_cgnat_or_zerotier(r) {
                return RouteTier::P2p;
            }
            if is_rfc1918(l) && is_rfc1918(r) {
                let lo = l.octets();
                let ro = r.octets();
                if lo[0] == ro[0] && lo[1] == ro[1] && lo[2] == ro[2] {
                    return RouteTier::Lan;
                }
                return RouteTier::P2p;
            }
            RouteTier::P2p
        }
        (IpAddr::V6(l), IpAddr::V6(r)) => {
            if l.is_unique_local() && r.is_unique_local() {
                RouteTier::Lan
            } else {
                RouteTier::P2p
            }
        }
        _ => RouteTier::P2p,
    }
}

pub fn build_stun_binding_request(tx_id: [u8; 12]) -> [u8; 20] {
    let mut pkt = [0u8; 20];
    pkt[0..2].copy_from_slice(&STUN_BINDING_REQUEST.to_be_bytes());
    pkt[2..4].copy_from_slice(&0u16.to_be_bytes());
    pkt[4..8].copy_from_slice(&STUN_MAGIC_COOKIE.to_be_bytes());
    pkt[8..20].copy_from_slice(&tx_id);
    pkt
}

pub fn parse_stun_xor_mapped_addr(packet: &[u8], expected_tx_id: &[u8; 12]) -> Option<SocketAddr> {
    if packet.len() < 20 {
        return None;
    }
    let msg_type = u16::from_be_bytes([packet[0], packet[1]]);
    let msg_len = u16::from_be_bytes([packet[2], packet[3]]) as usize;
    let cookie = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
    if msg_type != STUN_BINDING_RESPONSE || cookie != STUN_MAGIC_COOKIE {
        return None;
    }
    if &packet[8..20] != expected_tx_id {
        return None;
    }
    let end = (20 + msg_len).min(packet.len());
    let mut pos = 20usize;
    while pos + 4 <= end {
        let attr_type = u16::from_be_bytes([packet[pos], packet[pos + 1]]);
        let attr_len = u16::from_be_bytes([packet[pos + 2], packet[pos + 3]]) as usize;
        pos += 4;
        if pos + attr_len > end {
            break;
        }
        if attr_type == STUN_ATTR_XOR_MAPPED_ADDRESS && attr_len >= 8 {
            let family = packet[pos + 1];
            let xport = u16::from_be_bytes([packet[pos + 2], packet[pos + 3]]);
            let port = xport ^ ((STUN_MAGIC_COOKIE >> 16) as u16);
            if family == 0x01 {
                let xip = u32::from_be_bytes([
                    packet[pos + 4],
                    packet[pos + 5],
                    packet[pos + 6],
                    packet[pos + 7],
                ]);
                let ip = Ipv4Addr::from(xip ^ STUN_MAGIC_COOKIE);
                return Some(SocketAddr::new(IpAddr::V4(ip), port));
            }
        }
        pos += (attr_len + 3) & !3;
    }
    None
}

fn probe_udp_ipv4(target: &str) -> Option<Ipv4Addr> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    let _ = sock.connect(target);
    match sock.local_addr().ok()?.ip() {
        IpAddr::V4(v4) if !v4.is_loopback() && !v4.is_link_local() && !v4.is_unspecified() => {
            Some(v4)
        }
        _ => None,
    }
}

fn collect_candidate_ipv4s(extra_ips: &[String]) -> Vec<Ipv4Addr> {
    let mut out = Vec::new();
    for raw in extra_ips {
        if let Ok(ip) = raw.trim().parse::<Ipv4Addr>() {
            if !ip.is_loopback() && !ip.is_link_local() && !ip.is_unspecified() && !out.contains(&ip)
            {
                out.push(ip);
            }
        }
    }
    for target in ["8.8.8.8:53", "100.64.0.1:53", "192.168.1.1:53"] {
        if let Some(ip) = probe_udp_ipv4(target) {
            if !out.contains(&ip) {
                out.push(ip);
            }
        }
    }
    if out.is_empty() {
        out.push(Ipv4Addr::LOCALHOST);
    }
    out
}

async fn fetch_ice_servers(http_base_url: &str, token: &str) -> Vec<IceServerEntry> {
    let url = format!(
        "{}/api/v1/screen-stream/ice-config",
        http_base_url.trim_end_matches('/')
    );
    let mut builder = reqwest::Client::builder().timeout(Duration::from_secs(5));
    if is_private_or_local_url(http_base_url) {
        builder = builder.danger_accept_invalid_certs(true);
    }
    let Ok(client) = builder.build() else {
        return Vec::new();
    };
    let Ok(resp) = client.get(&url).bearer_auth(token).send().await else {
        return Vec::new();
    };
    if !resp.status().is_success() {
        return Vec::new();
    }
    #[derive(Deserialize)]
    struct IceResp {
        #[serde(default)]
        ice_servers: Vec<IceServerEntry>,
    }
    resp.json::<IceResp>()
        .await
        .map(|r| r.ice_servers)
        .unwrap_or_default()
}

async fn discover_stun_reflexive_addr(
    udp: &TokioUdpSocket,
    ice_servers: &[IceServerEntry],
) -> Option<SocketAddr> {
    for entry in ice_servers {
        for raw_url in &entry.urls {
            let trimmed = raw_url.trim();
            let host_port = match trimmed.strip_prefix("stun:") {
                Some(hp) => hp,
                None => continue,
            };
            let target_str = if host_port.contains(':') {
                host_port.to_string()
            } else {
                format!("{host_port}:3478")
            };
            let Ok(Ok(mut addrs)) =
                tokio::time::timeout(Duration::from_millis(1200), tokio::net::lookup_host(&target_str))
                    .await
            else {
                continue;
            };
            let stun_addr = match addrs.find(|a| a.is_ipv4()) {
                Some(a) => a,
                None => continue,
            };
            let mut tx_id = [0u8; 12];
            rand::rngs::OsRng.fill_bytes(&mut tx_id);
            let req = build_stun_binding_request(tx_id);
            if udp.send_to(&req, stun_addr).await.is_err() {
                continue;
            }
            let mut buf = [0u8; 256];
            if let Ok(Ok((n, _src))) =
                tokio::time::timeout(Duration::from_millis(800), udp.recv_from(&mut buf)).await
            {
                if let Some(mapped) = parse_stun_xor_mapped_addr(&buf[..n], &tx_id) {
                    return Some(mapped);
                }
            }
        }
    }
    None
}

struct ActiveClientRtc {
    rtc: Rtc,
    udp: TokioUdpSocket,
    local_candidate_addrs: Vec<SocketAddr>,
    pending_offer: Option<SdpPendingOffer>,
    video_mid: Mid,
    audio_mid: Mid,
    input_cid: ChannelId,
    telemetry_cid: ChannelId,
    input_open: bool,
    connected: bool,
    pending_pli: bool,
    last_keyframe_req_ms: u64,
    last_route_tier: RouteTier,
    next_deadline: Instant,
    started_at: Instant,
    seq: u32,
}

impl ActiveClientRtc {
    async fn create(
        local_ips: &[String],
        ice_servers: &[IceServerEntry],
    ) -> Result<(Self, String), String> {
        let udp = TokioUdpSocket::bind("0.0.0.0:0")
            .await
            .map_err(|e| format!("Failed to bind UDP socket: {e}"))?;
        let local_port = udp
            .local_addr()
            .map_err(|e| format!("Failed to inspect UDP local_addr: {e}"))?
            .port();

        let now = Instant::now();
        ensure_crypto_providers();
        let mut rtc = Rtc::builder()
            .set_stats_interval(Some(Duration::from_secs(1)))
            .build();

        let mut local_candidate_addrs: Vec<SocketAddr> = Vec::new();
        let discovered = collect_candidate_ipv4s(local_ips);
        for ip in &discovered {
            let addr = SocketAddr::new(IpAddr::V4(*ip), local_port);
            if let Ok(cand) = Candidate::host(addr, "udp") {
                rtc.add_local_candidate(cand);
                local_candidate_addrs.push(addr);
            }
        }

        if let Some(mapped) = discover_stun_reflexive_addr(&udp, ice_servers).await {
            let base_ip = discovered.first().copied().unwrap_or(Ipv4Addr::UNSPECIFIED);
            let base = SocketAddr::new(IpAddr::V4(base_ip), local_port);
            if let Ok(srflx) = Candidate::server_reflexive(mapped, base, "udp") {
                rtc.add_local_candidate(srflx);
            }
        }

        let mut change = rtc.sdp_api();
        let video_mid = change.add_media(MediaKind::Video, Direction::RecvOnly, None, None, None);
        let audio_mid = change.add_media(MediaKind::Audio, Direction::RecvOnly, None, None, None);
        let input_cid = change.add_channel("input".into());
        let telemetry_cid = change.add_channel("telemetry".into());
        let (offer, pending) = change
            .apply()
            .ok_or_else(|| "str0m failed to generate initial SDP offer.".to_string())?;

        Ok((
            Self {
                rtc,
                udp,
                local_candidate_addrs,
                pending_offer: Some(pending),
                video_mid,
                audio_mid,
                input_cid,
                telemetry_cid,
                input_open: false,
                connected: false,
                pending_pli: false,
                last_keyframe_req_ms: 0,
                last_route_tier: RouteTier::Unknown,
                next_deadline: now,
                started_at: now,
                seq: 1,
            },
            offer.to_sdp_string(),
        ))
    }

    fn next_seq(&mut self) -> u32 {
        let s = self.seq;
        self.seq = self.seq.wrapping_add(1).max(1);
        s
    }

    async fn send_release_all(&mut self) {
        if !self.input_open {
            return;
        }
        let seq = self.next_seq();
        if let Ok(bytes) = InputPacket::new(seq, InputEvent::ReleaseAll).encode() {
            if let Some(mut ch) = self.rtc.channel(self.input_cid) {
                let _ = ch.write(true, &bytes);
            }
            let _ = self.drain_outputs_only_tx().await;
        }
    }

    async fn drain_outputs_only_tx(&mut self) -> Result<(), String> {
        if self.pending_offer.is_some() {
            return Ok(());
        }
        let _ = self.rtc.handle_input(Input::Timeout(Instant::now()));
        loop {
            match self.rtc.poll_output() {
                Ok(Output::Timeout(deadline)) => {
                    self.next_deadline = deadline;
                    break;
                }
                Ok(Output::Transmit(tx)) => {
                    let _ = self.udp.send_to(&tx.contents, tx.destination).await;
                }
                Ok(Output::Event(_)) => {}
                Err(e) => return Err(format!("str0m poll_output error: {e}")),
            }
        }
        Ok(())
    }

    fn feed_udp_packet(
        &mut self,
        pkt: &[u8],
        src: SocketAddr,
        now: Instant,
        state: &Arc<Mutex<ClientSessionSnapshot>>,
    ) {
        let dst = pick_matching_local_addr(&self.local_candidate_addrs, src.ip());
        let tier = classify_route_tier(dst.ip(), src.ip(), false);
        if tier != self.last_route_tier && tier != RouteTier::Unknown {
            self.last_route_tier = tier;
            if let Ok(mut s) = state.lock() {
                s.route_tier = tier;
            }
        }
        if let Ok(receive) = Receive::new(Protocol::Udp, src, dst, pkt) {
            let _ = self.rtc.handle_input(Input::Receive(now, receive));
        }
    }

    async fn drain_outputs(
        &mut self,
        video_ring: &Arc<MediaRingBuffer>,
        audio_ring: &Arc<MediaRingBuffer>,
        state: &Arc<Mutex<ClientSessionSnapshot>>,
    ) -> Result<(), String> {
        self.drain_outputs_inner(video_ring, audio_ring, state, false)
            .await
    }

    async fn drain_outputs_tick(
        &mut self,
        video_ring: &Arc<MediaRingBuffer>,
        audio_ring: &Arc<MediaRingBuffer>,
        state: &Arc<Mutex<ClientSessionSnapshot>>,
    ) -> Result<(), String> {
        self.drain_outputs_inner(video_ring, audio_ring, state, true)
            .await
    }

    async fn drain_outputs_inner(
        &mut self,
        video_ring: &Arc<MediaRingBuffer>,
        audio_ring: &Arc<MediaRingBuffer>,
        state: &Arc<Mutex<ClientSessionSnapshot>>,
        force_timeout: bool,
    ) -> Result<(), String> {
        if self.pending_offer.is_some() {
            return Ok(());
        }
        let now = Instant::now();
        if force_timeout || now >= self.next_deadline {
            let _ = self.rtc.handle_input(Input::Timeout(now));
        }
        loop {
            match self.rtc.poll_output() {
                Ok(Output::Timeout(deadline)) => {
                    self.next_deadline = deadline;
                    break;
                }
                Ok(Output::Transmit(tx)) => {
                    let _ = self.udp.send_to(&tx.contents, tx.destination).await;
                }
                Ok(Output::Event(ev)) => {
                    self.handle_event(ev, video_ring, audio_ring, state);
                }
                Err(e) => {
                    return Err(format!("str0m poll_output error: {e}"));
                }
            }
        }
        if self.pending_pli {
            self.pending_pli = false;
            if self.maybe_request_keyframe(KeyframeRequestKind::Pli, now_unix_ms(), false) {
                loop {
                    match self.rtc.poll_output() {
                        Ok(Output::Timeout(deadline)) => {
                            self.next_deadline = deadline;
                            break;
                        }
                        Ok(Output::Transmit(tx)) => {
                            let _ = self.udp.send_to(&tx.contents, tx.destination).await;
                        }
                        Ok(Output::Event(ev)) => {
                            self.handle_event(ev, video_ring, audio_ring, state);
                        }
                        Err(e) => {
                            return Err(format!("str0m poll_output error: {e}"));
                        }
                    }
                }
            }
        }
        Ok(())
    }

    fn handle_event(
        &mut self,
        event: Event,
        video_ring: &Arc<MediaRingBuffer>,
        audio_ring: &Arc<MediaRingBuffer>,
        state: &Arc<Mutex<ClientSessionSnapshot>>,
    ) {
        let now_ms = now_unix_ms();
        match event {
            Event::Connected => {
                self.connected = true;
                self.pending_pli = true;
                if let Ok(mut s) = state.lock() {
                    s.state = "streaming".to_string();
                    s.last_error = None;
                    s.updated_at_ms = now_ms;
                }
            }
            Event::IceConnectionStateChange(ice_state) => match ice_state {
                IceConnectionState::Connected | IceConnectionState::Completed => {
                    self.connected = true;
                    if let Ok(mut s) = state.lock() {
                        s.state = "streaming".to_string();
                        s.last_error = None;
                        s.updated_at_ms = now_ms;
                    }
                    self.pending_pli = true;
                }
                IceConnectionState::Disconnected => {
                    self.connected = false;
                    if let Ok(mut s) = state.lock() {
                        if s.state == "streaming" {
                            s.state = "recovering".to_string();
                        }
                        s.updated_at_ms = now_ms;
                    }
                }
                IceConnectionState::New | IceConnectionState::Checking => {}
            },
            Event::ChannelOpen(cid, label) => {
                if cid == self.input_cid || label.eq_ignore_ascii_case("input") {
                    self.input_cid = cid;
                    self.input_open = true;
                } else if cid == self.telemetry_cid
                    || label.eq_ignore_ascii_case("telemetry")
                    || label.eq_ignore_ascii_case("stats")
                {
                    self.telemetry_cid = cid;
                }
            }
            Event::ChannelClose(cid) => {
                if cid == self.input_cid {
                    self.input_open = false;
                }
            }
            Event::ChannelData(data) => {
                if data.id == self.telemetry_cid && !data.binary {
                    if let Ok(text) = std::str::from_utf8(&data.data) {
                        if let Ok(snap) = serde_json::from_str::<StreamStatsSnapshot>(text) {
                            if let Ok(mut s) = state.lock() {
                                s.capture_ms = snap.capture_ms;
                                s.encode_ms = snap.encode_ms;
                                s.bitrate_kbps = snap.bitrate_kbps;
                                s.active_codec = snap.active_codec;
                                s.active_gpu = snap.active_gpu;
                                if snap.fps > 0.0 {
                                    s.fps = snap.fps;
                                }
                                if snap.net_rtt_ms > 0.0 {
                                    s.net_rtt_ms = snap.net_rtt_ms;
                                }
                                s.jitter_ms = snap.jitter_ms;
                                s.packet_loss_pct = snap.packet_loss_pct;
                                if snap.route_tier != RouteTier::Unknown {
                                    s.route_tier = snap.route_tier;
                                }
                                s.updated_at_ms = now_ms;
                            }
                        }
                    }
                }
            }
            Event::MediaData(data) => {
                let pts_us = self.started_at.elapsed().as_micros() as u64;
                if data.mid == self.video_mid {
                    let flags = inspect_h264_nal_flags(&data.data);
                    let is_key = (flags & VIDEO_FLAG_KEYFRAME) != 0;
                    let is_config = (flags & VIDEO_FLAG_CODEC_CONFIG) != 0;
                    let packed = pack_video_chunk(pts_us, flags, &data.data);
                    if video_ring.push_video_frame(packed, is_key, is_config, data.contiguous) {
                        self.pending_pli = true;
                    }
                } else if data.mid == self.audio_mid {
                    let packed = pack_audio_chunk(pts_us, &data.data);
                    audio_ring.push(packed);
                }
            }
            Event::PeerStats(stats) => {
                if let Some(rtt) = stats.rtt {
                    if let Ok(mut s) = state.lock() {
                        s.net_rtt_ms = rtt.as_secs_f32() * 1000.0;
                        s.updated_at_ms = now_ms;
                    }
                }
            }
            Event::MediaIngressStats(ingress) => {
                if let Ok(mut s) = state.lock() {
                    if let Some(loss) = ingress.loss {
                        s.packet_loss_pct = (loss * 100.0).clamp(0.0, 100.0);
                    }
                    s.updated_at_ms = now_ms;
                }
            }
            _ => {}
        }
    }

    fn maybe_request_keyframe(&mut self, kind: KeyframeRequestKind, now_ms: u64, force: bool) -> bool {
        if !force && now_ms.saturating_sub(self.last_keyframe_req_ms) < KEYFRAME_COOLDOWN_MS {
            return false;
        }
        if let Some(mut writer) = self.rtc.writer(self.video_mid) {
            if writer.is_request_keyframe_possible(kind) {
                let ok = writer.request_keyframe(None, kind).is_ok();
                if ok {
                    self.last_keyframe_req_ms = now_ms;
                }
                return ok;
            }
        }
        false
    }
}

fn update_state_str(state: &Arc<Mutex<ClientSessionSnapshot>>, status: &str, err: Option<String>) {
    if let Ok(mut s) = state.lock() {
        s.state = status.to_string();
        if err.is_some() {
            s.last_error = err;
        }
        s.updated_at_ms = now_unix_ms();
    }
}

async fn send_offer_for_session(
    ws_write: &mut futures_util::stream::SplitSink<
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
        WsMessage,
    >,
    session_id: &str,
    local_ips: &[String],
    ice_servers: &[IceServerEntry],
    video_ring: &Arc<MediaRingBuffer>,
    audio_ring: &Arc<MediaRingBuffer>,
    state: &Arc<Mutex<ClientSessionSnapshot>>,
) -> Result<ActiveClientRtc, String> {
    let (rtc_sess, offer_sdp) = ActiveClientRtc::create(local_ips, ice_servers).await?;
    let msg = SignalingMessage::SdpOffer {
        session_id: session_id.to_string(),
        sdp: offer_sdp,
    };
    if let Ok(json) = msg.to_json() {
        ws_write
            .send(WsMessage::Text(json.into()))
            .await
            .map_err(|e| format!("Failed to send SDP offer: {e}"))?;
        if let Ok(mut s) = state.lock() {
            s.state = "offer_sent".to_string();
            s.updated_at_ms = now_unix_ms();
        }
    }
    Ok(rtc_sess)
}

async fn run_client_loop(
    cfg: ScreenClientConfig,
    mut cmd_rx: mpsc::UnboundedReceiver<ClientCmd>,
    video_ring: Arc<MediaRingBuffer>,
    audio_ring: Arc<MediaRingBuffer>,
    state: Arc<Mutex<ClientSessionSnapshot>>,
) -> Result<(), String> {
    let mut local_ips = cfg.local_ips.clone();
    let mut base_url = resolve_signaling_base_url(&cfg.backend_origin).await;
    let mut ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
    let ws_url = http_to_ws_url(&base_url, &cfg.auth_token, &cfg.device_id, &cfg.device_name)?;

    let ws_stream = connect_ws_tls_flexible(&ws_url).await?;
    let (mut ws_write, mut ws_read) = ws_stream.split();

    let hello = SignalingMessage::Hello {
        device_id: cfg.device_id.clone(),
        device_name: cfg.device_name.clone(),
        platform: PlatformKind::Android,
        target_kind: Some(TargetKind::AndroidHost),
        protocol_version: PROTOCOL_VERSION,
        host_ready: false,
        pubkey_b64: None,
        turbo_mode: None,
    };
    if let Ok(text) = hello.to_json() {
        let _ = ws_write.send(WsMessage::Text(text.into())).await;
        if let Ok(mut s) = state.lock() {
            s.state = "ws_connected".to_string();
            s.last_error = None;
            s.updated_at_ms = now_unix_ms();
        }
    }

    let req = SignalingMessage::SessionRequest {
        session_id: None,
        host_device_id: cfg.host_device_id.clone(),
        client_device_id: cfg.device_id.clone(),
        client_name: cfg.device_name.clone(),
        mode: cfg.permission_mode(),
        pin_code: cfg.pin_code.clone().filter(|s| !s.trim().is_empty()),
        guest_ticket: cfg.guest_ticket.clone().filter(|s| !s.trim().is_empty()),
        client_pubkey_b64: None,
    };
    if let Ok(text) = req.to_json() {
        let _ = ws_write.send(WsMessage::Text(text.into())).await;
    }

    let mut session_id: Option<String> = None;
    let mut active_rtc: Option<ActiveClientRtc> = None;
    let mut pending_ice: Vec<String> = Vec::new();
    let mut offer_sent = false;
    let mut udp_buf = vec![0u8; 2048];
    let mut tick = tokio::time::interval(Duration::from_millis(10));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        let now = Instant::now();
        tokio::select! {
            cmd_opt = cmd_rx.recv() => {
                let Some(cmd) = cmd_opt else {
                    break;
                };
                match cmd {
                    ClientCmd::Stop => {
                        if let Some(rtc) = active_rtc.as_mut() {
                            rtc.send_release_all().await;
                        }
                        if let Some(ref sid) = session_id {
                            let kick = SignalingMessage::SessionKick {
                                session_id: sid.clone(),
                                reason: Some("client_stopped".to_string()),
                            };
                            if let Ok(text) = kick.to_json() {
                                let _ = ws_write.send(WsMessage::Text(text.into())).await;
                            }
                        }
                        break;
                    }
                    ClientCmd::ReleaseAll => {
                        if let Some(rtc) = active_rtc.as_mut() {
                            rtc.send_release_all().await;
                        }
                    }
                    ClientCmd::SendInput(bytes) => {
                        if let Some(rtc) = active_rtc.as_mut() {
                            if rtc.input_open {
                                if let Some(mut ch) = rtc.rtc.channel(rtc.input_cid) {
                                    let _ = ch.write(true, &bytes);
                                }
                                let _ = rtc.drain_outputs(&video_ring, &audio_ring, &state).await;
                            }
                        }
                    }
                    ClientCmd::SelectMonitor(monitor_id) => {
                        if let Some(ref sid) = session_id {
                            let sel = SignalingMessage::MonitorSelect {
                                session_id: sid.clone(),
                                monitor_id,
                            };
                            if let Ok(text) = sel.to_json() {
                                let _ = ws_write.send(WsMessage::Text(text.into())).await;
                            }
                        }
                    }
                    ClientCmd::RequestKeyframe => {
                        if let Some(rtc) = active_rtc.as_mut() {
                            rtc.maybe_request_keyframe(KeyframeRequestKind::Pli, now_unix_ms(), true);
                            let _ = rtc.drain_outputs(&video_ring, &audio_ring, &state).await;
                        }
                    }
                    ClientCmd::NetworkChanged { local_ips: new_ips, reason } => {
                        if !new_ips.is_empty() {
                            local_ips = new_ips;
                        }
                        update_state_str(&state, "recovering", None);
                        if let Some(rtc) = active_rtc.as_mut() {
                            rtc.send_release_all().await;
                        }
                        base_url = resolve_signaling_base_url(&cfg.backend_origin).await;
                        ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
                        if let Some(ref sid) = session_id {
                            let restart = SignalingMessage::IceRestart {
                                session_id: sid.clone(),
                                reason: Some(reason.clone()),
                            };
                            if let Ok(text) = restart.to_json() {
                                if ws_write.send(WsMessage::Text(text.into())).await.is_err() {
                                    // Signaling WS dropped during Wi-Fi <-> 5G handover; reconnect cleanly.
                                    if let Ok(new_ws_url) = http_to_ws_url(
                                        &base_url,
                                        &cfg.auth_token,
                                        &cfg.device_id,
                                        &cfg.device_name,
                                    ) {
                                        if let Ok(new_stream) = connect_ws_tls_flexible(&new_ws_url).await {
                                            let (nw, nr) = new_stream.split();
                                            ws_write = nw;
                                            ws_read = nr;
                                            let _ = ws_write
                                                .send(WsMessage::Text(
                                                    hello.to_json().unwrap_or_default().into(),
                                                ))
                                                .await;
                                        }
                                    }
                                }
                            }
                            if let Ok(new_rtc) = send_offer_for_session(
                                &mut ws_write,
                                sid,
                                &local_ips,
                                &ice_servers,
                                &video_ring,
                                &audio_ring,
                                &state,
                            )
                            .await
                            {
                                active_rtc = Some(new_rtc);
                                offer_sent = true;
                            }
                        }
                    }
                }
            }

            ws_opt = ws_read.next() => {
                let Some(ws_res) = ws_opt else {
                    if let Some(rtc) = active_rtc.as_mut() {
                        rtc.send_release_all().await;
                    }
                    break;
                };
                let msg = match ws_res {
                    Ok(m) => m,
                    Err(e) => {
                        return Err(format!("Signaling WS error: {e}"));
                    }
                };
                if let WsMessage::Text(text) = msg {
                    let parsed_val: Value = match serde_json::from_str(&text) {
                        Ok(v) => v,
                        Err(_) => continue,
                    };
                    let msg_type = parsed_val
                        .get("type")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_ascii_lowercase();

                    match msg_type.as_str() {
                        "welcome" | "devices_update" | "pong" => continue,
                        "ping" => {
                            let pong = serde_json::json!({ "type": "pong", "ts": now_unix_ms() / 1000 });
                            let _ = ws_write.send(WsMessage::Text(pong.to_string().into())).await;
                            continue;
                        }
                        "session_ready" => {
                            let sid = parsed_val
                                .get("session_id")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .to_string();
                            if !sid.is_empty() {
                                session_id = Some(sid.clone());
                                if let Ok(mut s) = state.lock() {
                                    s.session_id = Some(sid.clone());
                                    s.state = "negotiating".to_string();
                                    s.updated_at_ms = now_unix_ms();
                                }
                                if !offer_sent {
                                    match send_offer_for_session(
                                        &mut ws_write,
                                        &sid,
                                        &local_ips,
                                        &ice_servers,
                                        &video_ring,
                                        &audio_ring,
                                        &state,
                                    )
                                    .await
                                    {
                                        Ok(mut rtc_sess) => {
                                            for cand_str in pending_ice.drain(..) {
                                                if let Ok(cand) = Candidate::from_sdp_string(&cand_str) {
                                                    rtc_sess.rtc.add_remote_candidate(cand);
                                                }
                                            }
                                            active_rtc = Some(rtc_sess);
                                            offer_sent = true;
                                        }
                                        Err(err) => {
                                            update_state_str(&state, "error", Some(err.clone()));
                                            return Err(err);
                                        }
                                    }
                                }
                            }
                            continue;
                        }
                        "host_confirm_pending" | "session_pending" => {
                            let sid = parsed_val
                                .get("session_id")
                                .and_then(|v| v.as_str())
                                .map(|s| s.to_string());
                            if let Some(ref id_val) = sid {
                                session_id = Some(id_val.clone());
                            }
                            if let Ok(mut s) = state.lock() {
                                if let Some(id_val) = sid {
                                    s.session_id = Some(id_val);
                                }
                                s.state = "waiting_host_confirm".to_string();
                                s.updated_at_ms = now_unix_ms();
                            }
                            continue;
                        }
                        _ => {}
                    }

                    if let Ok(sig) = SignalingMessage::from_json(&text) {
                        match sig {
                            SignalingMessage::HostDecision {
                                session_id: sid,
                                accepted,
                                reason,
                                ..
                            } => {
                                session_id = Some(sid.clone());
                                if !accepted {
                                    update_state_str(
                                        &state,
                                        "declined",
                                        Some(reason.unwrap_or_else(|| "host_declined".to_string())),
                                    );
                                    break;
                                }
                                if let Ok(mut s) = state.lock() {
                                    s.session_id = Some(sid.clone());
                                    s.state = "negotiating".to_string();
                                    s.updated_at_ms = now_unix_ms();
                                }
                                if !offer_sent {
                                    let mut rtc_sess = send_offer_for_session(
                                        &mut ws_write,
                                        &sid,
                                        &local_ips,
                                        &ice_servers,
                                        &video_ring,
                                        &audio_ring,
                                        &state,
                                    )
                                    .await?;
                                    for cand_str in pending_ice.drain(..) {
                                        if let Ok(cand) = Candidate::from_sdp_string(&cand_str) {
                                            rtc_sess.rtc.add_remote_candidate(cand);
                                        }
                                    }
                                    active_rtc = Some(rtc_sess);
                                    offer_sent = true;
                                }
                            }
                            SignalingMessage::SdpAnswer { session_id: sid, sdp } => {
                                if session_id.as_deref() == Some(sid.as_str()) || session_id.is_none() {
                                    if let Some(rtc) = active_rtc.as_mut() {
                                        if let Some(pending) = rtc.pending_offer.take() {
                                            match SdpAnswer::from_sdp_string(&sdp) {
                                                Ok(answer) => {
                                                    match rtc.rtc.sdp_api().accept_answer(pending, answer) {
                                                        Ok(_) => {
                                                            if let Ok(mut s) = state.lock() {
                                                                s.state = "ice_checking".to_string();
                                                                s.last_error = None;
                                                                s.updated_at_ms = now_unix_ms();
                                                            }
                                                            let _ = rtc
                                                                .drain_outputs(&video_ring, &audio_ring, &state)
                                                                .await;
                                                        }
                                                        Err(e) => {
                                                            update_state_str(
                                                                &state,
                                                                "error",
                                                                Some(format!("accept_answer failed: {e}")),
                                                            );
                                                        }
                                                    }
                                                }
                                                Err(e) => {
                                                    update_state_str(
                                                        &state,
                                                        "error",
                                                        Some(format!("invalid SDP answer: {e}")),
                                                    );
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            SignalingMessage::IceCandidate { candidate, .. } => {
                                if let Some(rtc) = active_rtc.as_mut() {
                                    if let Ok(cand) = Candidate::from_sdp_string(&candidate) {
                                        rtc.rtc.add_remote_candidate(cand);
                                        let _ = rtc
                                            .drain_outputs(&video_ring, &audio_ring, &state)
                                            .await;
                                    }
                                } else {
                                    pending_ice.push(candidate);
                                }
                            }
                            SignalingMessage::MonitorList { monitors, .. } => {
                                if let Ok(mut s) = state.lock() {
                                    s.monitors = monitors;
                                    s.updated_at_ms = now_unix_ms();
                                }
                            }
                            SignalingMessage::SessionKick { reason, .. } => {
                                if let Some(rtc) = active_rtc.as_mut() {
                                    rtc.send_release_all().await;
                                }
                                update_state_str(
                                    &state,
                                    "revoked",
                                    Some(reason.unwrap_or_else(|| "session_kicked".to_string())),
                                );
                                break;
                            }
                            SignalingMessage::SessionRevoked { reason, .. } => {
                                if let Some(rtc) = active_rtc.as_mut() {
                                    rtc.send_release_all().await;
                                }
                                update_state_str(&state, "revoked", Some(reason));
                                break;
                            }
                            SignalingMessage::Error { code, message, .. } => {
                                update_state_str(&state, "error", Some(format!("{code}: {message}")));
                            }
                            _ => {}
                        }
                    }
                } else if matches!(msg, WsMessage::Close(_)) {
                    break;
                }
            }

            _ = tick.tick(), if active_rtc.is_some() => {
                if let Some(rtc) = active_rtc.as_mut() {
                    let _ = rtc.drain_outputs_tick(&video_ring, &audio_ring, &state).await;
                }
            }

            udp_res = async {
                match active_rtc.as_ref() {
                    Some(rtc) => rtc.udp.recv_from(&mut udp_buf).await,
                    None => std::future::pending().await,
                }
            } => {
                if let (Ok((n, src)), Some(rtc)) = (udp_res, active_rtc.as_mut()) {
                    let rx_now = Instant::now();
                    rtc.feed_udp_packet(&udp_buf[..n], src, rx_now, &state);
                    for _ in 0..31 {
                        match rtc.udp.try_recv_from(&mut udp_buf) {
                            Ok((more_n, more_src)) => {
                                rtc.feed_udp_packet(&udp_buf[..more_n], more_src, rx_now, &state);
                            }
                            Err(_) => break,
                        }
                    }
                    let _ = rtc.drain_outputs(&video_ring, &audio_ring, &state).await;
                }
            }
        }
    }

    if let Some(mut rtc) = active_rtc.take() {
        rtc.send_release_all().await;
    }
    Ok(())
}

// =====================================================================
// Android JNI Bridge (`com.algithaproject.myserver.android.ScreenStreamNativeBridge`)
// =====================================================================
#[cfg(target_os = "android")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JByteArray, JClass, JString};
    use jni::sys::{jboolean, jbyteArray, jstring, JNI_FALSE, JNI_TRUE};
    use jni::JNIEnv;

    fn read_jstring(env: &mut JNIEnv, input: &JString) -> String {
        env.get_string(input)
            .map(|s| s.into())
            .unwrap_or_default()
    }

    fn make_jstring(env: &JNIEnv, value: &str) -> jstring {
        env.new_string(value)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    fn make_jbyte_array(env: &JNIEnv, bytes: &[u8]) -> jbyteArray {
        env.byte_array_from_slice(bytes)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeStartClient(
        mut env: JNIEnv,
        _class: JClass,
        config_json: JString,
    ) -> jboolean {
        let raw = read_jstring(&mut env, &config_json);
        let parsed: ScreenClientConfig = match serde_json::from_str(&raw) {
            Ok(c) => c,
            Err(_) => return JNI_FALSE,
        };
        if start_client(parsed).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeStopClient(
        _env: JNIEnv,
        _class: JClass,
    ) {
        stop_client();
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeNotifyNetworkChanged(
        mut env: JNIEnv,
        _class: JClass,
        local_ips_json: JString,
    ) -> jboolean {
        let raw = read_jstring(&mut env, &local_ips_json);
        let ips: Vec<String> = serde_json::from_str(&raw).unwrap_or_default();
        if notify_network_changed(ips, "network_handover".to_string()) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeSendInputPacket(
        env: JNIEnv,
        _class: JClass,
        packet: JByteArray,
    ) -> jboolean {
        let bytes = match env.convert_byte_array(packet) {
            Ok(b) => b,
            Err(_) => return JNI_FALSE,
        };
        if send_input_packet(bytes) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeReleaseAllInputs(
        _env: JNIEnv,
        _class: JClass,
    ) {
        let _ = release_all_inputs();
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeSelectMonitor(
        mut env: JNIEnv,
        _class: JClass,
        monitor_id: JString,
    ) -> jboolean {
        let id = read_jstring(&mut env, &monitor_id);
        if select_monitor(id) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeRequestKeyframe(
        _env: JNIEnv,
        _class: JClass,
    ) {
        let _ = request_keyframe();
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativePollVideoFrame(
        env: JNIEnv,
        _class: JClass,
    ) -> jbyteArray {
        match poll_video_frame() {
            Some(bytes) => make_jbyte_array(&env, &bytes),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativePollAudioPacket(
        env: JNIEnv,
        _class: JClass,
    ) -> jbyteArray {
        match poll_audio_packet() {
            Some(bytes) => make_jbyte_array(&env, &bytes),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_nativeGetStateJson(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let json = get_state_json();
        make_jstring(&env, &json)
    }

    // ---- Android Host Mode (`ScreenStreamHostBridge`) ----
    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativeStartHost(
        mut env: JNIEnv,
        _class: JClass,
        config_json: JString,
    ) -> jboolean {
        let raw = read_jstring(&mut env, &config_json);
        let parsed: ScreenHostConfig = match serde_json::from_str(&raw) {
            Ok(c) => c,
            Err(_) => return JNI_FALSE,
        };
        if start_host(parsed).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativeStopHost(
        _env: JNIEnv,
        _class: JClass,
    ) {
        stop_host();
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativeDecideHostSession(
        mut env: JNIEnv,
        _class: JClass,
        session_id: JString,
        accepted: jboolean,
        reason: JString,
    ) -> jboolean {
        let sid = read_jstring(&mut env, &session_id);
        let rsn = read_jstring(&mut env, &reason);
        if decide_host_session(sid, accepted == JNI_TRUE, rsn) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativeSetHostPrivacyPaused(
        _env: JNIEnv,
        _class: JClass,
        paused: jboolean,
    ) {
        set_host_privacy_paused(paused == JNI_TRUE);
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativePushHostVideoFrame(
        env: JNIEnv,
        _class: JClass,
        data: JByteArray,
        is_keyframe: jboolean,
    ) {
        if let Ok(bytes) = env.convert_byte_array(data) {
            push_host_video_frame(bytes, is_keyframe == JNI_TRUE);
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativePushHostAudioPacket(
        env: JNIEnv,
        _class: JClass,
        data: JByteArray,
    ) {
        if let Ok(bytes) = env.convert_byte_array(data) {
            push_host_audio_packet(bytes);
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativePollHostInputEvent(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        match poll_host_input_event() {
            Some(json) => make_jstring(&env, &json),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_nativeGetHostStateJson(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let json = get_host_state_json();
        make_jstring(&env, &json)
    }

    // ---- Android Multi-Stream Host Mode (`ScreenStreamMultiHostBridge`) ----
    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeStartHostStream(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
        config_json: JString,
    ) -> jboolean {
        let sid = read_jstring(&mut env, &stream_id);
        let raw = read_jstring(&mut env, &config_json);
        let mut parsed: ScreenHostConfig = match serde_json::from_str(&raw) {
            Ok(c) => c,
            Err(_) => return JNI_FALSE,
        };
        if !sid.trim().is_empty() {
            parsed.stream_id = sid;
        }
        if start_host_stream(parsed).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeStopHostStream(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
    ) {
        let sid = read_jstring(&mut env, &stream_id);
        stop_host_stream(&sid);
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativePushStreamVideoFrame(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
        data: JByteArray,
        is_keyframe: jboolean,
    ) {
        let sid = read_jstring(&mut env, &stream_id);
        if let Ok(bytes) = env.convert_byte_array(data) {
            push_host_video_frame_for(&sid, bytes, is_keyframe == JNI_TRUE);
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativePushStreamAudioPacket(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
        data: JByteArray,
    ) {
        let sid = read_jstring(&mut env, &stream_id);
        if let Ok(bytes) = env.convert_byte_array(data) {
            push_host_audio_packet_for(&sid, bytes);
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativePollStreamInputEvent(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
    ) -> jstring {
        let sid = read_jstring(&mut env, &stream_id);
        match poll_host_input_event_for(&sid) {
            Some(json) => make_jstring(&env, &json),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeSetStreamPrivacyPaused(
        mut env: JNIEnv,
        _class: JClass,
        stream_id: JString,
        paused: jboolean,
    ) {
        let sid = read_jstring(&mut env, &stream_id);
        set_host_privacy_paused_for(&sid, paused == JNI_TRUE);
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeGetAllHostStreamsJson(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let json = get_all_host_streams_json();
        make_jstring(&env, &json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeStopAllHostStreams(
        _env: JNIEnv,
        _class: JClass,
    ) {
        stop_all_host_streams();
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativePollHostSignalEvent(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        match poll_host_signal_event() {
            Some(json) => make_jstring(&env, &json),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_algithaproject_myserver_android_ScreenStreamMultiHostBridge_nativeSendHostSignalJson(
        mut env: JNIEnv,
        _class: JClass,
        json: JString,
    ) -> jboolean {
        let raw = read_jstring(&mut env, &json);
        if send_host_signal_json(raw) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }
}

// =====================================================================
// Android Host Publisher (`Android -> PC & Web`, shared by Standard & Turbo)
// =====================================================================
const MAIN_STREAM_ID: &str = "main";

pub fn sanitize_stream_id(raw: &str) -> String {
    let cleaned: String = raw
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(28)
        .collect();
    if cleaned.is_empty() {
        MAIN_STREAM_ID.to_string()
    } else {
        cleaned
    }
}

pub fn effective_host_device_id(device_id: &str, stream_id: &str) -> String {
    let sid = sanitize_stream_id(stream_id);
    if sid == MAIN_STREAM_ID {
        device_id.trim().chars().take(80).collect()
    } else {
        let suffix = format!("_s_{sid}");
        let max_base = 80usize.saturating_sub(suffix.len());
        let base: String = device_id.trim().chars().take(max_base).collect();
        format!("{base}{suffix}")
    }
}

fn default_stream_id() -> String {
    MAIN_STREAM_ID.to_string()
}

fn default_display_mode() -> String {
    "main".to_string()
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScreenHostConfig {
    #[serde(default)]
    pub backend_origin: String,
    pub auth_token: String,
    pub device_id: String,
    #[serde(default = "default_device_name")]
    pub device_name: String,
    #[serde(default = "default_engine")]
    pub engine: String,
    #[serde(default)]
    pub local_ips: Vec<String>,
    #[serde(default = "default_stream_id")]
    pub stream_id: String,
    #[serde(default = "default_display_mode")]
    pub display_mode: String,
    #[serde(default)]
    pub app_package: Option<String>,
    #[serde(default)]
    pub app_label: Option<String>,
    #[serde(default)]
    pub request_client_id: Option<String>,
    #[serde(default)]
    pub audio_enabled: Option<bool>,
}

impl ScreenHostConfig {
    pub fn effective_audio_enabled(&self) -> bool {
        self.audio_enabled
            .unwrap_or_else(|| !self.display_mode.eq_ignore_ascii_case("virtual"))
    }
}

fn default_engine() -> String {
    "standard".to_string()
}

#[derive(Debug, Clone, Serialize)]
pub struct HostSessionSnapshot {
    pub stream_id: String,
    pub display_mode: String,
    pub app_package: Option<String>,
    pub audio_enabled: bool,
    pub active: bool,
    pub state: String,
    pub engine: String,
    pub privacy_paused: bool,
    pub session_id: Option<String>,
    pub peer_name: Option<String>,
    pub pending_confirm: Option<PendingConfirmInfo>,
    pub last_error: Option<String>,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct PendingConfirmInfo {
    pub session_id: String,
    pub client_device_id: String,
    pub client_name: String,
    pub mode: String,
}

impl Default for HostSessionSnapshot {
    fn default() -> Self {
        Self {
            stream_id: MAIN_STREAM_ID.to_string(),
            display_mode: "main".to_string(),
            app_package: None,
            audio_enabled: true,
            active: false,
            state: "idle".to_string(),
            engine: "standard".to_string(),
            privacy_paused: false,
            session_id: None,
            peer_name: None,
            pending_confirm: None,
            last_error: None,
            updated_at_ms: now_unix_ms(),
        }
    }
}

const HOST_VIDEO_QUEUE_CAP: usize = 24;
const HOST_AUDIO_QUEUE_CAP: usize = 24;

struct HostVideoPacket {
    data: Vec<u8>,
    is_keyframe: bool,
}

struct HostVideoQueueInner {
    frames: VecDeque<HostVideoPacket>,
    latest_sps_pps: Option<Vec<u8>>,
    dropped: u64,
    needs_keyframe: bool,
}

struct HostVideoQueue {
    inner: Mutex<HostVideoQueueInner>,
    notify: Notify,
    cap: usize,
}

impl HostVideoQueue {
    fn new(cap: usize) -> Self {
        Self {
            inner: Mutex::new(HostVideoQueueInner {
                frames: VecDeque::with_capacity(cap.max(1)),
                latest_sps_pps: None,
                dropped: 0,
                needs_keyframe: false,
            }),
            notify: Notify::new(),
            cap: cap.max(1),
        }
    }

    fn push(&self, data: Vec<u8>, is_keyframe: bool) {
        let has_cfg = has_sps_pps_android(&data);
        let has_slice = has_slice_nal_android(&data);
        let is_idr = is_keyframe || (has_slice && has_idr_android(&data));
        let Ok(mut inner) = self.inner.lock() else {
            return;
        };
        if has_cfg {
            inner.latest_sps_pps = Some(extract_sps_pps_prefix_android(&data));
        }
        if !has_slice {
            return;
        }
        while inner.frames.len() >= self.cap {
            if let Some(pos) = inner.frames.iter().position(|f| !f.is_keyframe) {
                inner.frames.remove(pos);
            } else {
                inner.frames.pop_front();
            }
            inner.dropped = inner.dropped.saturating_add(1);
            inner.needs_keyframe = true;
        }
        inner.frames.push_back(HostVideoPacket {
            data,
            is_keyframe: is_idr,
        });
        drop(inner);
        self.notify.notify_one();
    }

    fn take_needs_keyframe(&self) -> bool {
        let Ok(mut inner) = self.inner.lock() else {
            return false;
        };
        let flag = inner.needs_keyframe;
        inner.needs_keyframe = false;
        flag
    }

    fn try_pop(&self) -> Option<(HostVideoPacket, Option<Vec<u8>>)> {
        let mut inner = self.inner.lock().ok()?;
        let pkt = inner.frames.pop_front()?;
        let sps_pps = inner.latest_sps_pps.clone();
        let has_more = !inner.frames.is_empty();
        drop(inner);
        if has_more {
            self.notify.notify_one();
        }
        Some((pkt, sps_pps))
    }

    async fn pop(&self) -> (HostVideoPacket, Option<Vec<u8>>) {
        loop {
            if let Some(item) = self.try_pop() {
                return item;
            }
            self.notify.notified().await;
        }
    }

    #[cfg(test)]
    fn dropped_count(&self) -> u64 {
        self.inner.lock().map(|i| i.dropped).unwrap_or(0)
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.inner.lock().map(|i| i.frames.len()).unwrap_or(0)
    }

    #[cfg(test)]
    fn latest_sps_pps(&self) -> Option<Vec<u8>> {
        self.inner.lock().ok().and_then(|i| i.latest_sps_pps.clone())
    }
}

struct HostAudioQueue {
    inner: Mutex<VecDeque<Vec<u8>>>,
    notify: Notify,
    cap: usize,
    dropped: std::sync::atomic::AtomicU64,
}

impl HostAudioQueue {
    fn new(cap: usize) -> Self {
        Self {
            inner: Mutex::new(VecDeque::with_capacity(cap.max(1))),
            notify: Notify::new(),
            cap: cap.max(1),
            dropped: std::sync::atomic::AtomicU64::new(0),
        }
    }

    fn push(&self, data: Vec<u8>) {
        let Ok(mut q) = self.inner.lock() else {
            return;
        };
        while q.len() >= self.cap {
            q.pop_front();
            self.dropped
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
        q.push_back(data);
        drop(q);
        self.notify.notify_one();
    }

    fn try_pop(&self) -> Option<Vec<u8>> {
        let mut q = self.inner.lock().ok()?;
        let item = q.pop_front()?;
        let has_more = !q.is_empty();
        drop(q);
        if has_more {
            self.notify.notify_one();
        }
        Some(item)
    }

    async fn pop(&self) -> Vec<u8> {
        loop {
            if let Some(item) = self.try_pop() {
                return item;
            }
            self.notify.notified().await;
        }
    }

    fn clear(&self) {
        if let Ok(mut q) = self.inner.lock() {
            q.clear();
        }
    }

    #[cfg(test)]
    fn dropped_count(&self) -> u64 {
        self.dropped.load(std::sync::atomic::Ordering::Relaxed)
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.inner.lock().map(|q| q.len()).unwrap_or(0)
    }
}

pub fn opus_packet_samples_48khz(data: &[u8]) -> u64 {
    let Some(&toc) = data.first() else {
        return 960;
    };
    let config = toc >> 3;
    let frame_samples: u64 = match config {
        0..=11 => match config % 4 {
            0 => 480,
            1 => 960,
            2 => 1920,
            _ => 2880,
        },
        12..=15 => {
            if config % 2 == 0 {
                480
            } else {
                960
            }
        }
        _ => match config % 4 {
            0 => 120,
            1 => 240,
            2 => 480,
            _ => 960,
        },
    };
    let frame_count: u64 = match toc & 0x03 {
        0 => 1,
        1 | 2 => 2,
        _ => data
            .get(1)
            .map(|b| (b & 0x3F) as u64)
            .filter(|&c| c > 0)
            .unwrap_or(1)
            .min(48),
    };
    frame_samples.saturating_mul(frame_count).clamp(120, 5760)
}

enum HostCmd {
    Decide { session_id: String, accepted: bool, reason: String },
    PrivacyPaused(bool),
    NetworkChanged { local_ips: Vec<String> },
    SendSignalJson(String),
    Stop,
}

struct HostHandle {
    cmd_tx: mpsc::UnboundedSender<HostCmd>,
    video_queue: Arc<HostVideoQueue>,
    audio_queue: Arc<HostAudioQueue>,
    input_queue: Arc<Mutex<VecDeque<String>>>,
    state: Arc<Mutex<HostSessionSnapshot>>,
    has_viewer: Arc<AtomicBool>,
    audio_muted: Arc<AtomicBool>,
    connected_at_ms: Arc<Mutex<u64>>,
}

fn set_audio_focus_stream(stream_id: &str, focused: bool, muted: Option<bool>) {
    let sid = sanitize_stream_id(stream_id);
    let prev_focus = runtime()
        .audio_focus_stream
        .lock()
        .ok()
        .and_then(|f| f.clone());
    if let Some(m) = muted {
        let queue_to_clear = runtime().active_hosts.lock().ok().and_then(|g| {
            g.get(&sid).map(|h| {
                h.audio_muted.store(m, Ordering::Relaxed);
                if m {
                    Some(Arc::clone(&h.audio_queue))
                } else {
                    None
                }
            })
        });
        if let Some(Some(q)) = queue_to_clear {
            q.clear();
        }
    }
    let clear_stream_id = if focused && muted != Some(true) {
        if let Ok(mut f) = runtime().audio_focus_stream.lock() {
            *f = Some(sid.clone());
        }
        prev_focus.filter(|p| p != &sid)
    } else {
        if let Ok(mut f) = runtime().audio_focus_stream.lock() {
            if f.as_deref() == Some(sid.as_str()) {
                *f = None;
            }
        }
        Some(sid)
    };
    if let Some(old_sid) = clear_stream_id {
        let old_q = runtime()
            .active_hosts
            .lock()
            .ok()
            .and_then(|g| g.get(&old_sid).map(|h| Arc::clone(&h.audio_queue)));
        if let Some(q) = old_q {
            q.clear();
        }
    }
}

fn has_active_audio_demand() -> bool {
    let Ok(g) = runtime().active_hosts.lock() else {
        return false;
    };
    g.values()
        .any(|h| h.has_viewer.load(Ordering::Relaxed) && !h.audio_muted.load(Ordering::Relaxed))
}

fn sync_audio_demand(force: bool) {
    let active = has_active_audio_demand();
    let prev = runtime()
        .last_audio_demand
        .swap(active, Ordering::Relaxed);
    if force || prev != active {
        push_host_signal_event(
            serde_json::json!({
                "type": "audio_demand",
                "active": active
            })
            .to_string(),
        );
    }
}

fn resolve_audio_target_queue() -> Option<Arc<HostAudioQueue>> {
    let preferred = runtime()
        .audio_focus_stream
        .lock()
        .ok()
        .and_then(|f| f.clone());
    let g = runtime().active_hosts.lock().ok()?;
    if let Some(ref pref_id) = preferred {
        if let Some(h) = g.get(pref_id) {
            if h.has_viewer.load(Ordering::Relaxed) && !h.audio_muted.load(Ordering::Relaxed) {
                return Some(Arc::clone(&h.audio_queue));
            }
        }
    }
    let mut best: Option<(u64, Arc<HostAudioQueue>)> = None;
    for h in g.values() {
        if !h.has_viewer.load(Ordering::Relaxed) || h.audio_muted.load(Ordering::Relaxed) {
            continue;
        }
        let ts = h.connected_at_ms.lock().map(|v| *v).unwrap_or(0);
        match best {
            None => best = Some((ts, Arc::clone(&h.audio_queue))),
            Some((best_ts, _)) if ts >= best_ts => {
                best = Some((ts, Arc::clone(&h.audio_queue)));
            }
            _ => {}
        }
    }
    best.map(|(_, q)| q)
}

pub fn http_to_host_ws_url(
    http_base: &str,
    token: &str,
    device_id: &str,
    device_name: &str,
) -> Result<String, String> {
    http_to_host_ws_url_with_meta(http_base, token, device_id, device_name, "main", None, None)
}

pub fn http_to_host_ws_url_with_meta(
    http_base: &str,
    token: &str,
    device_id: &str,
    device_name: &str,
    display_mode: &str,
    parent_host_device_id: Option<&str>,
    app_package: Option<&str>,
) -> Result<String, String> {
    let trimmed = http_base.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return Err("Empty signaling base URL.".to_string());
    }
    let ws_base = if let Some(rest) = trimmed.strip_prefix("https://") {
        format!("wss://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
        format!("ws://{rest}")
    } else if trimmed.starts_with("wss://") || trimmed.starts_with("ws://") {
        trimmed.to_string()
    } else {
        format!("wss://{trimmed}")
    };
    let mut url = Url::parse(&format!("{ws_base}/api/v1/screen-stream/ws"))
        .map_err(|e| format!("Invalid host signaling WS URL '{ws_base}': {e}"))?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("token", token);
        q.append_pair("device_id", device_id);
        q.append_pair("device_name", device_name);
        q.append_pair("platform", "android");
        q.append_pair("role", "both");
        q.append_pair("target_kind", "android_host");
        if display_mode.eq_ignore_ascii_case("virtual") {
            q.append_pair("display_mode", "virtual");
        }
        if let Some(parent) = parent_host_device_id {
            if !parent.trim().is_empty() {
                q.append_pair("parent_host_device_id", parent.trim());
            }
        }
        if let Some(pkg) = app_package {
            if !pkg.trim().is_empty() {
                q.append_pair("app_package", pkg.trim());
            }
        }
    }
    Ok(url.to_string())
}

pub fn start_host(mut cfg: ScreenHostConfig) -> Result<(), String> {
    cfg.stream_id = MAIN_STREAM_ID.to_string();
    cfg.display_mode = "main".to_string();
    if cfg.audio_enabled.is_none() {
        cfg.audio_enabled = Some(true);
    }
    start_host_stream(cfg)
}

pub fn start_host_stream(mut cfg: ScreenHostConfig) -> Result<(), String> {
    if cfg.auth_token.trim().is_empty() {
        return Err("Missing auth token for Android host.".to_string());
    }
    let sid = sanitize_stream_id(&cfg.stream_id);
    cfg.stream_id = sid.clone();
    let audio_enabled = cfg.effective_audio_enabled();
    stop_host_stream(&sid);

    let mut init_state = HostSessionSnapshot::default();
    init_state.stream_id = sid.clone();
    init_state.display_mode = cfg.display_mode.clone();
    init_state.app_package = cfg.app_package.clone();
    init_state.audio_enabled = audio_enabled;
    init_state.active = true;
    init_state.state = "ready".to_string();
    init_state.engine = cfg.engine.clone();

    let state = Arc::new(Mutex::new(init_state));
    let video_queue = Arc::new(HostVideoQueue::new(HOST_VIDEO_QUEUE_CAP));
    let audio_queue = Arc::new(HostAudioQueue::new(HOST_AUDIO_QUEUE_CAP));
    let input_queue = Arc::new(Mutex::new(VecDeque::with_capacity(64)));
    let has_viewer = Arc::new(AtomicBool::new(false));
    let audio_muted = Arc::new(AtomicBool::new(false));
    let connected_at_ms = Arc::new(Mutex::new(0u64));
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<HostCmd>();

    let handle = HostHandle {
        cmd_tx,
        video_queue: Arc::clone(&video_queue),
        audio_queue: Arc::clone(&audio_queue),
        input_queue: Arc::clone(&input_queue),
        state: Arc::clone(&state),
        has_viewer: Arc::clone(&has_viewer),
        audio_muted: Arc::clone(&audio_muted),
        connected_at_ms: Arc::clone(&connected_at_ms),
    };
    if let Ok(mut g) = runtime().active_hosts.lock() {
        g.insert(sid.clone(), handle);
    }

    let state_clone = Arc::clone(&state);
    let iq_clone = Arc::clone(&input_queue);
    let hv_done = Arc::clone(&has_viewer);
    let sid_clone = sid.clone();
    spawn_client_task(async move {
        let caught = AssertUnwindSafe(run_host_loop(
            cfg,
            cmd_rx,
            video_queue,
            audio_queue,
            iq_clone,
            Arc::clone(&state_clone),
            has_viewer,
            audio_muted,
            connected_at_ms,
        ))
        .catch_unwind()
        .await;
        let res = match caught {
            Ok(inner) => inner,
            Err(panic_payload) => {
                let msg = if let Some(s) = panic_payload.downcast_ref::<&str>() {
                    (*s).to_string()
                } else if let Some(s) = panic_payload.downcast_ref::<String>() {
                    s.clone()
                } else {
                    "Unexpected panic in screen host".to_string()
                };
                Err(format!("host panic: {msg}"))
            }
        };
        if let Ok(mut s) = state_clone.lock() {
            s.active = false;
            s.pending_confirm = None;
            if let Err(err) = res {
                s.last_error = Some(err);
                s.state = "error".to_string();
            } else {
                s.state = "idle".to_string();
            }
            s.updated_at_ms = now_unix_ms();
        }
        hv_done.store(false, Ordering::Relaxed);
        set_audio_focus_stream(&sid_clone, false, None);
        if let Ok(mut g) = runtime().active_hosts.lock() {
            let remove_it = g
                .get(&sid_clone)
                .map(|h| Arc::ptr_eq(&h.state, &state_clone))
                .unwrap_or(false);
            if remove_it {
                g.remove(&sid_clone);
            }
        }
        sync_audio_demand(false);
    });
    Ok(())
}

pub fn stop_host() {
    stop_host_stream(MAIN_STREAM_ID);
}

pub fn stop_host_stream(stream_id: &str) {
    let sid = sanitize_stream_id(stream_id);
    let prev = runtime()
        .active_hosts
        .lock()
        .ok()
        .and_then(|mut g| g.remove(&sid));
    if let Some(handle) = prev {
        handle.has_viewer.store(false, Ordering::Relaxed);
        handle.audio_queue.clear();
        set_audio_focus_stream(&sid, false, None);
        sync_audio_demand(false);
        let _ = handle.cmd_tx.send(HostCmd::Stop);
        if let Ok(mut s) = handle.state.lock() {
            s.active = false;
            s.state = "idle".to_string();
            s.pending_confirm = None;
            s.updated_at_ms = now_unix_ms();
        }
    }
}

pub fn stop_all_host_streams() {
    let all: Vec<HostHandle> = runtime()
        .active_hosts
        .lock()
        .ok()
        .map(|mut g| g.drain().map(|(_, h)| h).collect())
        .unwrap_or_default();
    if let Ok(mut f) = runtime().audio_focus_stream.lock() {
        *f = None;
    }
    runtime().last_audio_demand.store(false, Ordering::Relaxed);
    for handle in all {
        handle.has_viewer.store(false, Ordering::Relaxed);
        handle.audio_queue.clear();
        let _ = handle.cmd_tx.send(HostCmd::Stop);
        if let Ok(mut s) = handle.state.lock() {
            s.active = false;
            s.state = "idle".to_string();
            s.pending_confirm = None;
            s.updated_at_ms = now_unix_ms();
        }
    }
}

pub fn decide_host_session(session_id: String, accepted: bool, reason: String) -> bool {
    if let Ok(g) = runtime().active_hosts.lock() {
        if let Some(h) = g.get(MAIN_STREAM_ID) {
            return h
                .cmd_tx
                .send(HostCmd::Decide {
                    session_id,
                    accepted,
                    reason,
                })
                .is_ok();
        }
    }
    false
}

pub fn set_host_privacy_paused(paused: bool) {
    set_host_privacy_paused_for(MAIN_STREAM_ID, paused);
}

pub fn set_host_privacy_paused_for(stream_id: &str, paused: bool) {
    let sid = sanitize_stream_id(stream_id);
    if let Ok(g) = runtime().active_hosts.lock() {
        if let Some(h) = g.get(&sid) {
            if let Ok(mut s) = h.state.lock() {
                s.privacy_paused = paused;
                s.updated_at_ms = now_unix_ms();
            }
            let _ = h.cmd_tx.send(HostCmd::PrivacyPaused(paused));
        }
    }
}

pub fn push_host_video_frame(data: Vec<u8>, is_keyframe: bool) {
    push_host_video_frame_for(MAIN_STREAM_ID, data, is_keyframe);
}

pub fn push_host_video_frame_for(stream_id: &str, data: Vec<u8>, is_keyframe: bool) {
    let sid = sanitize_stream_id(stream_id);
    let q = runtime()
        .active_hosts
        .lock()
        .ok()
        .and_then(|g| g.get(&sid).map(|h| Arc::clone(&h.video_queue)));
    if let Some(vq) = q {
        vq.push(data, is_keyframe);
    }
}

pub fn push_host_audio_packet(data: Vec<u8>) {
    push_host_audio_packet_for(MAIN_STREAM_ID, data);
}

pub fn push_host_audio_packet_for(stream_id: &str, data: Vec<u8>) {
    let sid = sanitize_stream_id(stream_id);
    if sid == MAIN_STREAM_ID {
        // Route Android's single global audio stream strictly to whichever viewer window currently holds focus
        // (falling back to the most recently connected open viewer when main or the focused window closes).
        if let Some(aq) = resolve_audio_target_queue() {
            aq.push(data);
        }
        return;
    }
    let q = runtime()
        .active_hosts
        .lock()
        .ok()
        .and_then(|g| g.get(&sid).map(|h| Arc::clone(&h.audio_queue)));
    if let Some(aq) = q {
        aq.push(data);
    }
}

pub fn poll_host_input_event() -> Option<String> {
    poll_host_input_event_for(MAIN_STREAM_ID)
}

pub fn poll_host_input_event_for(stream_id: &str) -> Option<String> {
    let sid = sanitize_stream_id(stream_id);
    let q = runtime()
        .active_hosts
        .lock()
        .ok()
        .and_then(|g| g.get(&sid).map(|h| Arc::clone(&h.input_queue)))?;
    q.lock().ok().and_then(|mut dq| dq.pop_front())
}

pub fn clamp_virtual_display_size(width: i64, height: i64) -> Option<(u16, u16)> {
    if width <= 0 || height <= 0 {
        return None;
    }
    let w = (width.clamp(320, 1920) as u16) & 0xFFFE;
    let h = (height.clamp(320, 1920) as u16) & 0xFFFE;
    Some((w, h))
}

pub fn push_host_signal_event(json: String) {
    if let Ok(mut q) = runtime().host_signal_queue.lock() {
        while q.len() >= 64 {
            q.pop_front();
        }
        q.push_back(json);
    }
}

pub fn poll_host_signal_event() -> Option<String> {
    runtime()
        .host_signal_queue
        .lock()
        .ok()
        .and_then(|mut q| q.pop_front())
}

pub fn send_host_signal_json(json: String) -> bool {
    if json.trim().is_empty() || json.len() > 65536 {
        return false;
    }
    if let Ok(g) = runtime().active_hosts.lock() {
        if let Some(h) = g.get(MAIN_STREAM_ID) {
            return h.cmd_tx.send(HostCmd::SendSignalJson(json)).is_ok();
        }
    }
    false
}

pub fn get_host_state_snapshot() -> HostSessionSnapshot {
    if let Ok(g) = runtime().active_hosts.lock() {
        if let Some(h) = g.get(MAIN_STREAM_ID) {
            if let Ok(s) = h.state.lock() {
                return s.clone();
            }
        }
    }
    HostSessionSnapshot::default()
}

pub fn get_host_state_json() -> String {
    serde_json::to_string(&get_host_state_snapshot()).unwrap_or_else(|_| "{}".to_string())
}

pub fn get_all_host_streams_json() -> String {
    let snaps: Vec<HostSessionSnapshot> = runtime()
        .active_hosts
        .lock()
        .ok()
        .map(|g| {
            g.values()
                .filter_map(|h| h.state.lock().ok().map(|s| s.clone()))
                .collect()
        })
        .unwrap_or_default();
    serde_json::to_string(&snaps).unwrap_or_else(|_| "[]".to_string())
}

fn input_event_to_json(ev: InputEvent) -> Option<String> {
    let val = match ev {
        InputEvent::MoveAbs { x_norm, y_norm } => serde_json::json!({
            "kind": "move_abs",
            "x": (x_norm as f32) / (u16::MAX as f32),
            "y": (y_norm as f32) / (u16::MAX as f32),
        }),
        InputEvent::MoveRel { dx, dy } => serde_json::json!({
            "kind": "move_rel",
            "dx": dx,
            "dy": dy,
        }),
        InputEvent::MouseBtn { button, pressed } => serde_json::json!({
            "kind": "mouse_btn",
            "button": button as u8,
            "pressed": pressed,
        }),
        InputEvent::Scroll { dx, dy } => serde_json::json!({
            "kind": "scroll",
            "dx": dx,
            "dy": dy,
        }),
        InputEvent::KeyScancode {
            scancode,
            pressed,
            extended,
        } => serde_json::json!({
            "kind": "key_scancode",
            "scancode": scancode,
            "pressed": pressed,
            "extended": extended,
        }),
        InputEvent::UnicodeText { text } => serde_json::json!({
            "kind": "unicode_text",
            "text": text,
        }),
        InputEvent::TouchPoint {
            pointer_id,
            action,
            x_norm,
            y_norm,
            pressure,
        } => serde_json::json!({
            "kind": "touch_point",
            "pointer_id": pointer_id,
            "action": action as u8,
            "x": (x_norm as f32) / (u16::MAX as f32),
            "y": (y_norm as f32) / (u16::MAX as f32),
            "pressure": pressure,
        }),
        InputEvent::AndroidNav { action } => serde_json::json!({
            "kind": "android_nav",
            "action": action as u8,
        }),
        InputEvent::ReleaseAll => serde_json::json!({
            "kind": "release_all",
        }),
        _ => return None,
    };
    Some(val.to_string())
}

struct ActiveHostRtc {
    session_id: String,
    rtc: Rtc,
    udp: TokioUdpSocket,
    local_candidate_addrs: Vec<SocketAddr>,
    video_mid: Option<Mid>,
    video_pt: Option<Pt>,
    audio_mid: Option<Mid>,
    audio_pt: Option<Pt>,
    audio_pts_48k: u64,
    input_cid: Option<ChannelId>,
    privacy_paused: bool,
    connected: bool,
    dtls_connected: bool,
    ever_connected: bool,
    needs_keyframe_resend: bool,
    has_sent_first_frame: bool,
    last_video_sent_at: Instant,
    started_at: Instant,
    next_deadline: Instant,
}

impl ActiveHostRtc {
    async fn accept_offer(
        session_id: String,
        sdp_offer: &str,
        local_ips: &[String],
        ice_servers: &[IceServerEntry],
    ) -> Result<(Self, String), String> {
        ensure_crypto_providers();
        let offer = SdpOffer::from_sdp_string(sdp_offer)
            .map_err(|e| format!("Invalid SDP offer: {e}"))?;
        let udp = TokioUdpSocket::bind("0.0.0.0:0")
            .await
            .map_err(|e| format!("Host UDP bind failed: {e}"))?;
        let local_port = udp
            .local_addr()
            .map_err(|e| format!("Host UDP local_addr failed: {e}"))?
            .port();

        let now = Instant::now();
        let mut rtc = Rtc::builder()
            .set_stats_interval(Some(Duration::from_secs(1)))
            .build();
        let mut local_candidate_addrs: Vec<SocketAddr> = Vec::new();
        let discovered = collect_candidate_ipv4s(local_ips);
        for ip in &discovered {
            let addr = SocketAddr::new(IpAddr::V4(*ip), local_port);
            if let Ok(cand) = Candidate::host(addr, "udp") {
                rtc.add_local_candidate(cand);
                local_candidate_addrs.push(addr);
            }
        }
        if let Some(mapped) = discover_stun_reflexive_addr(&udp, ice_servers).await {
            let base_ip = discovered.first().copied().unwrap_or(Ipv4Addr::UNSPECIFIED);
            let base = SocketAddr::new(IpAddr::V4(base_ip), local_port);
            if let Ok(srflx) = Candidate::server_reflexive(mapped, base, "udp") {
                rtc.add_local_candidate(srflx);
            }
        }
        let answer = rtc
            .sdp_api()
            .accept_offer(offer)
            .map_err(|e| format!("Host accept_offer failed: {e}"))?;

        Ok((
            Self {
                session_id,
                rtc,
                udp,
                local_candidate_addrs,
                video_mid: None,
                video_pt: None,
                audio_mid: None,
                audio_pt: None,
                audio_pts_48k: 0,
                input_cid: None,
                privacy_paused: false,
                connected: false,
                dtls_connected: false,
                ever_connected: false,
                needs_keyframe_resend: true,
                has_sent_first_frame: false,
                last_video_sent_at: now,
                started_at: now,
                next_deadline: now + Duration::from_millis(20),
            },
            answer.to_sdp_string(),
        ))
    }

    async fn drain_outputs(
        &mut self,
        stream_id: &str,
        has_viewer: &Arc<AtomicBool>,
        input_queue: &Arc<Mutex<VecDeque<String>>>,
        state: &Arc<Mutex<HostSessionSnapshot>>,
    ) {
        let _ = self.rtc.handle_input(Input::Timeout(Instant::now()));
        loop {
            match self.rtc.poll_output() {
                Ok(Output::Timeout(deadline)) => {
                    self.next_deadline = deadline;
                    break;
                }
                Ok(Output::Transmit(tx)) => {
                    let _ = self.udp.send_to(&tx.contents, tx.destination).await;
                }
                Ok(Output::Event(ev)) => match ev {
                    Event::Connected => {
                        self.ever_connected = true;
                        self.connected = true;
                        self.dtls_connected = true;
                        self.needs_keyframe_resend = true;
                        self.has_sent_first_frame = false;
                        has_viewer.store(true, Ordering::Relaxed);
                        sync_audio_demand(false);
                        if let Ok(mut dq) = input_queue.lock() {
                            if !dq.iter().any(|item| item.contains("\"request_keyframe\"")) {
                                dq.push_back("{\"kind\":\"request_keyframe\"}".to_string());
                            }
                        }
                        if let Ok(mut s) = state.lock() {
                            s.state = "streaming".to_string();
                            s.updated_at_ms = now_unix_ms();
                        }
                    }
                    Event::IceConnectionStateChange(st) => match st {
                        IceConnectionState::Connected | IceConnectionState::Completed => {
                            self.connected = true;
                            if self.ever_connected {
                                self.dtls_connected = true;
                            }
                            has_viewer.store(true, Ordering::Relaxed);
                            sync_audio_demand(false);
                            if !self.has_sent_first_frame {
                                self.needs_keyframe_resend = true;
                            }
                            if let Ok(mut dq) = input_queue.lock() {
                                if !dq.iter().any(|item| item.contains("\"request_keyframe\"")) {
                                    dq.push_back("{\"kind\":\"request_keyframe\"}".to_string());
                                }
                            }
                            if let Ok(mut s) = state.lock() {
                                s.state = "streaming".to_string();
                                s.updated_at_ms = now_unix_ms();
                            }
                        }
                        IceConnectionState::Disconnected => {
                            self.connected = false;
                            self.dtls_connected = false;
                            has_viewer.store(false, Ordering::Relaxed);
                            set_audio_focus_stream(stream_id, false, None);
                            sync_audio_demand(false);
                            if let Ok(mut dq) = input_queue.lock() {
                                dq.push_back("{\"kind\":\"release_all\"}".to_string());
                            }
                        }
                        _ => {}
                    },
                    Event::MediaAdded(media) => {
                        if media.kind == MediaKind::Video && self.video_mid.is_none() {
                            self.video_mid = Some(media.mid);
                            self.video_pt = pick_h264_pt_for_writer(&mut self.rtc, media.mid, None);
                        } else if media.kind == MediaKind::Audio && self.audio_mid.is_none() {
                            self.audio_mid = Some(media.mid);
                            if let Some(writer) = self.rtc.writer(media.mid) {
                                self.audio_pt = writer
                                    .payload_params()
                                    .find(|p| p.spec().codec == str0m::format::Codec::Opus)
                                    .map(|p| p.pt());
                            }
                        }
                    }
                    Event::KeyframeRequest(_) => {
                        // Mid-stream PLI: request a FRESH IDR via RESET_VIDEO instead of
                        // injecting a stale cached IDR that breaks DPB references ("TV rusak").
                        if !self.has_sent_first_frame {
                            self.needs_keyframe_resend = true;
                        }
                        if let Ok(mut dq) = input_queue.lock() {
                            if !dq.iter().any(|item| item.contains("\"request_keyframe\"")) {
                                if dq.len() >= 64 {
                                    dq.pop_front();
                                }
                                dq.push_back("{\"kind\":\"request_keyframe\"}".to_string());
                            }
                        }
                    }
                    Event::ChannelOpen(cid, label) => {
                        if label.eq_ignore_ascii_case("input") {
                            self.input_cid = Some(cid);
                        }
                    }
                    Event::ChannelData(data) => {
                        if (Some(data.id) == self.input_cid || data.binary) && !self.privacy_paused {
                            if let Ok(pkt) = InputPacket::decode(&data.data) {
                                if let Some(json) = input_event_to_json(pkt.event) {
                                    if let Ok(mut dq) = input_queue.lock() {
                                        if dq.len() >= 64 {
                                            dq.pop_front();
                                        }
                                        dq.push_back(json);
                                    }
                                }
                            }
                        }
                    }
                    _ => {}
                },
                Err(_) => break,
            }
        }
    }
}

async fn run_host_loop(
    cfg: ScreenHostConfig,
    mut cmd_rx: mpsc::UnboundedReceiver<HostCmd>,
    video_queue: Arc<HostVideoQueue>,
    audio_queue: Arc<HostAudioQueue>,
    input_queue: Arc<Mutex<VecDeque<String>>>,
    state: Arc<Mutex<HostSessionSnapshot>>,
    has_viewer: Arc<AtomicBool>,
    audio_muted: Arc<AtomicBool>,
    connected_at_ms: Arc<Mutex<u64>>,
) -> Result<(), String> {
    let stream_id = sanitize_stream_id(&cfg.stream_id);
    let is_virtual = cfg.display_mode.eq_ignore_ascii_case("virtual") && stream_id != MAIN_STREAM_ID;
    let audio_enabled = cfg.effective_audio_enabled();
    let eff_host_device_id = effective_host_device_id(&cfg.device_id, &stream_id);
    let parent_opt = if is_virtual {
        Some(cfg.device_id.as_str())
    } else {
        None
    };
    let mut local_ips = cfg.local_ips.clone();
    let mut base_url = resolve_signaling_base_url(&cfg.backend_origin).await;
    let mut ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
    let mut ws_url = http_to_host_ws_url_with_meta(
        &base_url,
        &cfg.auth_token,
        &eff_host_device_id,
        &cfg.device_name,
        if is_virtual { "virtual" } else { "main" },
        parent_opt,
        cfg.app_package.as_deref(),
    )?;
    let is_turbo_engine = cfg.engine.eq_ignore_ascii_case("shizuku")
        || cfg.engine.eq_ignore_ascii_case("root");

    let mut active_rtc: Option<ActiveHostRtc> = None;
    let mut pending_ice: HashMap<String, Vec<String>> = HashMap::new();
    let mut cached_sps_pps: Option<Vec<u8>> = None;
    let mut cached_last_idr: Option<Vec<u8>> = None;
    let mut pcm_opus_enc = mousiki::Encoder::builder(
        48_000,
        mousiki::Channels::Stereo,
        mousiki::Application::LowDelay,
    )
    .bitrate(mousiki::Bitrate::Bits(96_000))
    .build()
    .ok();
    let mut pcm_residual: Vec<f32> = Vec::with_capacity(960 * 2 * 4);
    let mut opus_scratch = vec![0u8; 4000];
    let mut udp_buf = vec![0u8; 2048];
    let mut tick = tokio::time::interval(Duration::from_millis(20));
    let mut reconnect_delay_secs: u64 = 1;
    let mut stop_permanently = false;
    let mut is_reconnect = false;

    'reconnect: while !stop_permanently {
        if is_reconnect {
            base_url = resolve_signaling_base_url(&cfg.backend_origin).await;
            ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
            if let Ok(rebuilt) = http_to_host_ws_url_with_meta(
                &base_url,
                &cfg.auth_token,
                &eff_host_device_id,
                &cfg.device_name,
                if is_virtual { "virtual" } else { "main" },
                parent_opt,
                cfg.app_package.as_deref(),
            ) {
                ws_url = rebuilt;
            }
        }
        let ws_stream = match connect_ws_tls_flexible(&ws_url).await {
            Ok(s) => {
                reconnect_delay_secs = 1;
                s
            }
            Err(err) => {
                if let Ok(mut s) = state.lock() {
                    s.state = "reconnecting".to_string();
                    s.last_error = Some(err);
                    s.updated_at_ms = now_unix_ms();
                }
                is_reconnect = true;
                tokio::select! {
                    cmd_opt = cmd_rx.recv() => {
                        match cmd_opt {
                            None | Some(HostCmd::Stop) => break 'reconnect,
                            Some(HostCmd::NetworkChanged { local_ips: new_ips }) => {
                                if !new_ips.is_empty() {
                                    local_ips = new_ips;
                                }
                                continue 'reconnect;
                            }
                            Some(_) => continue 'reconnect,
                        }
                    }
                    _ = tokio::time::sleep(Duration::from_secs(reconnect_delay_secs)) => {
                        reconnect_delay_secs = (reconnect_delay_secs * 2).min(15);
                        continue 'reconnect;
                    }
                }
            }
        };
        let (mut ws_write, mut ws_read) = ws_stream.split();

        let hello = SignalingMessage::Hello {
            device_id: eff_host_device_id.clone(),
            device_name: cfg.device_name.clone(),
            platform: PlatformKind::Android,
            target_kind: Some(TargetKind::AndroidHost),
            protocol_version: PROTOCOL_VERSION,
            host_ready: true,
            pubkey_b64: None,
            turbo_mode: Some(is_turbo_engine),
        };
        if let Ok(text) = hello.to_json() {
            let _ = ws_write.send(WsMessage::Text(text.into())).await;
            if is_virtual && !is_reconnect {
                if let Some(ref req_client) = cfg.request_client_id {
                    let target_client = req_client.trim();
                    if !target_client.is_empty() {
                        let ready_msg = serde_json::json!({
                            "type": "virtual_display_ready",
                            "target_device_id": target_client,
                            "stream_id": stream_id,
                            "host_device_id": eff_host_device_id,
                            "parent_host_device_id": cfg.device_id,
                            "app_package": cfg.app_package,
                            "app_label": cfg.app_label,
                            "audio_enabled": audio_enabled
                        });
                        let _ = ws_write
                            .send(WsMessage::Text(ready_msg.to_string().into()))
                            .await;
                    }
                }
            }
            if let Ok(mut s) = state.lock() {
                s.state = "ws_connected".to_string();
                s.last_error = None;
                s.updated_at_ms = now_unix_ms();
            }
        }

        loop {
        let now = Instant::now();
        tokio::select! {
            cmd_opt = cmd_rx.recv() => {
                let Some(cmd) = cmd_opt else {
                    stop_permanently = true;
                    break;
                };
                match cmd {
                    HostCmd::Stop => {
                        if let Some(rtc) = active_rtc.take() {
                            let kick = SignalingMessage::SessionKick {
                                session_id: rtc.session_id,
                                reason: Some("host_stopped".to_string()),
                            };
                            if let Ok(t) = kick.to_json() {
                                let _ = ws_write.send(WsMessage::Text(t.into())).await;
                            }
                        }
                        stop_permanently = true;
                        break;
                    }
                    HostCmd::Decide { session_id, accepted, reason } => {
                        if let Ok(mut s) = state.lock() {
                            s.pending_confirm = None;
                            s.updated_at_ms = now_unix_ms();
                        }
                        let msg = SignalingMessage::HostDecision {
                            session_id,
                            accepted,
                            reason: if reason.is_empty() { None } else { Some(reason) },
                            granted_mode: Some(PermissionMode::Control),
                        };
                        if let Ok(t) = msg.to_json() {
                            let _ = ws_write.send(WsMessage::Text(t.into())).await;
                        }
                    }
                    HostCmd::PrivacyPaused(paused) => {
                        if let Some(rtc) = active_rtc.as_mut() {
                            rtc.privacy_paused = paused;
                            if !paused {
                                rtc.needs_keyframe_resend = true;
                                rtc.has_sent_first_frame = false;
                            }
                            let msg = SignalingMessage::PrivacyPause {
                                session_id: rtc.session_id.clone(),
                                paused,
                            };
                            if let Ok(t) = msg.to_json() {
                                let _ = ws_write.send(WsMessage::Text(t.into())).await;
                            }
                        }
                    }
                    HostCmd::NetworkChanged { local_ips: new_ips } => {
                        if !new_ips.is_empty() {
                            local_ips = new_ips;
                        }
                        if let Ok(mut dq) = input_queue.lock() {
                            if dq.len() >= 64 {
                                dq.pop_front();
                            }
                            dq.push_back("{\"kind\":\"release_all\"}".to_string());
                        }
                        base_url = resolve_signaling_base_url(&cfg.backend_origin).await;
                        ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
                        if let Ok(rebuilt) = http_to_host_ws_url_with_meta(
                            &base_url,
                            &cfg.auth_token,
                            &eff_host_device_id,
                            &cfg.device_name,
                            if is_virtual { "virtual" } else { "main" },
                            parent_opt,
                            cfg.app_package.as_deref(),
                        ) {
                            ws_url = rebuilt;
                        }
                        if active_rtc.is_some() {
                            if let Ok(mut s) = state.lock() {
                                s.state = "recovering".to_string();
                                s.updated_at_ms = now_unix_ms();
                            }
                        }
                    }
                    HostCmd::SendSignalJson(payload) => {
                        let _ = ws_write.send(WsMessage::Text(payload.into())).await;
                    }
                }
            }

            (pkt, latest_cfg) = video_queue.pop() => {
                if video_queue.take_needs_keyframe() {
                    if let Ok(mut dq) = input_queue.lock() {
                        if !dq.iter().any(|item| item.contains("\"request_keyframe\"")) {
                            if dq.len() >= 64 {
                                dq.pop_front();
                            }
                            dq.push_back("{\"kind\":\"request_keyframe\"}".to_string());
                        }
                    }
                }
                if let Some(cfg_bytes) = latest_cfg {
                    cached_sps_pps = Some(cfg_bytes);
                }
                let data = pkt.data;
                let is_keyframe = pkt.is_keyframe;
                if !has_slice_nal_android(&data) {
                    continue;
                }
                let is_idr = is_keyframe || has_idr_android(&data);
                let payload = if is_idr && !has_sps_pps_android(&data) {
                    if let Some(ref prefix) = cached_sps_pps {
                        let mut merged = Vec::with_capacity(prefix.len() + data.len());
                        merged.extend_from_slice(prefix);
                        merged.extend_from_slice(&data);
                        merged
                    } else {
                        data
                    }
                } else {
                    data
                };
                if is_idr && has_idr_android(&payload) {
                    cached_last_idr = Some(payload.clone());
                }
                if let Some(rtc) = active_rtc.as_mut() {
                    if rtc.dtls_connected && !rtc.privacy_paused {
                        if let Some(mid) = rtc.video_mid {
                            if is_idr {
                                let prof = cached_sps_pps
                                    .as_deref()
                                    .and_then(extract_sps_profile_idc_android);
                                if let Some(matched_pt) =
                                    pick_h264_pt_for_writer(&mut rtc.rtc, mid, prof)
                                {
                                    rtc.video_pt = Some(matched_pt);
                                }
                            }
                            if let Some(pt) = rtc.video_pt {
                                if rtc.needs_keyframe_resend && !is_idr {
                                    if let Some(ref cached) = cached_last_idr {
                                        let pts_90k = (rtc.started_at.elapsed().as_micros() as u64)
                                            .saturating_mul(90) / 1000;
                                        if let Some(writer) = rtc.rtc.writer(mid) {
                                            let mt = MediaTime::new(pts_90k, Frequency::NINETY_KHZ);
                                            let _ = writer.write(pt, Instant::now(), mt, cached.clone());
                                        }
                                        rtc.needs_keyframe_resend = false;
                                        rtc.last_video_sent_at = Instant::now();
                                        rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                                    }
                                }
                                let pts_90k = (rtc.started_at.elapsed().as_micros() as u64)
                                    .saturating_mul(90) / 1000;
                                if let Some(writer) = rtc.rtc.writer(mid) {
                                    let mt = MediaTime::new(pts_90k, Frequency::NINETY_KHZ);
                                    let _ = writer.write(pt, Instant::now(), mt, payload);
                                }
                                if is_idr {
                                    rtc.needs_keyframe_resend = false;
                                }
                                rtc.has_sent_first_frame = true;
                                rtc.last_video_sent_at = Instant::now();
                                rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                            }
                        }
                    }
                }
            }

            data = audio_queue.pop() => {
                if !has_viewer.load(Ordering::Relaxed) || audio_muted.load(Ordering::Relaxed) {
                    continue;
                }
                if let Some(rtc) = active_rtc.as_mut() {
                    if rtc.dtls_connected && !rtc.privacy_paused {
                        if let (Some(mid), Some(pt)) = (rtc.audio_mid, rtc.audio_pt) {
                            if is_turbo_engine {
                                // Turbo mode (`scrcpy-server`): raw Opus frame; advance PTS by exact RFC 6716 duration
                                let dur_samples = opus_packet_samples_48khz(&data);
                                if let Some(writer) = rtc.rtc.writer(mid) {
                                    let mt = MediaTime::new(rtc.audio_pts_48k, Frequency::FORTY_EIGHT_KHZ);
                                    let _ = writer.write(pt, Instant::now(), mt, data);
                                    rtc.audio_pts_48k = rtc.audio_pts_48k.saturating_add(dur_samples);
                                }
                                rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                            } else if let Some(enc) = pcm_opus_enc.as_mut() {
                                // Standard mode (`AudioPlaybackCapture`): 48kHz stereo 16-bit LE PCM
                                for chunk in data.chunks_exact(2) {
                                    let sample = i16::from_le_bytes([chunk[0], chunk[1]]);
                                    pcm_residual.push((sample as f32) / 32768.0);
                                }
                                let frame_len = 960 * 2;
                                while pcm_residual.len() >= frame_len {
                                    if let Ok(written) = enc.encode_float(&pcm_residual[..frame_len], &mut opus_scratch) {
                                        if written > 0 {
                                            if let Some(writer) = rtc.rtc.writer(mid) {
                                                let mt = MediaTime::new(rtc.audio_pts_48k, Frequency::FORTY_EIGHT_KHZ);
                                                let _ = writer.write(pt, Instant::now(), mt, opus_scratch[..written].to_vec());
                                            }
                                        }
                                        rtc.audio_pts_48k = rtc.audio_pts_48k.saturating_add(960);
                                    }
                                    pcm_residual.drain(..frame_len);
                                }
                                rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                            }
                        }
                    }
                }
            }

            ws_opt = ws_read.next() => {
                let Some(Ok(WsMessage::Text(text))) = ws_opt else {
                    if matches!(ws_opt, Some(Ok(WsMessage::Close(_))) | None) {
                        break;
                    }
                    continue;
                };
                if let Ok(val) = serde_json::from_str::<Value>(&text) {
                    let msg_type = val.get("type").and_then(|v| v.as_str()).unwrap_or("");
                    if msg_type == "ping" {
                        let pong = serde_json::json!({ "type": "pong", "ts": now_unix_ms() / 1000 });
                        let _ = ws_write.send(WsMessage::Text(pong.to_string().into())).await;
                        continue;
                    }
                    if msg_type == "welcome" || msg_type == "devices_update" || msg_type == "pong" {
                        continue;
                    }
                    if !is_virtual
                        && matches!(
                            msg_type,
                            "app_catalog_request" | "virtual_display_request" | "virtual_display_close"
                        )
                    {
                        push_host_signal_event(text.to_string());
                        continue;
                    }
                    if msg_type == "audio_focus" {
                        let req_sid = val.get("session_id").and_then(|v| v.as_str()).unwrap_or("");
                        let matches_active = active_rtc
                            .as_ref()
                            .map(|r| req_sid.is_empty() || r.session_id == req_sid)
                            .unwrap_or(false);
                        if matches_active {
                            let focused = val.get("focused").and_then(|v| v.as_bool()).unwrap_or(true);
                            let muted = val.get("muted").and_then(|v| v.as_bool());
                            set_audio_focus_stream(&stream_id, focused, muted);
                            sync_audio_demand(false);
                        }
                        continue;
                    }
                    if msg_type == "display_power" {
                        let req_sid = val.get("session_id").and_then(|v| v.as_str()).unwrap_or("");
                        let matches_active = active_rtc
                            .as_ref()
                            .map(|r| req_sid.is_empty() || r.session_id == req_sid)
                            .unwrap_or(false);
                        if matches_active {
                            let on = val.get("on").and_then(|v| v.as_bool()).unwrap_or(true);
                            if let Ok(mut dq) = input_queue.lock() {
                                dq.retain(|item| !item.contains("\"display_power\""));
                                if dq.len() >= 64 {
                                    dq.pop_front();
                                }
                                dq.push_back(
                                    serde_json::json!({
                                        "kind": "display_power",
                                        "on": on
                                    })
                                    .to_string(),
                                );
                            }
                        }
                        continue;
                    }
                    if msg_type == "display_resize" {
                        if is_virtual {
                            let req_sid = val.get("session_id").and_then(|v| v.as_str()).unwrap_or("");
                            let matches_active = active_rtc
                                .as_ref()
                                .map(|r| req_sid.is_empty() || r.session_id == req_sid)
                                .unwrap_or(false);
                            if matches_active {
                                let raw_w = val.get("width").and_then(|v| v.as_i64()).unwrap_or(0);
                                let raw_h = val.get("height").and_then(|v| v.as_i64()).unwrap_or(0);
                                if let Some((w, h)) = clamp_virtual_display_size(raw_w, raw_h) {
                                    if let Ok(mut dq) = input_queue.lock() {
                                        dq.retain(|item| !item.contains("\"resize_display\""));
                                        if dq.len() >= 64 {
                                            dq.pop_front();
                                        }
                                        dq.push_back(
                                            serde_json::json!({
                                                "kind": "resize_display",
                                                "width": w,
                                                "height": h
                                            })
                                            .to_string(),
                                        );
                                    }
                                }
                            }
                        }
                        continue;
                    }
                    if msg_type == "error" {
                        let emsg = val
                            .get("message")
                            .and_then(|v| v.as_str())
                            .unwrap_or("Signaling error")
                            .to_string();
                        if let Ok(mut s) = state.lock() {
                            s.last_error = Some(emsg);
                            s.updated_at_ms = now_unix_ms();
                        }
                        continue;
                    }
                    if msg_type == "host_confirm_request" {
                        let sid = val.get("session_id").and_then(|v| v.as_str()).unwrap_or("").to_string();
                        let cid = val.get("client_device_id").and_then(|v| v.as_str()).unwrap_or("").to_string();
                        let cname = val.get("client_name").and_then(|v| v.as_str()).unwrap_or("Guest").to_string();
                        let mode = val.get("mode").and_then(|v| v.as_str()).unwrap_or("view_only").to_string();
                        if let Ok(mut s) = state.lock() {
                            s.pending_confirm = Some(PendingConfirmInfo {
                                session_id: sid,
                                client_device_id: cid,
                                client_name: cname,
                                mode,
                            });
                            s.updated_at_ms = now_unix_ms();
                        }
                        continue;
                    }
                }
                if let Ok(sig) = SignalingMessage::from_json(&text) {
                    match sig {
                        SignalingMessage::SdpOffer { session_id, sdp } => {
                            match ActiveHostRtc::accept_offer(session_id.clone(), &sdp, &local_ips, &ice_servers).await {
                                Ok((mut host_rtc, answer_sdp)) => {
                                    let reply = SignalingMessage::SdpAnswer {
                                        session_id: session_id.clone(),
                                        sdp: answer_sdp,
                                    };
                                    if let Ok(t) = reply.to_json() {
                                        let _ = ws_write.send(WsMessage::Text(t.into())).await;
                                    }
                                    if let Some(queued) = pending_ice.remove(&session_id) {
                                        for cand_str in queued {
                                            if let Ok(cand) = Candidate::from_sdp_string(&cand_str) {
                                                host_rtc.rtc.add_remote_candidate(cand);
                                            }
                                        }
                                    }
                                    if let Some(prev) = active_rtc.take() {
                                        if prev.session_id != session_id {
                                            let kick = SignalingMessage::SessionKick {
                                                session_id: prev.session_id,
                                                reason: Some("replaced_by_new_viewer".to_string()),
                                            };
                                            if let Ok(t) = kick.to_json() {
                                                let _ = ws_write.send(WsMessage::Text(t.into())).await;
                                            }
                                        }
                                        if let Ok(mut dq) = input_queue.lock() {
                                            if dq.len() >= 64 {
                                                dq.pop_front();
                                            }
                                            dq.push_back("{\"kind\":\"release_all\"}".to_string());
                                            dq.push_back("{\"kind\":\"display_power\",\"on\":true}".to_string());
                                        }
                                    }
                                    host_rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                                    if let Ok(mut s) = state.lock() {
                                        s.session_id = Some(session_id);
                                        s.state = "connecting".to_string();
                                        s.last_error = None;
                                        s.updated_at_ms = now_unix_ms();
                                    }
                                    has_viewer.store(true, Ordering::Relaxed);
                                    audio_muted.store(false, Ordering::Relaxed);
                                    if let Ok(mut ts) = connected_at_ms.lock() {
                                        *ts = now_unix_ms();
                                    }
                                    set_audio_focus_stream(&stream_id, true, Some(false));
                                    sync_audio_demand(false);
                                    active_rtc = Some(host_rtc);
                                }
                                Err(err) => {
                                    if let Ok(mut s) = state.lock() {
                                        s.last_error = Some(err.clone());
                                        s.updated_at_ms = now_unix_ms();
                                    }
                                    let ereply = SignalingMessage::Error {
                                        code: "android_host_init_failed".to_string(),
                                        message: err,
                                        session_id: Some(session_id),
                                    };
                                    if let Ok(t) = ereply.to_json() {
                                        let _ = ws_write.send(WsMessage::Text(t.into())).await;
                                    }
                                }
                            }
                        }
                        SignalingMessage::IceCandidate { session_id, candidate, .. } => {
                            if let Some(rtc) = active_rtc.as_mut() {
                                if let Ok(cand) = Candidate::from_sdp_string(&candidate) {
                                    rtc.rtc.add_remote_candidate(cand);
                                    rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                                }
                            } else {
                                pending_ice.entry(session_id).or_default().push(candidate);
                            }
                        }
                        SignalingMessage::PrivacyPause { paused, .. } => {
                            if let Some(rtc) = active_rtc.as_mut() {
                                rtc.privacy_paused = paused;
                                if !paused {
                                    rtc.needs_keyframe_resend = true;
                                    rtc.has_sent_first_frame = false;
                                }
                            }
                            if let Ok(mut dq) = input_queue.lock() {
                                if dq.len() >= 64 {
                                    dq.pop_front();
                                }
                                dq.push_back(
                                    serde_json::json!({ "kind": "privacy_paused", "paused": paused })
                                        .to_string(),
                                );
                                if !paused {
                                    dq.push_back("{\"kind\":\"request_keyframe\"}".to_string());
                                }
                            }
                            if let Ok(mut s) = state.lock() {
                                s.privacy_paused = paused;
                                s.updated_at_ms = now_unix_ms();
                            }
                        }
                        SignalingMessage::IceRestart { session_id, .. } => {
                            let matches_active = active_rtc
                                .as_ref()
                                .map(|r| r.session_id == session_id)
                                .unwrap_or(false);
                            if matches_active {
                                if let Ok(mut dq) = input_queue.lock() {
                                    if dq.len() >= 64 {
                                        dq.pop_front();
                                    }
                                    dq.push_back("{\"kind\":\"release_all\"}".to_string());
                                }
                                ice_servers = fetch_ice_servers(&base_url, &cfg.auth_token).await;
                                if let Ok(mut s) = state.lock() {
                                    s.state = "recovering".to_string();
                                    s.updated_at_ms = now_unix_ms();
                                }
                            }
                        }
                        SignalingMessage::SessionKick { reason, .. } => {
                            active_rtc = None;
                            has_viewer.store(false, Ordering::Relaxed);
                            audio_queue.clear();
                            set_audio_focus_stream(&stream_id, false, None);
                            sync_audio_demand(false);
                            if let Ok(mut dq) = input_queue.lock() {
                                dq.push_back("{\"kind\":\"release_all\"}".to_string());
                                dq.push_back("{\"kind\":\"display_power\",\"on\":true}".to_string());
                            }
                            if let Ok(mut s) = state.lock() {
                                s.session_id = None;
                                s.pending_confirm = None;
                                s.state = "ready".to_string();
                                s.updated_at_ms = now_unix_ms();
                            }
                            if is_virtual {
                                push_host_signal_event(
                                    serde_json::json!({
                                        "type": "virtual_stop_self",
                                        "stream_id": stream_id,
                                        "reason": reason.unwrap_or_else(|| "viewer_closed".to_string())
                                    })
                                    .to_string(),
                                );
                                stop_permanently = true;
                                break;
                            }
                        }
                        SignalingMessage::SessionRevoked { reason, .. } => {
                            active_rtc = None;
                            has_viewer.store(false, Ordering::Relaxed);
                            audio_queue.clear();
                            set_audio_focus_stream(&stream_id, false, None);
                            sync_audio_demand(false);
                            if let Ok(mut dq) = input_queue.lock() {
                                dq.push_back("{\"kind\":\"release_all\"}".to_string());
                                dq.push_back("{\"kind\":\"display_power\",\"on\":true}".to_string());
                            }
                            if let Ok(mut s) = state.lock() {
                                s.session_id = None;
                                s.pending_confirm = None;
                                s.state = "ready".to_string();
                                s.updated_at_ms = now_unix_ms();
                            }
                            if is_virtual {
                                push_host_signal_event(
                                    serde_json::json!({
                                        "type": "virtual_stop_self",
                                        "stream_id": stream_id,
                                        "reason": if reason.is_empty() { "session_revoked".to_string() } else { reason }
                                    })
                                    .to_string(),
                                );
                                stop_permanently = true;
                                break;
                            }
                        }
                        _ => {}
                    }
                }
            }

            _ = tick.tick(), if active_rtc.is_some() => {
                if let Some(rtc) = active_rtc.as_mut() {
                    // Only resend cached IDR before the first live frame (initial connect / resume).
                    // Never blast a stale IDR mid-stream or it corrupts the decoder DPB ("TV rusak").
                    if rtc.dtls_connected
                        && !rtc.privacy_paused
                        && (rtc.needs_keyframe_resend
                            || (!rtc.has_sent_first_frame
                                && rtc.last_video_sent_at.elapsed() >= Duration::from_millis(500)))
                    {
                        if let (Some(mid), Some(pt)) = (rtc.video_mid, rtc.video_pt) {
                            if let Some(ref cached) = cached_last_idr {
                                let pts_90k = (rtc.started_at.elapsed().as_micros() as u64)
                                    .saturating_mul(90) / 1000;
                                if let Some(writer) = rtc.rtc.writer(mid) {
                                    let mt = MediaTime::new(pts_90k, Frequency::NINETY_KHZ);
                                    let _ = writer.write(pt, Instant::now(), mt, cached.clone());
                                }
                                rtc.needs_keyframe_resend = false;
                                rtc.last_video_sent_at = Instant::now();
                            }
                        }
                    }
                    rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                }
            }

            udp_res = async {
                match active_rtc.as_ref() {
                    Some(rtc) => rtc.udp.recv_from(&mut udp_buf).await,
                    None => std::future::pending().await,
                }
            } => {
                if let (Ok((n, src)), Some(rtc)) = (udp_res, active_rtc.as_mut()) {
                    let dst = pick_matching_local_addr(&rtc.local_candidate_addrs, src.ip());
                    if let Ok(receive) = Receive::new(Protocol::Udp, src, dst, &udp_buf[..n]) {
                        let _ = rtc.rtc.handle_input(Input::Receive(Instant::now(), receive));
                        rtc.drain_outputs(&stream_id, &has_viewer, &input_queue, &state).await;
                    }
                }
            }
        }
        } // end inner select loop

        if !stop_permanently {
            is_reconnect = true;
            if let Ok(mut s) = state.lock() {
                s.state = "reconnecting".to_string();
                s.updated_at_ms = now_unix_ms();
            }
            tokio::select! {
                cmd_opt = cmd_rx.recv() => {
                    match cmd_opt {
                        None | Some(HostCmd::Stop) => break 'reconnect,
                        Some(HostCmd::NetworkChanged { local_ips: new_ips }) => {
                            if !new_ips.is_empty() {
                                local_ips = new_ips;
                            }
                        }
                        Some(_) => {}
                    }
                }
                _ = tokio::time::sleep(Duration::from_secs(reconnect_delay_secs)) => {
                    reconnect_delay_secs = (reconnect_delay_secs * 2).min(15);
                }
            }
        }
    } // end 'reconnect loop
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_buffer_drops_oldest_and_marks_keyframe_needed() {
        let ring = MediaRingBuffer::new(3, true);
        ring.push(vec![1]);
        ring.push(vec![2]);
        ring.push(vec![3]);
        ring.push(vec![4]);
        assert_eq!(ring.len(), 3);
        assert_eq!(ring.dropped_count(), 1);
        assert!(ring.take_needs_keyframe());
        assert!(!ring.take_needs_keyframe());
        assert_eq!(ring.pop(), Some(vec![2]));
        assert_eq!(ring.pop(), Some(vec![3]));
        assert_eq!(ring.pop(), Some(vec![4]));
        assert_eq!(ring.pop(), None);
    }

    #[test]
    fn video_ring_is_gop_safe_and_gates_non_contiguous_frames() {
        let ring = MediaRingBuffer::new(3, true);
        let p1 = pack_video_chunk(100, 0, &[0x00, 0x00, 0x01, 0x41, 0x01]);
        let p2_bad = pack_video_chunk(200, 0, &[0x00, 0x00, 0x01, 0x41, 0x02]);
        let p3_orphan = pack_video_chunk(300, 0, &[0x00, 0x00, 0x01, 0x41, 0x03]);
        let cfg = pack_video_chunk(350, VIDEO_FLAG_CODEC_CONFIG, &[0x00, 0x00, 0x01, 0x67, 0x42]);
        let idr = pack_video_chunk(400, VIDEO_FLAG_KEYFRAME, &[0x00, 0x00, 0x01, 0x65, 0x88]);
        let p4 = pack_video_chunk(500, 0, &[0x00, 0x00, 0x01, 0x41, 0x04]);

        // Normal P-frame accepted
        assert!(!ring.push_video_frame(p1.clone(), false, false, true));
        assert_eq!(ring.len(), 1);

        // Non-contiguous P-frame dropped and activates IDR gate
        assert!(ring.push_video_frame(p2_bad, false, false, false));
        assert_eq!(ring.len(), 1);
        assert_eq!(ring.dropped_count(), 1);

        // Subsequent orphan P-frame dropped while awaiting IDR
        assert!(ring.push_video_frame(p3_orphan, false, false, true));
        assert_eq!(ring.len(), 1);
        assert_eq!(ring.dropped_count(), 2);

        // Standalone SPS/PPS config accepted while still awaiting IDR
        assert!(ring.push_video_frame(cfg.clone(), false, true, true));
        assert_eq!(ring.len(), 2);

        // IDR clears stale P-frame, preserves standalone SPS/PPS, and unlocks gate
        assert!(!ring.push_video_frame(idr.clone(), true, false, true));
        assert_eq!(ring.len(), 2);
        assert_eq!(ring.pop(), Some(cfg));
        assert_eq!(ring.pop(), Some(idr));

        // Normal P-frames flow again; overflow flushes whole GOP and re-gates
        assert!(!ring.push_video_frame(p4.clone(), false, false, true));
        assert!(!ring.push_video_frame(p4.clone(), false, false, true));
        assert!(!ring.push_video_frame(p4.clone(), false, false, true));
        assert!(ring.push_video_frame(p4.clone(), false, false, true));
        assert_eq!(ring.len(), 0);
        assert!(ring.take_needs_keyframe());
    }

    #[test]
    fn h264_annex_b_detects_sps_pps_and_idr_flags() {
        let sps_pps_idr = vec![
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F,
            0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84,
        ];
        let flags = inspect_h264_nal_flags(&sps_pps_idr);
        assert_ne!(flags & VIDEO_FLAG_CODEC_CONFIG, 0);
        assert_ne!(flags & VIDEO_FLAG_KEYFRAME, 0);

        let p_frame = vec![0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x24];
        assert_eq!(inspect_h264_nal_flags(&p_frame), 0);
    }

    #[test]
    fn packed_media_chunks_encode_big_endian_headers() {
        let v = pack_video_chunk(0x0102_0304_0506_0708, VIDEO_FLAG_KEYFRAME, &[0xAA, 0xBB]);
        assert_eq!(v.len(), 14);
        assert_eq!(u64::from_be_bytes(v[0..8].try_into().unwrap()), 0x0102_0304_0506_0708);
        assert_eq!(u32::from_be_bytes(v[8..12].try_into().unwrap()), VIDEO_FLAG_KEYFRAME);
        assert_eq!(&v[12..], &[0xAA, 0xBB]);

        let a = pack_audio_chunk(42_000, &[0x11, 0x22, 0x33]);
        assert_eq!(a.len(), 11);
        assert_eq!(u64::from_be_bytes(a[0..8].try_into().unwrap()), 42_000);
        assert_eq!(&a[8..], &[0x11, 0x22, 0x33]);
    }

    #[test]
    fn route_tier_classifies_lan_zerotier_p2p_and_relay() {
        let lan_a: IpAddr = "192.168.50.10".parse().unwrap();
        let lan_b: IpAddr = "192.168.50.25".parse().unwrap();
        let zt_a: IpAddr = "100.64.10.5".parse().unwrap();
        let wan_b: IpAddr = "198.51.100.20".parse().unwrap();

        assert_eq!(classify_route_tier(lan_a, lan_b, false), RouteTier::Lan);
        assert_eq!(classify_route_tier(lan_a, lan_b, true), RouteTier::Relay);
        assert_eq!(classify_route_tier(zt_a, wan_b, false), RouteTier::P2p);
    }

    #[test]
    fn stun_xor_mapped_addr_round_trip() {
        let tx_id = [9u8, 8, 7, 6, 5, 4, 3, 2, 1, 0, 11, 12];
        let req = build_stun_binding_request(tx_id);
        assert_eq!(req.len(), 20);
        let target_ip: Ipv4Addr = "192.0.2.44".parse().unwrap();
        let target_port: u16 = 45123;
        let mut resp = Vec::with_capacity(32);
        resp.extend_from_slice(&STUN_BINDING_RESPONSE.to_be_bytes());
        resp.extend_from_slice(&12u16.to_be_bytes());
        resp.extend_from_slice(&STUN_MAGIC_COOKIE.to_be_bytes());
        resp.extend_from_slice(&tx_id);
        resp.extend_from_slice(&STUN_ATTR_XOR_MAPPED_ADDRESS.to_be_bytes());
        resp.extend_from_slice(&8u16.to_be_bytes());
        resp.push(0);
        resp.push(0x01);
        resp.extend_from_slice(&(target_port ^ ((STUN_MAGIC_COOKIE >> 16) as u16)).to_be_bytes());
        resp.extend_from_slice(&(u32::from(target_ip) ^ STUN_MAGIC_COOKIE).to_be_bytes());

        let parsed = parse_stun_xor_mapped_addr(&resp, &tx_id).expect("stun parsed");
        assert_eq!(parsed, SocketAddr::new(IpAddr::V4(target_ip), target_port));
    }

    #[test]
    fn ws_url_builder_converts_scheme_and_appends_query() {
        let url = http_to_ws_url("https://nas.example.com:8443/", "tok123", "and_1", "Pixel")
            .expect("valid ws url");
        assert!(url.starts_with("wss://nas.example.com:8443/api/v1/screen-stream/ws?"));
        assert!(url.contains("token=tok123"));
        assert!(url.contains("platform=android"));
        assert!(url.contains("role=client"));
    }

    #[test]
    fn opus_packet_samples_48khz_decodes_rfc6716_toc_durations() {
        assert_eq!(opus_packet_samples_48khz(&[]), 960);
        assert_eq!(opus_packet_samples_48khz(&[11 << 3]), 2880); // SILK WB 60ms
        assert_eq!(opus_packet_samples_48khz(&[10 << 3]), 1920); // SILK WB 40ms
        assert_eq!(opus_packet_samples_48khz(&[14 << 3]), 480);  // Hybrid FB 10ms
        assert_eq!(opus_packet_samples_48khz(&[15 << 3]), 960);  // Hybrid FB 20ms
        assert_eq!(opus_packet_samples_48khz(&[28 << 3]), 120);  // CELT FB 2.5ms
        assert_eq!(opus_packet_samples_48khz(&[29 << 3]), 240);  // CELT FB 5ms
        assert_eq!(opus_packet_samples_48khz(&[31 << 3]), 960);  // CELT FB 20ms
        assert_eq!(opus_packet_samples_48khz(&[(31 << 3) | 1]), 1920); // 2 x 20ms
        assert_eq!(opus_packet_samples_48khz(&[(10 << 3) | 3, 3]), 5760); // 3 x 40ms
        assert_eq!(opus_packet_samples_48khz(&[(11 << 3) | 3, 5]), 5760); // clamped 120ms max
    }

    #[test]
    fn host_video_queue_bounds_frames_and_preserves_sps_pps_and_idr() {
        let q = HostVideoQueue::new(3);
        let sps_pps = vec![0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE];
        let idr = vec![0, 0, 0, 1, 0x65, 0x88, 0x84];
        let p_frame = vec![0, 0, 0, 1, 0x41, 0x9A, 0x24];
        q.push(sps_pps.clone(), false);
        assert_eq!(q.len(), 0);
        assert_eq!(q.latest_sps_pps(), Some(sps_pps.clone()));
        q.push(idr.clone(), true);
        q.push(p_frame.clone(), false);
        q.push(p_frame.clone(), false);
        q.push(p_frame.clone(), false);
        assert_eq!(q.len(), 3);
        assert_eq!(q.dropped_count(), 1);
        let (first, cfg) = q.try_pop().expect("first frame");
        assert!(first.is_keyframe, "IDR must be preserved when dropping oldest P-frame");
        assert_eq!(cfg, Some(sps_pps));
    }

    #[test]
    fn host_audio_queue_drops_oldest_at_capacity() {
        let q = HostAudioQueue::new(2);
        q.push(vec![1]);
        q.push(vec![2]);
        q.push(vec![3]);
        assert_eq!(q.len(), 2);
        assert_eq!(q.dropped_count(), 1);
        assert_eq!(q.try_pop(), Some(vec![2]));
        assert_eq!(q.try_pop(), Some(vec![3]));
        assert_eq!(q.try_pop(), None);
    }

    #[test]
    fn multi_stream_helpers_sanitize_ids_and_default_virtual_audio_off() {
        assert_eq!(sanitize_stream_id("  app/com.wa*1  "), "appcomwa1");
        assert_eq!(sanitize_stream_id("!!!"), "main");
        assert_eq!(effective_host_device_id("and_host_1", "main"), "and_host_1");
        let vid = effective_host_device_id("and_host_1", "app_wa");
        assert_eq!(vid, "and_host_1_s_app_wa");
        let long_id = effective_host_device_id(&"x".repeat(90), &"a".repeat(40));
        assert!(long_id.len() <= 80);

        let main_cfg: ScreenHostConfig = serde_json::from_str(
            r#"{"authToken":"t","deviceId":"d","displayMode":"main"}"#,
        )
        .unwrap();
        assert!(main_cfg.effective_audio_enabled());

        let virt_cfg: ScreenHostConfig = serde_json::from_str(
            r#"{"authToken":"t","deviceId":"d","streamId":"app_wa","displayMode":"virtual"}"#,
        )
        .unwrap();
        assert!(!virt_cfg.effective_audio_enabled());
    }

    #[test]
    fn clamp_virtual_display_size_enforces_bounds_and_even_pixels() {
        assert_eq!(clamp_virtual_display_size(0, 800), None);
        assert_eq!(clamp_virtual_display_size(720, -1), None);
        assert_eq!(clamp_virtual_display_size(120, 3000), Some((320, 1920)));
        assert_eq!(clamp_virtual_display_size(721, 1279), Some((720, 1278)));
    }
}
