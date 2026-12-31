use super::{active, Config};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use clap::Subcommand;
use cliprelay_protocol::{
    derive_key_bytes,
    lan2::{
        decode_header, decode_hex16, encode_header, random_nonce12, Handshake, SessionCipher,
        ACK_OK, DEFAULT_BLOCK_SIZE, FRAME_DATA, FRAME_EOF, FRAME_ERR, FRAME_HEADER_LEN,
        HANDSHAKE_LEN, MAGIC, MAX_ERR_PAYLOAD, TAG_LEN,
    },
    random_id, ClipPayload, Crypto,
};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs::{File, OpenOptions},
    io::{BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread::{self, sleep},
    time::{Duration, Instant},
};

type Res<T> = Result<T, Box<dyn std::error::Error>>;
const BLOCK: u64 = DEFAULT_BLOCK_SIZE as u64;
const IO_BUF: usize = 512 * 1024;
const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(30);
const PROGRESS_INTERVAL: Duration = Duration::from_millis(100);
const SOCKET_BUF_BYTES: i32 = 1024 * 1024;

#[derive(Subcommand, Debug, Clone)]
pub enum Action {
    Pending,
    List,
    Report,
    Send {
        to: String,
        path: PathBuf,
        #[arg(long)]
        progress: bool,
    },
    Receive {
        id: String,
        route: String,
        path: PathBuf,
        #[arg(long)]
        progress: bool,
    },
    Cancel {
        id: String,
    },
}

struct ProgressReporter {
    enabled: bool,
    last_emit: Instant,
    started: Instant,
}

impl ProgressReporter {
    fn new(enabled: bool) -> Self {
        let now = Instant::now();
        Self {
            enabled,
            last_emit: now - PROGRESS_INTERVAL,
            started: now,
        }
    }

    fn reset_timer(&mut self) {
        self.started = Instant::now();
        self.last_emit = self.started - PROGRESS_INTERVAL;
    }

    fn emit(&mut self, phase: &str, route: &str, bytes: u64, total: u64, detail: &str) {
        if !self.enabled {
            return;
        }
        self.last_emit = Instant::now();
        let elapsed = self.started.elapsed().as_secs_f64();
        let bps = if elapsed > 0.05 && bytes > 0 {
            (bytes as f64 / elapsed) as u64
        } else {
            0
        };
        let eta_s = if bps > 0 && total > bytes {
            ((total - bytes) as f64 / bps as f64).ceil() as u64
        } else {
            0
        };
        let line = json!({
            "phase": phase,
            "route": route,
            "bytes": bytes,
            "total": total,
            "bps": bps,
            "eta_s": eta_s,
            "detail": detail,
        });
        let _ = writeln!(std::io::stderr(), "CLIPRELAY_PROGRESS:{line}");
        let _ = std::io::stderr().flush();
    }

    fn emit_throttled(&mut self, phase: &str, route: &str, bytes: u64, total: u64, detail: &str) {
        if !self.enabled {
            return;
        }
        if bytes >= total || self.last_emit.elapsed() >= PROGRESS_INTERVAL {
            self.emit(phase, route, bytes, total, detail);
        }
    }
}

struct Session<'a> {
    http: ureq::Agent,
    url: String,
    token: &'a str,
    me: &'a str,
    key: Crypto,
    raw_key: [u8; 32],
}

fn field<'a>(v: &'a Value, k: &str) -> Res<&'a str> {
    v[k].as_str().ok_or_else(|| "Missing field".into())
}

fn tune_stream(stream: &TcpStream) {
    let _ = stream.set_nodelay(true);
    #[cfg(unix)]
    {
        use std::os::unix::io::AsRawFd;
        let fd = stream.as_raw_fd();
        let val = SOCKET_BUF_BYTES;
        unsafe {
            libc::setsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_SNDBUF,
                (&val as *const i32).cast(),
                std::mem::size_of::<i32>() as libc::socklen_t,
            );
            libc::setsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_RCVBUF,
                (&val as *const i32).cast(),
                std::mem::size_of::<i32>() as libc::socklen_t,
            );
        }
    }
}

fn wait_readable(listener: &TcpListener, timeout: Duration) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::io::AsRawFd;
        let mut pfd = libc::pollfd {
            fd: listener.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        let ms = timeout.as_millis().clamp(1, i32::MAX as u128) as i32;
        let rc = unsafe { libc::poll(&mut pfd, 1, ms) };
        rc > 0 && (pfd.revents & libc::POLLIN) != 0
    }
    #[cfg(not(unix))]
    {
        let _ = listener;
        sleep(timeout.min(Duration::from_millis(25)));
        true
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn hash_file(file: &mut File) -> Res<String> {
    file.seek(SeekFrom::Start(0))?;
    let mut digest = Sha256::new();
    let mut buf = vec![0u8; IO_BUF];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        digest.update(&buf[..n]);
    }
    file.seek(SeekFrom::Start(0))?;
    Ok(format!("{:x}", digest.finalize()))
}

fn heartbeat_status(http: &ureq::Agent, url: &str, token: &str, id: &str) -> Result<Value, ()> {
    let r = http
        .post(url)
        .set("Authorization", &format!("Bearer {token}"))
        .send_json(json!({"op":"status","id":id}))
        .map_err(|_| ())?;
    serde_json::from_reader(r.into_reader().take(4096)).map_err(|_| ())
}

static CANCEL_REQUESTED: AtomicBool = AtomicBool::new(false);

#[cfg(unix)]
extern "C" fn handle_cancel_signal(_: libc::c_int) {
    CANCEL_REQUESTED.store(true, Ordering::SeqCst);
}

#[cfg(unix)]
fn install_cancel_handlers() {
    CANCEL_REQUESTED.store(false, Ordering::SeqCst);
    unsafe {
        libc::signal(
            libc::SIGTERM,
            handle_cancel_signal as *const () as libc::sighandler_t,
        );
        libc::signal(
            libc::SIGINT,
            handle_cancel_signal as *const () as libc::sighandler_t,
        );
    }
}

#[cfg(not(unix))]
fn install_cancel_handlers() {
    CANCEL_REQUESTED.store(false, Ordering::SeqCst);
}

fn cancelled() -> bool {
    CANCEL_REQUESTED.load(Ordering::Relaxed)
}

