use super::{active, Config};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use clap::Subcommand;
use cliprelay_protocol::{random_id, ClipPayload, Crypto};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs::{File, OpenOptions},
    io::{BufRead, BufReader, Read, Seek, SeekFrom, Write},
    net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket},
    path::{Path, PathBuf},
    thread::sleep,
    time::{Duration, Instant},
};
type Res<T> = Result<T, Box<dyn std::error::Error>>;
const BLOCK: u64 = 524288;
#[derive(Subcommand, Debug, Clone)]
pub enum Action {
    Pending,
    List,
    Report,
    Send {
        to: String,
        path: PathBuf,
    },
    Receive {
        id: String,
        route: String,
        path: PathBuf,
    },
    Cancel {
        id: String,
    },
}
struct Session<'a> {
    http: ureq::Agent,
    url: String,
    token: &'a str,
    me: &'a str,
    key: Crypto,
}
fn field<'a>(v: &'a Value, k: &str) -> Res<&'a str> {
    v[k].as_str().ok_or_else(|| "Missing field".into())
}
impl Session<'_> {
    fn request(&self, v: Value) -> Res<Value> {
        let r = self
            .http
            .post(&self.url)
            .set("Authorization", &format!("Bearer {}", self.token))
            .send_json(v)
            .map_err(|_| "Transfer unavailable or expired")?;
        Ok(serde_json::from_reader(r.into_reader().take(3000000))?)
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
    fn send(&self, mut v: Value, path: &Path) -> Res<()> {
        let mut file = File::open(path)?;
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err("Regular file required".into());
        }
        let size = meta.len();
        let mut digest = Sha256::new();
        std::io::copy(&mut file, &mut digest)?;
        let id = field(&v, "id")?.to_owned();
        let cap = random_id();
        let lan = listener().ok();
        if let Some(l) = &lan {
            v["host"] = json!(l.local_addr()?.ip().to_string());
            v["port"] = json!(l.local_addr()?.port());
            v["cap"] = json!(cap);
        }
        v["name"] = json!(path
            .file_name()
            .ok_or("Missing filename")?
            .to_string_lossy());
        v["size"] = json!(size);
        v["sha"] = json!(format!("{:x}", digest.finalize()));
        self.request(json!({"op":"offer","id":id,"to":v["to"],"meta":self.seal(v.clone())?}))?;
        let mut last = Instant::now();
        while last.elapsed() < Duration::from_secs(600) {
            let s = self.request(json!({"op":"status","id":id}))?;
            if s["done"] == true {
                return Ok(());
            }
            let direct = s["route"] == "lan";
            let mut peer = None;
            let index = if direct {
                let l = lan.as_ref().ok_or("LAN unavailable")?;
                let until = Instant::now() + Duration::from_secs(2);
                let mut requested = None;
                while Instant::now() < until {
                    if let Ok((mut stream, _)) = l.accept() {
                        stream.set_nonblocking(false)?;
                        stream.set_read_timeout(Some(Duration::from_secs(2)))?;
                        stream.set_write_timeout(Some(Duration::from_secs(5)))?;
                        let mut line = String::new();
                        if BufReader::new((&mut stream).take(100))
                            .read_line(&mut line)
                            .is_ok()
                        {
                            if let Some(n) = line
                                .trim()
                                .strip_prefix(&format!("{cap} "))
                                .and_then(|s| s.parse::<u64>().ok())
                            {
                                requested = Some(n);
                                peer = Some(stream);
                                break;
                            }
                        }
                    } else {
                        sleep(Duration::from_millis(10))
                    }
                }
                let Some(n) = requested else { continue };
                n
            } else if s["route"] == "relay" && s["ready"] == true {
                s["index"].as_u64().ok_or("Invalid offset")?
            } else {
                sleep(Duration::from_millis(if s["route"] == "" {
                    800
                } else {
                    80
                }));
                continue;
            };
            if index >= size.div_ceil(BLOCK) {
                sleep(Duration::from_millis(100));
                continue;
            }
            file.seek(SeekFrom::Start(index * BLOCK))?;
            let mut bytes = vec![0; BLOCK.min(size - index * BLOCK) as usize];
            file.read_exact(&mut bytes)?;
            let data = self.seal(
                json!({"id":id,"from":self.me,"to":v["to"],"index":index,"data":B64.encode(bytes)}),
            )?;
            if let Some(mut stream) = peer {
                let _ = writeln!(stream, "{data}");
            } else {
                self.request(json!({"op":"put","id":id,"index":index,"data":data}))?;
            }
            last = Instant::now();
        }
        let _ = self.request(json!({"op":"cancel","id":id}));
        Err("Transfer timed out".into())
    }
    fn receive(&self, v: &Value, route: &str, path: &Path) -> Res<()> {
        let id = field(v, "id")?;
        if v["to"] == "" {
            let mut f = OpenOptions::new().write(true).create_new(true).open(path)?;
            f.write_all(field(v, "report")?.as_bytes())?;
            return Ok(());
        }
        let size = v["size"].as_u64().ok_or("Missing size")?;
        let addr = if route == "lan" {
            let ip = field(v, "host")?.parse::<std::net::Ipv4Addr>()?;
            let port = u16::try_from(v["port"].as_u64().ok_or("Invalid port")?)?;
            if !ip.is_private() || port < 1024 || !super::hex(field(v, "cap")?, 32) {
                return Err("Invalid LAN endpoint".into());
            }
            Some(SocketAddr::new(ip.into(), port))
        } else {
            None
        };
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
        if path.exists() {
            return Err("Destination already exists".into());
        }
        let start = f.metadata()?.len().min(size) / BLOCK;
        f.set_len(start * BLOCK)?;
        let mut hash = Sha256::new();
        std::io::copy(&mut f, &mut hash)?;
        self.request(json!({"op":"accept","id":id,"route":route,"start":start}))?;
        for index in start..size.div_ceil(BLOCK) {
            let text = if let Some(addr) = addr {
                let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(3))?;
                stream.set_read_timeout(Some(Duration::from_secs(12)))?;
                writeln!(stream, "{} {index}", field(v, "cap")?)?;
                let mut text = String::new();
                BufReader::new(stream.take(1000000)).read_line(&mut text)?;
                text
            } else {
                let begin = Instant::now();
                loop {
                    let r = self.request(json!({"op":"get","id":id,"index":index}))?;
                    if let Some(t) = r["data"].as_str() {
                        break t.to_string();
                    }
                    if begin.elapsed().as_secs() > 30 {
                        return Err("No data".into());
                    }
                    sleep(Duration::from_millis(100))
                }
            };
            let block = self.open(&text)?;
            if block["id"] != id
                || block["index"] != index
                || block["from"] != v["from"]
                || block["to"] != self.me
            {
                return Err("Invalid block".into());
            }
            let bytes = B64.decode(field(&block, "data")?)?;
            if bytes.len() as u64 != BLOCK.min(size - index * BLOCK) {
                return Err("Invalid length".into());
            }
            f.write_all(&bytes)?;
            hash.update(&bytes);
        }
        if v["sha"] != format!("{:x}", hash.finalize()) {
            std::fs::remove_file(part)?;
            return Err("Checksum mismatch".into());
        }
        f.sync_all()?;
        drop(f);
        std::fs::hard_link(&part, path)?;
        std::fs::remove_file(part)?;
        let _ = self.request(json!({"op":"done","id":id}));
        Ok(())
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
    let s = Session {
        http: ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(15))
            .redirects(0)
            .build(),
        url: format!("{base}/v2/transfers"),
        token,
        me: token.split('.').nth(2).ok_or("Invalid identity")?,
        key: Crypto::derive(
            config.get("CLIPRELAY_PASSPHRASE").ok_or("Missing key")?,
            &format!("transfer-v1/{room}"),
        )?,
    };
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
        Action::Send { to, path } => {
            v["to"] = json!(to);
            s.send(v, &path)?;
        }
        Action::Receive { id, route, path } => {
            let v = s
                .inbox()?
                .into_iter()
                .find(|i| i["id"] == id)
                .ok_or("Expired")?;
            s.receive(&v, &route, &path)?;
        }
    }
    Ok(())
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
        Session {
            http: ureq::agent(),
            url: format!("http://127.0.0.1:{port}/v2/transfers"),
            token,
            me: token.split('.').nth(2).unwrap(),
            key: Crypto::derive("fixture", "transfer-v1/test").unwrap(),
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
        std::thread::scope(|scope| {
            let tx = scope.spawn(|| sender.send(v, &path).unwrap());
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
            if let Err(e) = receiver.receive(&meta, route, &dest) {
                let _ = receiver.request(json!({"op":"cancel","id":id}));
                panic!("{e}");
            }
            tx.join().unwrap();
            assert_eq!(std::fs::read(&dest).unwrap(), bytes);
            eprintln!("Verified {route}");
        });
    }
}