fn read_exact_cancelable<R: Read>(
    reader: &mut R,
    buf: &mut [u8],
    idle_timeout: Duration,
    cancel_flag: &AtomicBool,
) -> Res<()> {
    let mut pos = 0;
    let mut last_data = Instant::now();
    while pos < buf.len() {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("已取消传输".into());
        }
        match reader.read(&mut buf[pos..]) {
            Ok(0) => return Err("局域网连接中断".into()),
            Ok(n) => {
                pos += n;
                last_data = Instant::now();
            }
            Err(e)
                if e.kind() == std::io::ErrorKind::Interrupted
                    || e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                if last_data.elapsed() >= idle_timeout {
                    return Err("等待局域网数据超时".into());
                }
            }
            Err(e) => return Err(format!("局域网读取失败：{e}").into()),
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn send_lan2_stream(
    stream: &mut TcpStream,
    file: &mut File,
    size: u64,
    raw_key: &[u8; 32],
    id_hex: &str,
    from_hex: &str,
    to_hex: &str,
    cap_raw: [u8; 16],
    hs: Handshake,
    progress: &mut ProgressReporter,
) -> Res<()> {
    let id = decode_hex16(id_hex).ok_or("无效传输 ID")?;
    let from = decode_hex16(from_hex).ok_or("无效发送方 ID")?;
    let to = decode_hex16(to_hex).ok_or("无效接收方 ID")?;

    let block_size = hs.block_size as u64;
    let total_blocks = size.div_ceil(block_size);
    if hs.start_block > total_blocks
        || (!size.is_multiple_of(block_size) && hs.start_block == total_blocks)
    {
        return Err("断点偏移超出文件大小".into());
    }

    let cipher = SessionCipher::new(raw_key, id, from, to, &cap_raw, &hs.client_nonce);
    let mut writer = BufWriter::with_capacity(IO_BUF, stream.try_clone()?);
    let mut plain = vec![0u8; hs.block_size as usize];
    let mut offset = hs.start_block * block_size;
    file.seek(SeekFrom::Start(offset))?;
    progress.reset_timer();
    progress.emit("transfer", "lan2", offset, size, "正在局域网加密发送");

    let mut seq: u64 = 0;
    while offset < size {
        if cancelled() {
            return Err("已取消发送".into());
        }
        let want = (hs.block_size as u64).min(size - offset) as usize;
        file.read_exact(&mut plain[..want])?;
        let block_index = hs.start_block + seq;
        let ct = cipher.seal(FRAME_DATA, seq, block_index, &plain[..want])?;
        let hdr = encode_header(FRAME_DATA, seq, ct.len() as u32);
        writer.write_all(&hdr)?;
        writer.write_all(&ct)?;
        offset += want as u64;
        seq += 1;
        progress.emit_throttled("transfer", "lan2", offset, size, "正在局域网加密发送");
    }

    let eof_ct = cipher.seal(FRAME_EOF, seq, total_blocks, &[])?;
    let eof_hdr = encode_header(FRAME_EOF, seq, eof_ct.len() as u32);
    writer.write_all(&eof_hdr)?;
    writer.write_all(&eof_ct)?;
    writer.flush()?;
    drop(writer);

    progress.emit("verify", "lan2", size, size, "等待对方校验与保存完成");
    stream.set_read_timeout(Some(Duration::from_millis(500)))?;
    let mut ack = [0u8; 1];
    let ack_budget = ack_wait_budget(size);
    match read_exact_cancelable(stream, &mut ack, ack_budget, &CANCEL_REQUESTED) {
        Ok(()) if ack[0] == ACK_OK => {
            progress.emit("done", "lan2", size, size, "局域网发送完成");
            Ok(())
        }
        Ok(()) => Err("对端返回异常确认字节".into()),
        Err(e) => Err(format!("ACK_PENDING:{e}").into()),
    }
}

/// Computes a bounded ACK wait budget proportional to file size for slow final saves.
/// Base 30 s + 1 s per 8 MiB, clamped to [30 s, 180 s].
fn ack_wait_budget(size: u64) -> Duration {
    let extra_s = size / (8 * 1024 * 1024);
    Duration::from_secs(30u64.saturating_add(extra_s).min(180))
}

#[allow(clippy::too_many_arguments)]
fn receive_lan2_stream(
    stream: &mut TcpStream,
    file: &mut File,
    hash: &mut Sha256,
    size: u64,
    start_block: u64,
    raw_key: &[u8; 32],
    id_hex: &str,
    from_hex: &str,
    to_hex: &str,
    cap_hex: &str,
    progress: &mut ProgressReporter,
) -> Res<()> {
    receive_lan2_stream_inner(
        stream,
        file,
        hash,
        size,
        start_block,
        raw_key,
        id_hex,
        from_hex,
        to_hex,
        cap_hex,
        progress,
        &CANCEL_REQUESTED,
    )
}

#[allow(clippy::too_many_arguments)]
fn receive_lan2_stream_inner(
    stream: &mut TcpStream,
    file: &mut File,
    hash: &mut Sha256,
    size: u64,
    start_block: u64,
    raw_key: &[u8; 32],
    id_hex: &str,
    from_hex: &str,
    to_hex: &str,
    cap_hex: &str,
    progress: &mut ProgressReporter,
    cancel_flag: &AtomicBool,
) -> Res<()> {
    tune_stream(stream);
    stream.set_read_timeout(Some(Duration::from_millis(500)))?;
    stream.set_write_timeout(Some(Duration::from_secs(10)))?;

    let id = decode_hex16(id_hex).ok_or("无效传输 ID")?;
    let from = decode_hex16(from_hex).ok_or("无效发送方 ID")?;
    let to = decode_hex16(to_hex).ok_or("无效接收方 ID")?;
    let cap = decode_hex16(cap_hex).ok_or("无效直连口令")?;
    let client_nonce = random_nonce12();

    let hs = Handshake {
        cap,
        start_block,
        block_size: DEFAULT_BLOCK_SIZE as u32,
        client_nonce,
    };
    stream.write_all(&hs.encode())?;
    stream.flush()?;

    let cipher = SessionCipher::new(raw_key, id, from, to, &cap, &client_nonce);
    let mut reader = BufReader::with_capacity(IO_BUF, stream.try_clone()?);
    let mut writer = BufWriter::with_capacity(IO_BUF, file.try_clone()?);
    let mut ct_buf = Vec::with_capacity(DEFAULT_BLOCK_SIZE + TAG_LEN);

    let mut received = start_block * BLOCK;
    let total_blocks = size.div_ceil(BLOCK);
    let mut expected_seq: u64 = 0;

    progress.reset_timer();
    progress.emit("transfer", "lan2", received, size, "正在局域网加密接收");

    let idle_timeout = Duration::from_secs(15);
    loop {
        if cancel_flag.load(Ordering::Relaxed) {
            return Err("已取消接收".into());
        }
        let mut hdr = [0u8; FRAME_HEADER_LEN];
        read_exact_cancelable(&mut reader, &mut hdr, idle_timeout, cancel_flag).map_err(|e| {
            if cancel_flag.load(Ordering::Relaxed) {
                "已取消接收".to_string()
            } else {
                format!("局域网连接中断：{e}")
            }
        })?;
        let (tag, seq, ct_len) = decode_header(&hdr);
        if seq != expected_seq {
            return Err("局域网数据帧序号异常".into());
        }
        let ct_len_usize = ct_len as usize;
        match tag {
            FRAME_DATA => {
                if !(TAG_LEN..=DEFAULT_BLOCK_SIZE + TAG_LEN).contains(&ct_len_usize) {
                    return Err("局域网数据块长度超出限制".into());
                }
                ct_buf.resize(ct_len_usize, 0);
                read_exact_cancelable(&mut reader, &mut ct_buf, idle_timeout, cancel_flag)
                    .map_err(|e| {
                        if cancel_flag.load(Ordering::Relaxed) {
                            "已取消接收".to_string()
                        } else {
                            format!("读取局域网数据块失败：{e}")
                        }
                    })?;
                if cancel_flag.load(Ordering::Relaxed) {
                    return Err("已取消接收".into());
                }
                let block_index = start_block + seq;
                let plain = cipher
                    .open(FRAME_DATA, seq, block_index, &ct_buf)
                    .map_err(|_| "局域网数据块解密或校验失败")?;
                let want = BLOCK.min(size.saturating_sub(received)) as usize;
                if plain.len() != want {
                    return Err("局域网数据块大小与文件不匹配".into());
                }
                writer.write_all(&plain)?;
                hash.update(&plain);
                received += plain.len() as u64;
                expected_seq += 1;
                progress.emit_throttled("transfer", "lan2", received, size, "正在局域网加密接收");
            }
            FRAME_EOF => {
                if ct_len_usize != TAG_LEN {
                    return Err("局域网结束帧长度无效".into());
                }
                ct_buf.resize(TAG_LEN, 0);
                read_exact_cancelable(&mut reader, &mut ct_buf, idle_timeout, cancel_flag)?;
                let plain = cipher
                    .open(FRAME_EOF, seq, total_blocks, &ct_buf)
                    .map_err(|_| "局域网结束帧校验失败")?;
                if !plain.is_empty() || received != size {
                    return Err("接收字节数与原文件不一致".into());
                }
                writer.flush()?;
                return Ok(());
            }
            FRAME_ERR => {
                if !(TAG_LEN..=MAX_ERR_PAYLOAD + TAG_LEN).contains(&ct_len_usize) {
                    return Err("发送端报告传输错误".into());
                }
                ct_buf.resize(ct_len_usize, 0);
                read_exact_cancelable(&mut reader, &mut ct_buf, idle_timeout, cancel_flag)?;
                let plain = cipher.open(FRAME_ERR, seq, total_blocks, &ct_buf)?;
                let msg = String::from_utf8_lossy(&plain);
                return Err(format!("发送端中断传输：{msg}").into());
            }
            _ => return Err("收到未知局域网帧类型".into()),
        }
    }
}

impl Session<'_> {
    fn request(&self, v: Value) -> Res<Value> {
        let r = self
            .http
            .post(&self.url)
            .set("Authorization", &format!("Bearer {}", self.token))
            .send_json(v)
            .map_err(|_| "中转服务不可用、请求已过期或被拒绝")?;
        Ok(serde_json::from_reader(r.into_reader().take(3_000_000))?)
    }

    fn seal(&self, v: Value) -> Res<String> {
        Ok(serde_json::to_string(
            &self.key.seal(&ClipPayload::Text { t: v.to_string() })?,
        )?)
    }

    fn open(&self, s: &str) -> Res<Value> {
        let ClipPayload::Text { t } = self.key.open(&serde_json::from_str(s)?)? else {
            return Err("Invalid block".into());
        };
        Ok(serde_json::from_str(&t)?)
    }

    fn inbox(&self) -> Res<Vec<Value>> {
        let result = self.request(json!({"op":"list"}))?;
        let mut out = vec![];
        for item in result["items"].as_array().ok_or("Invalid list")? {
            let Ok(mut v) = self.open(field(item, "meta")?) else {
                continue;
            };
            if ["id", "from", "to"].iter().all(|k| v[*k] == item[*k]) && v["index"] == -1 {
                v["route"] = item["route"].clone();
                out.push(v)
            }
        }
        Ok(out)
    }

    fn send(&self, mut v: Value, path: &Path, progress: &mut ProgressReporter) -> Res<()> {
        let mut file = File::open(path)?;
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err("只能发送普通文件".into());
        }
        let size = meta.len();
        progress.emit("prep", "", 0, size, "正在校验原文件…");
        let sha = hash_file(&mut file)?;
        let id = field(&v, "id")?.to_owned();
        let to = field(&v, "to")?.to_owned();
        let cap = random_id();
        let cap_raw = decode_hex16(&cap).ok_or("Internal cap error")?;

        let lan = listener().ok();
        if let Some(l) = &lan {
            v["host"] = json!(l.local_addr()?.ip().to_string());
            v["port"] = json!(l.local_addr()?.port());
            v["cap"] = json!(cap);
            v["lan2"] = json!(1);
        }
        v["name"] = json!(path
            .file_name()
            .ok_or("Missing filename")?
            .to_string_lossy());
        v["size"] = json!(size);
        v["sha"] = json!(sha);
        self.request(json!({"op":"offer","id":id,"to":v["to"],"meta":self.seal(v.clone())?}))?;
        progress.emit("wait", "", 0, size, "等待对方确认接收…");

        // Phase 1: wait for recipient to choose lan or relay.
        // Prefer local agent long-poll (instant wakeup on directed transfer_event),
        // falling back seamlessly to 650 ms polling when agent is offline or legacy.
        let wait_start = Instant::now();
        let local_agent = LocalTransferEvents::connect();
        let mut last_seq = local_agent.as_ref().and_then(|a| a.current_seq());
        let route = loop {
            if cancelled() {
                let _ = self.request(json!({"op":"cancel","id":id}));
                return Err("已取消发送".into());
            }
            if wait_start.elapsed() >= Duration::from_secs(600) {
                let _ = self.request(json!({"op":"cancel","id":id}));
                return Err("等待对方确认超时".into());
            }
            let s = self.request(json!({"op":"status","id":id}))?;
            if s["done"] == true {
                progress.emit("done", "", size, size, "对方已完成接收");
                return Ok(());
            }
            match s["route"].as_str().unwrap_or("") {
                "lan" => break "lan",
                "relay" => break "relay",
                _ => {
                    if let (Some(agent), Some(seq)) = (local_agent.as_ref(), last_seq) {
                        match agent.wait_for_id(&id, seq, 1000) {
                            Ok(next_seq) => last_seq = Some(next_seq),
                            Err(_) => {
                                last_seq = None;
                                sleep(Duration::from_millis(650));
                            }
                        }
                    } else {
                        sleep(Duration::from_millis(650));
                    }
                }
            }
        };

        if route == "lan" {
            let l = lan.as_ref().ok_or("本机局域网监听不可用")?;
            let stop_hb = Arc::new(AtomicBool::new(false));
            let remote_done = Arc::new(AtomicBool::new(false));
            let remote_gone = Arc::new(AtomicBool::new(false));
            let hb_http = ureq::AgentBuilder::new()
                .timeout(Duration::from_secs(3))
                .redirects(0)
                .build();
            let hb_url = self.url.clone();
            let hb_token = self.token.to_owned();
            let hb_id = id.clone();
            let hb_stop = stop_hb.clone();
            let hb_done = remote_done.clone();
            let hb_gone = remote_gone.clone();
            let hb_handle = thread::spawn(move || {
                let mut last_ping = Instant::now();
                while !hb_stop.load(Ordering::Relaxed) {
                    sleep(Duration::from_millis(250));
                    if hb_stop.load(Ordering::Relaxed) {
                        break;
                    }
                    if last_ping.elapsed() >= HEARTBEAT_INTERVAL {
                        last_ping = Instant::now();
                        match heartbeat_status(&hb_http, &hb_url, &hb_token, &hb_id) {
                            Ok(st) => {
                                if st["done"] == true {
                                    hb_done.store(true, Ordering::Relaxed);
                                    break;
                                }
                                if st["route"] != "lan" {
                                    hb_gone.store(true, Ordering::Relaxed);
                                    break;
                                }
                            }
                            Err(()) => {
                                // Only fail if server explicitly invalidated on next cycle.
                            }
                        }
                    }
                }
            });

            let result = self.serve_lan(
                l,
                &mut file,
                size,
                &id,
                &to,
                &cap,
                cap_raw,
                &remote_done,
                &remote_gone,
                progress,
            );
            stop_hb.store(true, Ordering::Relaxed);
            let _ = hb_handle.join();
            if result.is_err() && !remote_done.load(Ordering::Relaxed) {
                let _ = self.request(json!({"op":"cancel","id":id}));
            }
            return result;
        }

        // Phase 2b: legacy relay route (unchanged wire format for server v0.2.13+).
        progress.reset_timer();
        progress.emit("transfer", "relay", 0, size, "正在通过公网中转发送");
        let mut last = Instant::now();
        let mut sent_buf = vec![0u8; BLOCK as usize];
        while last.elapsed() < Duration::from_secs(600) {
            if cancelled() {
                let _ = self.request(json!({"op":"cancel","id":id}));
                return Err("已取消发送".into());
            }
            let s = self.request(json!({"op":"status","id":id}))?;
            if s["done"] == true {
                progress.emit("done", "relay", size, size, "中转发送完成");
                return Ok(());
            }
            if s["route"] != "relay" || s["ready"] != true {
                sleep(Duration::from_millis(80));
                continue;
            }
            let index = s["index"].as_u64().ok_or("Invalid offset")?;
            if index >= size.div_ceil(BLOCK) {
                sleep(Duration::from_millis(100));
                continue;
            }
            let want = BLOCK.min(size - index * BLOCK) as usize;
            file.seek(SeekFrom::Start(index * BLOCK))?;
            file.read_exact(&mut sent_buf[..want])?;
            let data = self.seal(
                json!({"id":id,"from":self.me,"to":to,"index":index,"data":B64.encode(&sent_buf[..want])}),
            )?;
            self.request(json!({"op":"put","id":id,"index":index,"data":data}))?;
            let done_bytes = (index * BLOCK + want as u64).min(size);
            progress.emit_throttled(
                "transfer",
                "relay",
                done_bytes,
                size,
                "正在通过公网中转发送",
            );
            last = Instant::now();
        }
        let _ = self.request(json!({"op":"cancel","id":id}));
        Err("中转发送超时".into())
    }

    #[allow(clippy::too_many_arguments)]
    fn serve_lan(
        &self,
        listener: &TcpListener,
        file: &mut File,
        size: u64,
        id: &str,
        to: &str,
        cap: &str,
        cap_raw: [u8; 16],
        remote_done: &AtomicBool,
        remote_gone: &AtomicBool,
        progress: &mut ProgressReporter,
    ) -> Res<()> {
        let mut last_activity = Instant::now();
        let mut v1_buf = vec![0u8; BLOCK as usize];
        let mut v1_started = false;
        let mut bad_handshakes = 0u32;
        while last_activity.elapsed() < Duration::from_secs(600) {
            if cancelled() {
                return Err("已取消发送".into());
            }
            if remote_done.load(Ordering::Relaxed) {
                progress.emit("done", "lan", size, size, "局域网发送完成");
                return Ok(());
            }
            if remote_gone.load(Ordering::Relaxed) {
                return Err("对方已取消或连接已失效".into());
            }
            if !wait_readable(listener, Duration::from_millis(250)) {
                continue;
            }
            let Ok((mut stream, _)) = listener.accept() else {
                continue;
            };
            stream.set_nonblocking(false)?;
            tune_stream(&stream);
            stream.set_read_timeout(Some(Duration::from_secs(5)))?;
            stream.set_write_timeout(Some(Duration::from_secs(15)))?;

            let mut first4 = [0u8; 4];
            if stream.read_exact(&mut first4).is_err() {
                continue;
            }

            if &first4 == MAGIC {
                let mut rest = [0u8; HANDSHAKE_LEN - 4];
                if stream.read_exact(&mut rest).is_err() {
                    bad_handshakes += 1;
                    if bad_handshakes >= 16 {
                        return Err("局域网收到过多无效连接".into());
                    }
                    continue;
                }
                let Some(hs) = Handshake::decode_body(&rest) else {
                    bad_handshakes += 1;
                    if bad_handshakes >= 16 {
                        return Err("局域网收到过多无效连接".into());
                    }
                    continue;
                };
                if !constant_time_eq(&hs.cap, &cap_raw) {
                    bad_handshakes += 1;
                    if bad_handshakes >= 16 {
                        return Err("局域网收到过多未授权连接".into());
                    }
                    continue;
                }
                match send_lan2_stream(
                    &mut stream,
                    file,
                    size,
                    &self.raw_key,
                    id,
                    self.me,
                    to,
                    cap_raw,
                    hs,
                    progress,
                ) {
                    Ok(()) => return Ok(()),
                    Err(e) => {
                        let msg = e.to_string();
                        if msg.starts_with("ACK_PENDING:") {
                            // Do not auto-resend or falsely declare failure before checking relay state.
                            if let Ok(st) = self.request(json!({"op":"status","id":id})) {
                                if st["done"] == true {
                                    progress.emit(
                                        "done",
                                        "lan2",
                                        size,
                                        size,
                                        "对方已完成接收并保存",
                                    );
                                    return Ok(());
                                }
                            }
                            return Err(
                                "未收到对端最终保存确认，请先确认对方是否已收到文件，避免重复发送"
                                    .into(),
                            );
                        }
                        return Err(e);
                    }
                }
            }

            // Legacy v1 single-block ASCII line protocol: "<cap> <index>\n"
            let mut tail = String::new();
            if BufReader::new((&mut stream).take(100))
                .read_line(&mut tail)
                .is_err()
            {
                continue;
            }
            let mut line_bytes = first4.to_vec();
            line_bytes.extend_from_slice(tail.as_bytes());
            let Ok(line) = std::str::from_utf8(&line_bytes) else {
                continue;
            };
            let Some(index) = line
                .trim()
                .strip_prefix(&format!("{cap} "))
                .and_then(|s| s.parse::<u64>().ok())
            else {
                continue;
            };
            if index >= size.div_ceil(BLOCK) {
                continue;
            }
            if !v1_started {
                v1_started = true;
                progress.reset_timer();
            }
            let want = BLOCK.min(size - index * BLOCK) as usize;
            file.seek(SeekFrom::Start(index * BLOCK))?;
            file.read_exact(&mut v1_buf[..want])?;
            let data = self.seal(
                json!({"id":id,"from":self.me,"to":to,"index":index,"data":B64.encode(&v1_buf[..want])}),
            )?;
            let _ = writeln!(stream, "{data}");
            let _ = stream.flush();
            last_activity = Instant::now();
            let done_bytes = (index * BLOCK + want as u64).min(size);
            progress.emit_throttled(
                "transfer",
                "lan",
                done_bytes,
                size,
                "正在局域网兼容发送（旧版对端）",
            );
            if done_bytes == size {
                // Brief wait for done signal; heartbeat also checks it.
                progress.emit("verify", "lan", size, size, "等待对端校验完成");
            }
        }
        Err("局域网发送超时".into())
    }

    fn receive(
        &self,
        v: &Value,
        route: &str,
        path: &Path,
        progress: &mut ProgressReporter,
    ) -> Res<()> {
        let id = field(v, "id")?;
        if v["to"] == "" {
            let mut f = OpenOptions::new().write(true).create_new(true).open(path)?;
            f.write_all(field(v, "report")?.as_bytes())?;
            progress.emit(
                "done",
                "relay",
                f.metadata()?.len(),
                f.metadata()?.len(),
                "报告已保存",
            );
            return Ok(());
        }
        let size = v["size"].as_u64().ok_or("Missing size")?;
        let use_lan2 = route == "lan" && v["lan2"].as_u64() == Some(1);
        let addr = if route == "lan" {
            let ip = field(v, "host")
                .map_err(|_| "对端未提供局域网地址")?
                .parse::<std::net::Ipv4Addr>()
                .map_err(|_| "对端局域网地址格式无效")?;
            let port = u16::try_from(v["port"].as_u64().ok_or("对端端口无效")?)?;
            if !ip.is_private() || port < 1024 || !super::hex(field(v, "cap")?, 32) {
                return Err("对端局域网端点不符合私网安全要求".into());
            }
            Some(SocketAddr::new(ip.into(), port))
        } else {
            None
        };
        if path.exists() {
            return Err("目标文件已存在，请更换保存文件名".into());
        }
        let part = path.with_file_name(format!(".cliprelay-{id}.part"));
        let mut options = OpenOptions::new();
        options.read(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600).custom_flags(libc::O_NOFOLLOW);
        }
        let mut f = if part.exists() {
            options.open(&part)?
        } else {
            options.create_new(true).open(&part)?
        };
        let start = f.metadata()?.len().min(size) / BLOCK;
        f.set_len(start * BLOCK)?;
        let mut hash = Sha256::new();
        if start > 0 {
            progress.emit("prep", route, 0, size, "正在校验已有断点数据…");
            f.seek(SeekFrom::Start(0))?;
            let mut buf = vec![0u8; IO_BUF];
            loop {
                let n = f.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                hash.update(&buf[..n]);
            }
        }
        f.seek(SeekFrom::Start(start * BLOCK))?;

        if cancelled() {
            let _ = std::fs::remove_file(&part);
            return Err("已取消接收".into());
        }
        self.request(json!({"op":"accept","id":id,"route":route,"start":start}))?;

        if let Some(addr) = addr {
            if use_lan2 {
                let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(4))
                    .map_err(|e| {
                        format!("无法直连对端 {addr}（可能不在同一网段或被防火墙拦截）：{e}")
                    })?;
                if let Err(e) = receive_lan2_stream(
                    &mut stream,
                    &mut f,
                    &mut hash,
                    size,
                    start,
                    &self.raw_key,
                    id,
                    field(v, "from")?,
                    self.me,
                    field(v, "cap")?,
                    progress,
                ) {
                    drop(f);
                    drop(stream);
                    if cancelled() {
                        let _ = std::fs::remove_file(&part);
                        let _ = self.request(json!({"op":"cancel","id":id}));
                    }
                    return Err(e);
                }
                if cancelled() {
                    drop(f);
                    drop(stream);
                    let _ = std::fs::remove_file(&part);
                    let _ = self.request(json!({"op":"cancel","id":id}));
                    return Err("已取消接收".into());
                }
                progress.emit("verify", "lan2", size, size, "正在校验 SHA-256…");
                if v["sha"] != format!("{:x}", hash.finalize()) {
                    let _ = std::fs::remove_file(&part);
                    return Err("文件 SHA-256 校验失败，已删除损坏文件".into());
                }
                f.sync_all()?;
                drop(f);
                finalize_part_no_overwrite(&part, path)?;
                // Send fast ACK so sender exits immediately without waiting for status poll.
                let _ = stream.write_all(&[ACK_OK]);
                let _ = stream.flush();
                if self.notify_done_with_retry(id) {
                    progress.emit("done", "lan2", size, size, "局域网接收并校验完成");
                } else {
                    progress.emit(
                        "done",
                        "lan2",
                        size,
                        size,
                        "文件已保存并校验完成（完成状态待同步）",
                    );
                }
                return Ok(());
            }

            // Legacy v1 LAN fallback for older v0.3.1 senders.
            let mut writer = BufWriter::with_capacity(IO_BUF, f.try_clone()?);
            progress.reset_timer();
            let mut received = start * BLOCK;
            for index in start..size.div_ceil(BLOCK) {
                if cancelled() {
                    drop(writer);
                    drop(f);
                    let _ = std::fs::remove_file(&part);
                    let _ = self.request(json!({"op":"cancel","id":id}));
                    return Err("已取消接收".into());
                }
                let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(3))
                    .map_err(|e| format!("无法直连对端 {addr}：{e}"))?;
                tune_stream(&stream);
                stream.set_read_timeout(Some(Duration::from_secs(12)))?;
                writeln!(stream, "{} {index}", field(v, "cap")?)?;
                let mut text = String::new();
                BufReader::new(stream.take(1_000_000)).read_line(&mut text)?;
                let block = self.open(&text)?;
                if block["id"] != id
                    || block["index"] != index
                    || block["from"] != v["from"]
                    || block["to"] != self.me
                {
                    return Err("收到无效数据块".into());
                }
                let bytes = B64.decode(field(&block, "data")?)?;
                if bytes.len() as u64 != BLOCK.min(size - index * BLOCK) {
                    return Err("数据块长度异常".into());
                }
                writer.write_all(&bytes)?;
                hash.update(&bytes);
                received += bytes.len() as u64;
                progress.emit_throttled(
                    "transfer",
                    "lan",
                    received,
                    size,
                    "正在局域网兼容接收（旧版对端）",
                );
            }
            writer.flush()?;
            drop(writer);
        } else {
            // Public relay route.
            let mut writer = BufWriter::with_capacity(IO_BUF, f.try_clone()?);
            progress.reset_timer();
            let mut received = start * BLOCK;
            progress.emit("transfer", "relay", received, size, "正在通过公网中转接收");
            for index in start..size.div_ceil(BLOCK) {
                if cancelled() {
                    drop(writer);
                    drop(f);
                    let _ = std::fs::remove_file(&part);
                    let _ = self.request(json!({"op":"cancel","id":id}));
                    return Err("已取消接收".into());
                }
                let begin = Instant::now();
                let text = loop {
                    if cancelled() {
                        drop(writer);
                        drop(f);
                        let _ = std::fs::remove_file(&part);
                        let _ = self.request(json!({"op":"cancel","id":id}));
                        return Err("已取消接收".into());
                    }
                    let r = self.request(json!({"op":"get","id":id,"index":index}))?;
                    if let Some(t) = r["data"].as_str() {
                        break t.to_string();
                    }
                    if begin.elapsed().as_secs() > 30 {
                        return Err("等待公网中转数据超时".into());
                    }
                    sleep(Duration::from_millis(80))
                };
                let block = self.open(&text)?;
                if block["id"] != id
                    || block["index"] != index
                    || block["from"] != v["from"]
                    || block["to"] != self.me
                {
                    return Err("收到无效数据块".into());
                }
                let bytes = B64.decode(field(&block, "data")?)?;
                if bytes.len() as u64 != BLOCK.min(size - index * BLOCK) {
                    return Err("数据块长度异常".into());
                }
                writer.write_all(&bytes)?;
                hash.update(&bytes);
                received += bytes.len() as u64;
                progress.emit_throttled(
                    "transfer",
                    "relay",
                    received,
                    size,
                    "正在通过公网中转接收",
                );
            }
            writer.flush()?;
            drop(writer);
        }

        progress.emit("verify", route, size, size, "正在校验 SHA-256…");
        if cancelled() {
            drop(f);
            let _ = std::fs::remove_file(&part);
            let _ = self.request(json!({"op":"cancel","id":id}));
            return Err("已取消接收".into());
        }
        if v["sha"] != format!("{:x}", hash.finalize()) {
            let _ = std::fs::remove_file(&part);
            return Err("文件 SHA-256 校验失败，已删除损坏文件".into());
        }
        f.sync_all()?;
        drop(f);
        finalize_part_no_overwrite(&part, path)?;
        if self.notify_done_with_retry(id) {
            progress.emit("done", route, size, size, "接收并校验完成");
        } else {
            progress.emit(
                "done",
                route,
                size,
                size,
                "文件已保存并校验完成（完成状态待同步）",
            );
        }
        Ok(())
    }

    fn notify_done_with_retry(&self, id: &str) -> bool {
        for (attempt, delay_ms) in [0u64, 300, 700].into_iter().enumerate() {
            if delay_ms > 0 {
                sleep(Duration::from_millis(delay_ms));
            }
            match self.request(json!({"op":"done","id":id})) {
                Ok(_) => return true,
                Err(e) => {
                    let msg = e.to_string();
                    // 404 means the offer was already completed/expired on the relay; no need to retry.
                    if msg.contains("HTTP 404") || msg.contains("HTTP 409") {
                        return true;
                    }
                    if attempt == 2 {
                        eprintln!("warn: failed to report transfer done for {id}: {msg}");
                    }
                }
            }
        }
        false
    }
}

fn finalize_part_no_overwrite(part: &Path, dest: &Path) -> Res<()> {
    match std::fs::hard_link(part, dest) {
        Ok(()) => {
            let _ = std::fs::remove_file(part);
            Ok(())
        }
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
            Err("目标文件已存在，已拒绝覆盖".into())
        }
        Err(e) => {
            // Some filesystems (e.g. exFAT/FAT32 on external drives) do not support hard links.
            // Fall back to create_new copy so we never overwrite an existing file.
            let raw = e.raw_os_error();
            let unsupported = e.kind() == std::io::ErrorKind::Unsupported
                || raw == Some(45) // ENOTSUP (macOS)
                || raw == Some(95) // EOPNOTSUPP (Linux)
                || raw == Some(18); // EXDEV
            if !unsupported {
                return Err(e.into());
            }
            let mut src = std::fs::File::open(part)?;
            let mut dst = std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(dest)
                .map_err(|oe| {
                    if oe.kind() == std::io::ErrorKind::AlreadyExists {
                        "目标文件已存在，已拒绝覆盖".to_string()
                    } else {
                        oe.to_string()
                    }
                })?;
            if let Err(ce) = std::io::copy(&mut src, &mut dst).and_then(|_| dst.sync_all()) {
                drop(dst);
                let _ = std::fs::remove_file(dest);
                return Err(ce.into());
            }
            drop(dst);
            drop(src);
            let _ = std::fs::remove_file(part);
            Ok(())
        }
    }
}

struct LocalTransferEvents {
    base: String,
    token: String,
    http: ureq::Agent,
}

impl LocalTransferEvents {
    fn connect() -> Option<Self> {
        let raw = std::fs::read_to_string(crate::control::agent_json_path()).ok()?;
        let info: crate::control::AgentInfo = serde_json::from_str(&raw).ok()?;
        if info.port == 0 || info.token.is_empty() {
            return None;
        }
        let http = ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(3))
            .redirects(0)
            .build();
        Some(Self {
            base: format!("http://127.0.0.1:{}", info.port),
            token: info.token,
            http,
        })
    }

    fn current_seq(&self) -> Option<u64> {
        let url = format!("{}/transfers/events?timeout_ms=0", self.base);
        let resp = self
            .http
            .get(&url)
            .set("Authorization", &format!("Bearer {}", self.token))
            .call()
            .ok()?;
        let body: Value = resp.into_json().ok()?;
        body["seq"].as_u64()
    }

    fn wait_for_id(&self, _id: &str, after: u64, timeout_ms: u64) -> Result<u64, ()> {
        let url = format!(
            "{}/transfers/events?after={after}&timeout_ms={timeout_ms}",
            self.base
        );
        let resp = self
            .http
            .get(&url)
            .set("Authorization", &format!("Bearer {}", self.token))
            .call()
            .map_err(|_| ())?;
        let body: Value = resp.into_json().map_err(|_| ())?;
        body["seq"].as_u64().ok_or(())
    }
}

fn listener() -> Res<TcpListener> {
    // A tunnel can own the default route even on a home Wi-Fi network.
    #[cfg(target_os = "macos")]
    for name in ["en0", "en1", "en2", "en3", "en4", "en5"] {
        let Ok(out) = std::process::Command::new("/usr/sbin/ipconfig")
            .args(["getifaddr", name])
            .output()
        else {
            continue;
        };
        let Ok(ip) = String::from_utf8_lossy(&out.stdout)
            .trim()
            .parse::<std::net::Ipv4Addr>()
        else {
            continue;
        };
        if ip.is_private() {
            if let Ok(l) = TcpListener::bind((ip, 0)) {
                l.set_nonblocking(true)?;
                return Ok(l);
            }
        }
    }
    let socket = UdpSocket::bind("0.0.0.0:0")?;
    socket.connect("192.0.2.1:9")?;
    let IpAddr::V4(ip) = socket.local_addr()?.ip() else {
        return Err("IPv4 unavailable".into());
    };
    if !ip.is_private() {
        return Err("Not LAN".into());
    }
    let l = TcpListener::bind((ip, 0))?;
    l.set_nonblocking(true)?;
    Ok(l)
}

pub fn run(action: Action, config: &Config, device: &str) -> Res<()> {
    let (base, token, room) = active(config)?;
    if matches!(action, Action::Pending) {
        let resp = ureq::AgentBuilder::new()
            .redirects(0)
            .timeout(Duration::from_secs(8))
            .build()
            .post(&format!("{base}/v2/transfers"))
            .set("Authorization", &format!("Bearer {token}"))
            .send_json(json!({"op":"pending"}))
            .map_err(|_| "Unavailable")?;
        let value: Value = serde_json::from_reader(resp.into_reader().take(2048))?;
        println!("{}", value["ids"]);
        return Ok(());
    }
    let passphrase = config.get("CLIPRELAY_PASSPHRASE").ok_or("Missing key")?;
    let salt_input = format!("transfer-v1/{room}");
    let raw_key = derive_key_bytes(passphrase, &salt_input)?;
    let s = Session {
        http: ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(15))
            .redirects(0)
            .build(),
        url: format!("{base}/v2/transfers"),
        token,
        me: token.split('.').nth(2).ok_or("Invalid identity")?,
        key: Crypto::from_key_bytes(raw_key),
        raw_key,
    };
    install_cancel_handlers();
    let id = random_id();
    let mut v = json!({"id":id,"index":-1,"device":device,"from":s.me,"to":"","time":cliprelay_protocol::now_ms()});
    match action {
        Action::Pending => unreachable!(),
        Action::List => {
            let mut items = s.inbox()?;
            for i in &mut items {
                i["report"] = Value::Null;
                i["cap"] = Value::Null;
                i["mine"] = json!(i["from"] == s.me)
            }
            println!("{}", json!(items));
        }
        Action::Cancel { id } => {
            s.request(json!({"op":"cancel","id":id}))?;
        }
        Action::Report => {
            v["name"] = json!("diagnostics.json");
            v["report"] = json!(crate::diagnostics::local().to_string());
            v["size"] = json!(field(&v, "report")?.len());
            s.request(json!({"op":"report","id":id,"meta":s.seal(v)?}))?;
        }
        Action::Send { to, path, progress } => {
            v["to"] = json!(to);
            let mut rep = ProgressReporter::new(progress);
            s.send(v, &path, &mut rep)?;
        }
        Action::Receive {
            id,
            route,
            path,
            progress,
        } => {
            let v = s
                .inbox()?
                .into_iter()
                .find(|i| i["id"] == id)
                .ok_or("请求已过期或被取消")?;
            let mut rep = ProgressReporter::new(progress);
            s.receive(&v, &route, &path, &mut rep)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lan2_loopback_stream_and_resume() {
        let dir = std::env::temp_dir().join(format!("cliprelay-lan2-test-{}", random_id()));
        std::fs::create_dir_all(&dir).unwrap();
        let src_path = dir.join("src.bin");
        let dst_path = dir.join("dst.bin");
        let size = BLOCK * 2 + 12345;
        let data: Vec<u8> = (0..size).map(|i| ((i * 31 + 7) % 251) as u8).collect();
        std::fs::write(&src_path, &data).unwrap();

        let raw_key = [0x42u8; 32];
        let id = random_id();
        let from = random_id();
        let to = random_id();
        let cap = random_id();
        let cap_raw = decode_hex16(&cap).unwrap();
        let expected_sha = format!("{:x}", Sha256::digest(&data));

        for start_block in [0u64, 1u64] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let addr = listener.local_addr().unwrap();
            let src_clone = src_path.clone();
            let id_s = id.clone();
            let from_s = from.clone();
            let to_s = to.clone();
            let server = thread::spawn(move || {
                let (mut stream, _) = listener.accept().unwrap();
                let mut first4 = [0u8; 4];
                stream.read_exact(&mut first4).unwrap();
                assert_eq!(&first4, MAGIC);
                let mut rest = [0u8; HANDSHAKE_LEN - 4];
                stream.read_exact(&mut rest).unwrap();
                let hs = Handshake::decode_body(&rest).unwrap();
                let mut f = File::open(src_clone).unwrap();
                let mut rep = ProgressReporter::new(false);
                send_lan2_stream(
                    &mut stream,
                    &mut f,
                    size,
                    &raw_key,
                    &id_s,
                    &from_s,
                    &to_s,
                    cap_raw,
                    hs,
                    &mut rep,
                )
                .unwrap();
            });

            let mut client = TcpStream::connect(addr).unwrap();
            let mut out = OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .truncate(true)
                .open(&dst_path)
                .unwrap();
            let mut hasher = Sha256::new();
            if start_block > 0 {
                let prefix = &data[..(start_block * BLOCK) as usize];
                out.write_all(prefix).unwrap();
                hasher.update(prefix);
            }
            let mut rep = ProgressReporter::new(false);
            receive_lan2_stream(
                &mut client,
                &mut out,
                &mut hasher,
                size,
                start_block,
                &raw_key,
                &id,
                &from,
                &to,
                &cap,
                &mut rep,
            )
            .unwrap();
            assert_eq!(format!("{:x}", hasher.finalize()), expected_sha);
            client.write_all(&[ACK_OK]).unwrap();
            client.flush().unwrap();
            server.join().unwrap();
            assert_eq!(std::fs::read(&dst_path).unwrap(), data);
        }

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lan2_rejects_wrong_cap() {
        let dir = std::env::temp_dir().join(format!("cliprelay-lan2-badcap-{}", random_id()));
        std::fs::create_dir_all(&dir).unwrap();
        let src_path = dir.join("src.bin");
        std::fs::write(&src_path, vec![1u8; 4096]).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let right_cap = [0xAAu8; 16];
        let wrong_cap = [0xBBu8; 16];

        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut first4 = [0u8; 4];
            stream.read_exact(&mut first4).unwrap();
            let mut rest = [0u8; HANDSHAKE_LEN - 4];
            stream.read_exact(&mut rest).unwrap();
            let hs = Handshake::decode_body(&rest).unwrap();
            !constant_time_eq(&hs.cap, &right_cap)
        });

        let mut client = TcpStream::connect(addr).unwrap();
        let hs = Handshake {
            cap: wrong_cap,
            start_block: 0,
            block_size: DEFAULT_BLOCK_SIZE as u32,
            client_nonce: [0x22u8; 12],
        };
        client.write_all(&hs.encode()).unwrap();
        drop(client);
        assert!(server.join().unwrap());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lan2_rejects_tampered_ciphertext() {
        let dir = std::env::temp_dir().join(format!("cliprelay-lan2-tamper-{}", random_id()));
        std::fs::create_dir_all(&dir).unwrap();
        let dst_path = dir.join("dst.bin");
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let raw_key = [0x33u8; 32];
        let id_s = random_id();
        let from_s = random_id();
        let to_s = random_id();
        let cap_s = random_id();

        let id_c = id_s.clone();
        let from_c = from_s.clone();
        let to_c = to_s.clone();
        let cap_c = cap_s.clone();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut hs_raw = [0u8; HANDSHAKE_LEN];
            stream.read_exact(&mut hs_raw).unwrap();
            let hs = Handshake::decode_body(hs_raw[4..].try_into().unwrap()).unwrap();
            let cipher = SessionCipher::new(
                &raw_key,
                decode_hex16(&id_c).unwrap(),
                decode_hex16(&from_c).unwrap(),
                decode_hex16(&to_c).unwrap(),
                &decode_hex16(&cap_c).unwrap(),
                &hs.client_nonce,
            );
            let mut ct = cipher.seal(FRAME_DATA, 0, 0, b"secret-bytes").unwrap();
            ct[0] ^= 0xFF; // flip a bit
            let hdr = encode_header(FRAME_DATA, 0, ct.len() as u32);
            stream.write_all(&hdr).unwrap();
            stream.write_all(&ct).unwrap();
        });

        let mut client = TcpStream::connect(addr).unwrap();
        let mut out = File::create(&dst_path).unwrap();
        let mut hasher = Sha256::new();
        let mut rep = ProgressReporter::new(false);
        let res = receive_lan2_stream(
            &mut client,
            &mut out,
            &mut hasher,
            12,
            0,
            &raw_key,
            &id_s,
            &from_s,
            &to_s,
            &cap_s,
            &mut rep,
        );
        assert!(res.is_err());
        server.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lan2_receive_respects_cancel_flag() {
        let dir = std::env::temp_dir().join(format!("cliprelay-lan2-cancel-{}", random_id()));
        std::fs::create_dir_all(&dir).unwrap();
        let dst_path = dir.join("dst.bin");
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let raw_key = [0x55u8; 32];
        let id_s = random_id();
        let from_s = random_id();
        let to_s = random_id();
        let cap_s = random_id();

        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut hs_raw = [0u8; HANDSHAKE_LEN];
            stream.read_exact(&mut hs_raw).unwrap();
            // Stall intentionally so cancellation must break out of read_exact_cancelable.
            sleep(Duration::from_secs(3));
        });

        let flag = Arc::new(AtomicBool::new(false));
        let flag_bg = flag.clone();
        let trigger = thread::spawn(move || {
            sleep(Duration::from_millis(120));
            flag_bg.store(true, Ordering::Relaxed);
        });

        let mut client = TcpStream::connect(addr).unwrap();
        let mut out = File::create(&dst_path).unwrap();
        let mut hasher = Sha256::new();
        let mut rep = ProgressReporter::new(false);
        let started = Instant::now();
        let res = receive_lan2_stream_inner(
            &mut client,
            &mut out,
            &mut hasher,
            1024,
            0,
            &raw_key,
            &id_s,
            &from_s,
            &to_s,
            &cap_s,
            &mut rep,
            &flag,
        );
        let elapsed = started.elapsed();
        drop(client);
        assert!(res.is_err());
        assert!(
            res.unwrap_err().to_string().contains("已取消"),
            "expected cancel error"
        );
        assert!(
            elapsed < Duration::from_secs(2),
            "cancel took too long: {elapsed:?}"
        );
        trigger.join().unwrap();
        server.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn finalize_part_no_overwrite_refuses_existing_dest() {
        let dir = std::env::temp_dir().join(format!("cliprelay-no-overwrite-{}", random_id()));
        std::fs::create_dir_all(&dir).unwrap();
        let part = dir.join("incoming.part");
        let dest = dir.join("existing.txt");
        std::fs::write(&part, b"new-content").unwrap();
        std::fs::write(&dest, b"original-content").unwrap();

        let err = finalize_part_no_overwrite(&part, &dest).unwrap_err();
        assert!(err.to_string().contains("拒绝覆盖"));
        assert_eq!(std::fs::read(&dest).unwrap(), b"original-content");
        assert!(part.exists());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn ack_wait_budget_scales_and_caps_for_slow_saves() {
        assert_eq!(ack_wait_budget(0), Duration::from_secs(30));
        assert_eq!(ack_wait_budget(100 * 1024 * 1024), Duration::from_secs(42));
        assert_eq!(
            ack_wait_budget(1024 * 1024 * 1024),
            Duration::from_secs(158)
        );
        assert_eq!(
            ack_wait_budget(10 * 1024 * 1024 * 1024),
            Duration::from_secs(180)
        );
    }
}

#[test]
#[ignore = "run through scripts/e2e_transfer.py with disposable credentials"]
fn exchange_round_trip() {
    let dir = PathBuf::from(std::env::var("TEST_TRANSFER_DIR").unwrap());
    let port = std::env::var("TEST_TRANSFER_PORT")
        .unwrap()
        .parse::<u16>()
        .unwrap();
    fn session(token: &str, port: u16) -> Session<'_> {
        let raw_key = derive_key_bytes("fixture", "transfer-v1/test").unwrap();
        Session {
            http: ureq::agent(),
            url: format!("http://127.0.0.1:{port}/v2/transfers"),
            token,
            me: token.split('.').nth(2).unwrap(),
            key: Crypto::from_key_bytes(raw_key),
            raw_key,
        }
    }
    let a = std::env::var("TEST_TRANSFER_A").unwrap();
    let b = std::env::var("TEST_TRANSFER_B").unwrap();
    let sender = session(&a, port);
    let receiver = session(&b, port);
    let bytes = (0..BLOCK * 2 + 317)
        .map(|n| (n % 251) as u8)
        .collect::<Vec<_>>();
    let path = dir.join("original.bin");
    std::fs::write(&path, &bytes).unwrap();
    for route in ["relay", "lan"] {
        if route == "lan" && listener().is_err() {
            eprintln!("No private interface, skipping direct connection");
            continue;
        }
        let id = random_id();
        let dest = dir.join(route);
        let v = json!({"id":id,"from":sender.me,"to":receiver.me,"index":-1,"device":"fixture"});
        let mut rep = ProgressReporter::new(false);
        std::thread::scope(|scope| {
            let tx = scope.spawn(|| sender.send(v, &path, &mut rep).unwrap());
            let start = Instant::now();
            let meta = loop {
                if let Some(entry) = receiver.inbox().unwrap().pop() {
                    break entry;
                }
                assert!(start.elapsed().as_secs() < 10);
                sleep(Duration::from_millis(50))
            };
            assert_eq!(meta["id"], id);
            if route == "relay" {
                std::fs::write(
                    dest.with_file_name(format!(".cliprelay-{id}.part")),
                    &bytes[..BLOCK as usize],
                )
                .unwrap();
            }
            let mut rx_rep = ProgressReporter::new(false);
            if let Err(e) = receiver.receive(&meta, route, &dest, &mut rx_rep) {
                let _ = receiver.request(json!({"op":"cancel","id":id}));
                panic!("{e}");
            }
            tx.join().unwrap();
            assert_eq!(std::fs::read(&dest).unwrap(), bytes);
            eprintln!("Verified {route}");
        });
    }
}
