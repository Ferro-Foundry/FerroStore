use base64::Engine;
use rand::rngs::OsRng;
use rsa::pkcs8::{DecodePrivateKey, EncodePrivateKey};
use rsa::traits::PublicKeyParts;
use rsa::{BigUint, Pkcs1v15Sign, RsaPrivateKey, RsaPublicKey};
use std::fs;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::path::Path;
use std::time::Duration;

const A_VERSION: u32 = 0x0100_0000;
const AUTH_TOKEN: u32 = 1;
const AUTH_SIGNATURE: u32 = 2;
const AUTH_RSAPUBLICKEY: u32 = 3;

const CMD_CNXN: u32 = 0x4e58_4e43;
const CMD_AUTH: u32 = 0x4854_5541;
const CMD_OPEN: u32 = 0x4e45_504f;
const CMD_OKAY: u32 = 0x5941_4b4f;
const CMD_CLSE: u32 = 0x4553_4c43;
const CMD_WRTE: u32 = 0x4554_5257;

const SHA1_DIGEST_INFO_PREFIX: [u8; 15] = [
    0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
    0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
];

pub struct AdbKeyPair {
    private_key: RsaPrivateKey,
}

impl AdbKeyPair {
    pub fn load_or_create(key_dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(key_dir).map_err(|e| format!("create key_dir failed: {e}"))?;
        let key_path = key_dir.join("ferro_adbkey.pkcs8");
        if key_path.exists() {
            let der = fs::read(&key_path).map_err(|e| format!("read adbkey failed: {e}"))?;
            let private_key = RsaPrivateKey::from_pkcs8_der(&der)
                .map_err(|e| format!("parse adbkey failed: {e}"))?;
            return Ok(Self { private_key });
        }

        let mut rng = OsRng;
        let private_key = RsaPrivateKey::new(&mut rng, 2048)
            .map_err(|e| format!("RSA-2048 keygen failed: {e}"))?;
        let der = private_key
            .to_pkcs8_der()
            .map_err(|e| format!("encode pkcs8 failed: {e}"))?;
        fs::write(&key_path, der.as_bytes()).map_err(|e| format!("save adbkey failed: {e}"))?;
        Ok(Self { private_key })
    }

    pub fn sign_token(&self, token: &[u8]) -> Result<Vec<u8>, String> {
        let mut msg = Vec::with_capacity(SHA1_DIGEST_INFO_PREFIX.len() + token.len());
        msg.extend_from_slice(&SHA1_DIGEST_INFO_PREFIX);
        msg.extend_from_slice(token);
        self.private_key
            .sign(Pkcs1v15Sign::new_unprefixed(), &msg)
            .map_err(|e| format!("ADB RSA sign failed: {e}"))
    }

    pub fn adb_public_key_payload(&self, user_host: &str) -> Vec<u8> {
        let pub_key = RsaPublicKey::from(&self.private_key);
        let n = pub_key.n();
        let e_le = pub_key.e().to_bytes_le();
        let e_u32 = u32::from_le_bytes([
            e_le.first().copied().unwrap_or(1),
            e_le.get(1).copied().unwrap_or(0),
            e_le.get(2).copied().unwrap_or(0),
            e_le.get(3).copied().unwrap_or(0),
        ]);

        let n_le = n.to_bytes_le();
        let n0 = u32::from_le_bytes([
            n_le.first().copied().unwrap_or(1),
            n_le.get(1).copied().unwrap_or(0),
            n_le.get(2).copied().unwrap_or(0),
            n_le.get(3).copied().unwrap_or(0),
        ]);
        let n0inv = 0u32.wrapping_sub(inv_mod_2_32(n0));

        let r = BigUint::from(1u32) << 2048usize;
        let rr = (&r * &r) % n;
        let rr_le = rr.to_bytes_le();

        let mut raw = Vec::with_capacity(524);
        raw.extend_from_slice(&64u32.to_le_bytes());
        raw.extend_from_slice(&n0inv.to_le_bytes());

        let mut n_padded = [0u8; 256];
        let n_copy = n_le.len().min(256);
        n_padded[..n_copy].copy_from_slice(&n_le[..n_copy]);
        raw.extend_from_slice(&n_padded);

        let mut rr_padded = [0u8; 256];
        let rr_copy = rr_le.len().min(256);
        rr_padded[..rr_copy].copy_from_slice(&rr_le[..rr_copy]);
        raw.extend_from_slice(&rr_padded);

        raw.extend_from_slice(&e_u32.to_le_bytes());

        let b64 = base64::engine::general_purpose::STANDARD.encode(&raw);
        let mut out = format!("{b64} {user_host}").into_bytes();
        out.push(0);
        out
    }
}

fn inv_mod_2_32(x: u32) -> u32 {
    let mut inv: u32 = 1;
    for _ in 0..5 {
        inv = inv.wrapping_mul(2u32.wrapping_sub(x.wrapping_mul(inv)));
    }
    inv
}

struct AdbPacket {
    command: u32,
    arg0: u32,
    arg1: u32,
    payload: Vec<u8>,
}

pub struct LoopbackAdbClient {
    stream: TcpStream,
    max_data: usize,
    next_local_id: u32,
    pub device_banner: String,
}

impl LoopbackAdbClient {
    pub fn connect(
        key_pair: &AdbKeyPair,
        host: &str,
        port: u16,
        mut on_awaiting_approval: impl FnMut(),
    ) -> Result<Self, String> {
        let addr_str = format!("{host}:{port}");
        let addr: SocketAddr = addr_str
            .to_socket_addrs()
            .map_err(|e| format!("resolve {addr_str} failed: {e}"))?
            .next()
            .ok_or_else(|| format!("no address for {addr_str}"))?;

        let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(5))
            .map_err(|e| format!("TCP connect {addr_str} failed: {e}"))?;
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(15)));

        let mut client = Self {
            stream,
            max_data: 64 * 1024,
            next_local_id: 1,
            device_banner: String::new(),
        };

        client.write_packet(CMD_CNXN, A_VERSION, 256 * 1024, b"host::\0")?;

        let mut sent_sig = false;
        let mut sent_pub = false;

        loop {
            let pkt = client.read_packet()?;
            match pkt.command {
                CMD_CNXN => {
                    client.max_data = (pkt.arg1 as usize).clamp(4096, 256 * 1024);
                    client.device_banner = String::from_utf8_lossy(&pkt.payload)
                        .trim_end_matches('\0')
                        .to_string();
                    let _ = client.stream.set_read_timeout(Some(Duration::from_secs(45)));
                    let _ = client.stream.set_write_timeout(Some(Duration::from_secs(45)));
                    return Ok(client);
                }
                CMD_AUTH => {
                    if pkt.arg0 != AUTH_TOKEN {
                        return Err(format!("Unexpected ADB AUTH type: {}", pkt.arg0));
                    }
                    if !sent_sig {
                        let sig = key_pair.sign_token(&pkt.payload)?;
                        client.write_packet(CMD_AUTH, AUTH_SIGNATURE, 0, &sig)?;
                        sent_sig = true;
                    } else if !sent_pub {
                        let _ = client.stream.set_read_timeout(Some(Duration::from_secs(60)));
                        on_awaiting_approval();
                        let pub_payload = key_pair.adb_public_key_payload("ferrostore@jio-stb");
                        client.write_packet(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, &pub_payload)?;
                        sent_pub = true;
                    } else {
                        return Err("ADB key authorization rejected by STB".to_string());
                    }
                }
                other => {
                    return Err(format!("Unexpected ADB handshake command: 0x{other:08x}"));
                }
            }
        }
    }

    pub fn shell(&mut self, command: &str) -> Result<String, String> {
        let local_id = self.alloc_id();
        let mut open_payload = format!("shell:{command}").into_bytes();
        open_payload.push(0);
        self.write_packet(CMD_OPEN, local_id, 0, &open_payload)?;

        let remote_id = self.await_open_okay(local_id)?;
        let mut out = Vec::new();

        loop {
            let pkt = self.read_packet()?;
            if pkt.arg1 != local_id {
                continue;
            }
            match pkt.command {
                CMD_WRTE => {
                    out.extend_from_slice(&pkt.payload);
                    self.write_packet(CMD_OKAY, local_id, remote_id, &[])?;
                }
                CMD_CLSE => {
                    let _ = self.write_packet(CMD_CLSE, local_id, remote_id, &[]);
                    break;
                }
                _ => {}
            }
        }
        Ok(String::from_utf8_lossy(&out).trim().to_string())
    }

    pub fn uninstall_package(&mut self, pkg: &str) -> Result<String, String> {
        let clean = sanitize_token(pkg)?;
        let out = self.shell(&format!("pm uninstall {clean}"))?;
        if out.to_ascii_lowercase().contains("success") {
            return Ok(out);
        }
        self.shell(&format!("pm uninstall --user 0 {clean}"))
    }

    pub fn force_stop_package(&mut self, pkg: &str) -> Result<String, String> {
        let clean = sanitize_token(pkg)?;
        self.shell(&format!("am force-stop {clean}"))
    }

    fn apply_tv_orientation_lock(&mut self) {
        let _ = self.shell("settings put system accelerometer_rotation 0");
        let _ = self.shell("settings put system user_rotation 0");
        let _ = self.shell("wm user-rotation lock 0");
        let wm_out = self
            .shell("wm set-ignore-orientation-request true")
            .unwrap_or_default();
        if wm_out.to_ascii_lowercase().contains("unknown")
            || wm_out.to_ascii_lowercase().contains("error")
        {
            let _ = self.shell("cmd window set-ignore-orientation-request true");
        }
        let fix_out = self
            .shell("wm fixed-to-user-rotation enabled")
            .unwrap_or_default();
        if fix_out.to_ascii_lowercase().contains("unknown")
            || fix_out.to_ascii_lowercase().contains("error")
        {
            let _ = self.shell("cmd window fixed-to-user-rotation enabled");
        }
    }

    pub fn enable_aspect_safe_mode(&mut self, allow_resize: bool) -> Result<String, String> {
        self.apply_tv_orientation_lock();
        let resize_val = if allow_resize { "1" } else { "0" };
        let _ = self.shell(&format!("settings put global force_resizable_activities {resize_val}"));
        let _ = self.shell("settings put global enable_freeform_support 0");
        if allow_resize {
            Ok("Auto-Fit Landscape enabled (resizable + orientation lock, no stretch)".to_string())
        } else {
            Ok("Aspect-Safe Keep-Ratio mode enabled (orientation locked, zero stretch)".to_string())
        }
    }

    pub fn reset_display_compat(&mut self) -> Result<String, String> {
        let _ = self.shell("settings put global force_resizable_activities 0");
        let _ = self.shell("settings put global enable_freeform_support 0");
        let _ = self.shell("wm set-ignore-orientation-request false");
        let _ = self.shell("cmd window set-ignore-orientation-request false");
        let _ = self.shell("wm fixed-to-user-rotation default");
        let _ = self.shell("cmd window fixed-to-user-rotation default");
        let _ = self.shell("wm user-rotation free");
        Ok("Display orientation & compatibility reset to TV defaults".to_string())
    }

    fn resolve_launcher_component(&mut self, clean_pkg: &str) -> String {
        for category in [
            "android.intent.category.LAUNCHER",
            "android.intent.category.LEANBACK_LAUNCHER",
        ] {
            let resolved = self
                .shell(&format!(
                    "cmd package resolve-activity --brief -c {category} {clean_pkg}"
                ))
                .unwrap_or_default();
            if let Some(line) = resolved
                .lines()
                .map(str::trim)
                .find(|l| l.contains('/') && !l.starts_with("priority"))
            {
                let clean = sanitize_component(line);
                if !clean.is_empty() {
                    return clean;
                }
            }
        }
        String::new()
    }

    fn launch_app_clean(
        &mut self,
        clean_pkg: &str,
        windowing_mode: Option<u8>,
    ) -> Result<(), String> {
        let component = self.resolve_launcher_component(clean_pkg);
        if !component.is_empty() {
            let cmd = match windowing_mode {
                Some(mode) => format!(
                    "am start --windowingMode {mode} -a android.intent.action.MAIN -n {component}"
                ),
                None => format!("am start -a android.intent.action.MAIN -n {component}"),
            };
            let start_out = self.shell(&cmd)?;
            let lower = start_out.to_ascii_lowercase();
            if !lower.contains("error") && !lower.contains("exception") {
                return Ok(());
            }
            if windowing_mode.is_some() {
                return Err(start_out);
            }
        } else if windowing_mode.is_some() {
            return Err(format!("No launcher activity found for {clean_pkg}"));
        }

        let monkey_out = self.shell(&format!(
            "monkey -p {clean_pkg} -c android.intent.category.LAUNCHER 1"
        ))?;
        if monkey_out.to_ascii_lowercase().contains("no activities found") {
            return Err(format!("No launcher activity found for {clean_pkg}"));
        }
        Ok(())
    }

    pub fn launch_with_compat_mode(&mut self, pkg: &str, mode: &str) -> Result<String, String> {
        let clean = sanitize_token(pkg)?;
        match mode.trim().to_ascii_lowercase().as_str() {
            "auto_fit" => {
                let _ = self.enable_aspect_safe_mode(true);
                let _ = self.shell(&format!("am force-stop {clean}"));
                self.launch_app_clean(&clean, None)?;
                Ok(format!("Launched {clean} in Auto-Fit Landscape mode"))
            }
            "portrait_box" => {
                self.apply_tv_orientation_lock();
                let _ = self.shell("settings put global force_resizable_activities 1");
                let _ = self.shell("settings put global enable_freeform_support 1");
                let _ = self.shell(&format!("am force-stop {clean}"));

                if self.launch_app_clean(&clean, Some(5)).is_err() {
                    let _ = self.enable_aspect_safe_mode(false);
                    self.launch_app_clean(&clean, None)?;
                    return Ok(format!(
                        "Freeform unsupported on TV; launched {clean} in Keep-Ratio mode"
                    ));
                }

                std::thread::sleep(Duration::from_millis(450));
                let wm_size = self.shell("wm size").unwrap_or_default();
                if let Some((w, h)) = parse_display_size(&wm_size) {
                    if let Some((l, t, r, b)) = compute_portrait_box_bounds(w, h) {
                        let mut task_id = self
                            .shell("dumpsys activity activities")
                            .ok()
                            .and_then(|d| parse_task_id_for_package(&d, &clean));
                        if task_id.is_none() {
                            task_id = self
                                .shell("am stack list")
                                .ok()
                                .and_then(|d| parse_task_id_for_package(&d, &clean));
                        }
                        if let Some(tid) = task_id {
                            let resize_out = self
                                .shell(&format!("am task resize {tid} {l} {t} {r} {b}"))
                                .unwrap_or_default();
                            let lower = resize_out.to_ascii_lowercase();
                            if lower.contains("unknown") || lower.contains("error") {
                                let _ = self.shell(&format!(
                                    "cmd activity task resize {tid} {l} {t} {r} {b}"
                                ));
                            }
                            return Ok(format!(
                                "Launched {clean} in 9:16 Portrait Box ({}x{})",
                                r - l,
                                b - t
                            ));
                        }
                    }
                }
                Ok(format!("Launched {clean} in Portrait Box window"))
            }
            _ => {
                let _ = self.enable_aspect_safe_mode(false);
                let _ = self.shell(&format!("am force-stop {clean}"));
                self.launch_app_clean(&clean, None)?;
                Ok(format!("Launched {clean} in Aspect-Safe Keep-Ratio mode"))
            }
        }
    }

    pub fn install_single_stream<R: Read>(
        &mut self,
        reader: &mut R,
        size_bytes: u64,
        mut on_progress: impl FnMut(u64, u64),
    ) -> Result<String, String> {
        let session_id = self.create_install_session(size_bytes)?;

        let write_res = self.stream_to_exec(
            &format!("pm install-write -S {size_bytes} {session_id} base.apk"),
            reader,
            |written| on_progress(written, size_bytes),
        );

        let write_out = match write_res {
            Ok(o) => o,
            Err(e) => {
                let _ = self.shell(&format!("pm install-abandon {session_id}"));
                return Err(e);
            }
        };

        if !write_out.to_ascii_lowercase().contains("success") {
            let _ = self.shell(&format!("pm install-abandon {session_id}"));
            return Err(format!("pm install-write failed: {write_out}"));
        }

        let commit_out = self.shell(&format!("pm install-commit {session_id}"))?;
        if !commit_out.to_ascii_lowercase().contains("success") {
            let _ = self.shell(&format!("pm install-abandon {session_id}"));
            return Err(format!("pm install-commit failed: {commit_out}"));
        }
        Ok(commit_out)
    }

    pub fn install_split_files(
        &mut self,
        splits: &[(String, std::path::PathBuf, u64)],
        mut on_progress: impl FnMut(&str, u64, u64),
    ) -> Result<String, String> {
        if splits.is_empty() {
            return Err("No APK splits to install".to_string());
        }
        let total_size: u64 = splits.iter().map(|s| s.2).sum();
        let session_id = self.create_install_session(total_size)?;

        let mut cumulative: u64 = 0;
        for (idx, (raw_name, path, size)) in splits.iter().enumerate() {
            let split_name = sanitize_split_name(raw_name, idx);
            let mut file = match fs::File::open(path) {
                Ok(f) => f,
                Err(e) => {
                    let _ = self.shell(&format!("pm install-abandon {session_id}"));
                    return Err(format!("open split {split_name} failed: {e}"));
                }
            };
            let base = cumulative;
            let write_out = match self.stream_to_exec(
                &format!("pm install-write -S {size} {session_id} {split_name}"),
                &mut file,
                |written| on_progress(&split_name, base + written, total_size),
            ) {
                Ok(o) => o,
                Err(e) => {
                    let _ = self.shell(&format!("pm install-abandon {session_id}"));
                    return Err(e);
                }
            };
            if !write_out.to_ascii_lowercase().contains("success") {
                let _ = self.shell(&format!("pm install-abandon {session_id}"));
                return Err(format!("pm install-write ({split_name}) failed: {write_out}"));
            }
            cumulative += *size;
        }

        let commit_out = self.shell(&format!("pm install-commit {session_id}"))?;
        if !commit_out.to_ascii_lowercase().contains("success") {
            let _ = self.shell(&format!("pm install-abandon {session_id}"));
            return Err(format!("pm install-commit failed: {commit_out}"));
        }
        Ok(commit_out)
    }

    fn create_install_session(&mut self, total_size: u64) -> Result<String, String> {
        let with_installer = if total_size > 0 {
            format!("pm install-create -i com.android.vending -r -S {total_size}")
        } else {
            "pm install-create -i com.android.vending -r".to_string()
        };
        if let Ok(out) = self.shell(&with_installer) {
            if let Some(id) = parse_session_id(&out) {
                return Ok(id);
            }
        }
        let plain = if total_size > 0 {
            format!("pm install-create -r -S {total_size}")
        } else {
            "pm install-create -r".to_string()
        };
        let create_out = self.shell(&plain)?;
        parse_session_id(&create_out)
            .ok_or_else(|| format!("pm install-create failed: {create_out}"))
    }

    fn stream_to_exec<R: Read>(
        &mut self,
        command: &str,
        reader: &mut R,
        mut on_written: impl FnMut(u64),
    ) -> Result<String, String> {
        let local_id = self.alloc_id();
        let mut open_payload = format!("exec:{command}").into_bytes();
        open_payload.push(0);
        self.write_packet(CMD_OPEN, local_id, 0, &open_payload)?;

        let remote_id = self.await_open_okay(local_id)?;
        let chunk_size = self.max_data.min(32 * 1024);
        let mut buf = vec![0u8; chunk_size];
        let mut response = Vec::new();
        let mut total_written: u64 = 0;

        loop {
            let n = reader
                .read(&mut buf)
                .map_err(|e| format!("read APK stream failed: {e}"))?;
            if n == 0 {
                break;
            }
            self.write_packet(CMD_WRTE, local_id, remote_id, &buf[..n])?;
            total_written += n as u64;
            on_written(total_written);

            loop {
                let pkt = self.read_packet()?;
                if pkt.arg1 != local_id {
                    continue;
                }
                match pkt.command {
                    CMD_OKAY => break,
                    CMD_WRTE => {
                        response.extend_from_slice(&pkt.payload);
                        self.write_packet(CMD_OKAY, local_id, remote_id, &[])?;
                    }
                    CMD_CLSE => {
                        let _ = self.write_packet(CMD_CLSE, local_id, remote_id, &[]);
                        return Err(format!(
                            "exec stream closed early: {}",
                            String::from_utf8_lossy(&response)
                        ));
                    }
                    _ => {}
                }
            }
        }

        loop {
            let pkt = self.read_packet()?;
            if pkt.arg1 != local_id {
                continue;
            }
            match pkt.command {
                CMD_WRTE => {
                    response.extend_from_slice(&pkt.payload);
                    self.write_packet(CMD_OKAY, local_id, remote_id, &[])?;
                }
                CMD_CLSE => {
                    let _ = self.write_packet(CMD_CLSE, local_id, remote_id, &[]);
                    break;
                }
                _ => {}
            }
        }

        Ok(String::from_utf8_lossy(&response).trim().to_string())
    }

    fn await_open_okay(&mut self, local_id: u32) -> Result<u32, String> {
        loop {
            let pkt = self.read_packet()?;
            if pkt.arg1 != local_id {
                continue;
            }
            match pkt.command {
                CMD_OKAY => return Ok(pkt.arg0),
                CMD_CLSE => return Err("ADB stream open rejected by adbd".to_string()),
                _ => {}
            }
        }
    }

    fn write_packet(
        &mut self,
        command: u32,
        arg0: u32,
        arg1: u32,
        payload: &[u8],
    ) -> Result<(), String> {
        let checksum: u32 = payload.iter().fold(0u32, |acc, &b| acc.wrapping_add(b as u32));
        let mut header = [0u8; 24];
        header[0..4].copy_from_slice(&command.to_le_bytes());
        header[4..8].copy_from_slice(&arg0.to_le_bytes());
        header[8..12].copy_from_slice(&arg1.to_le_bytes());
        header[12..16].copy_from_slice(&(payload.len() as u32).to_le_bytes());
        header[16..20].copy_from_slice(&checksum.to_le_bytes());
        header[20..24].copy_from_slice(&(!command).to_le_bytes());

        self.stream
            .write_all(&header)
            .map_err(|e| format!("ADB header write failed: {e}"))?;
        if !payload.is_empty() {
            self.stream
                .write_all(payload)
                .map_err(|e| format!("ADB payload write failed: {e}"))?;
        }
        self.stream
            .flush()
            .map_err(|e| format!("ADB flush failed: {e}"))
    }

    fn read_packet(&mut self) -> Result<AdbPacket, String> {
        let mut header = [0u8; 24];
        self.stream
            .read_exact(&mut header)
            .map_err(|e| format!("ADB header read failed: {e}"))?;

        let command = u32::from_le_bytes([header[0], header[1], header[2], header[3]]);
        let arg0 = u32::from_le_bytes([header[4], header[5], header[6], header[7]]);
        let arg1 = u32::from_le_bytes([header[8], header[9], header[10], header[11]]);
        let data_len = u32::from_le_bytes([header[12], header[13], header[14], header[15]]) as usize;
        let magic = u32::from_le_bytes([header[20], header[21], header[22], header[23]]);

        if magic != !command {
            return Err("Invalid ADB packet magic".to_string());
        }
        if data_len > 4 * 1024 * 1024 {
            return Err(format!("ADB payload too large: {data_len}"));
        }

        let mut payload = vec![0u8; data_len];
        if data_len > 0 {
            self.stream
                .read_exact(&mut payload)
                .map_err(|e| format!("ADB payload read failed: {e}"))?;
        }
        Ok(AdbPacket {
            command,
            arg0,
            arg1,
            payload,
        })
    }

    fn alloc_id(&mut self) -> u32 {
        let id = self.next_local_id;
        self.next_local_id = self.next_local_id.wrapping_add(1).max(1);
        id
    }
}

pub fn parse_session_id(output: &str) -> Option<String> {
    let start = output.find('[')?;
    let rest = &output[start + 1..];
    let end = rest.find(']')?;
    let id = &rest[..end];
    if !id.is_empty() && id.bytes().all(|b| b.is_ascii_digit()) {
        Some(id.to_string())
    } else {
        None
    }
}

fn sanitize_token(raw: &str) -> Result<String, String> {
    let clean: String = raw
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        .collect();
    if clean.is_empty() {
        Err("Invalid package identifier".to_string())
    } else {
        Ok(clean)
    }
}

fn sanitize_split_name(raw: &str, idx: usize) -> String {
    let tail = raw.rsplit('/').next().unwrap_or(raw);
    let clean: String = tail
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') {
                c
            } else {
                '_'
            }
        })
        .collect();
    if clean.to_ascii_lowercase().ends_with(".apk") && clean.len() > 4 {
        clean
    } else {
        format!("split_{idx}.apk")
    }
}

fn sanitize_component(raw: &str) -> String {
    let clean: String = raw
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-' | '/' | '$'))
        .collect();
    if let Some((pkg, cls)) = clean.split_once('/') {
        if !pkg.is_empty() && !cls.is_empty() {
            return clean;
        }
    }
    String::new()
}

pub fn parse_display_size(wm_size_output: &str) -> Option<(i32, i32)> {
    let mut physical: Option<(i32, i32)> = None;
    let mut override_sz: Option<(i32, i32)> = None;
    for line in wm_size_output.lines() {
        let trimmed = line.trim();
        let parse_pair = |raw: &str| -> Option<(i32, i32)> {
            let (w_str, h_str) = raw.trim().split_once('x')?;
            let w = w_str.trim().parse::<i32>().ok()?;
            let h = h_str.trim().parse::<i32>().ok()?;
            if w > 0 && h > 0 {
                Some((w, h))
            } else {
                None
            }
        };
        if let Some(rest) = trimmed.strip_prefix("Override size:") {
            override_sz = parse_pair(rest);
        } else if let Some(rest) = trimmed.strip_prefix("Physical size:") {
            physical = parse_pair(rest);
        }
    }
    override_sz.or(physical)
}

pub fn compute_portrait_box_bounds(width: i32, height: i32) -> Option<(i32, i32, i32, i32)> {
    if width <= height || width < 320 || height < 320 {
        return None;
    }
    let margin_y = (height / 50).clamp(0, 32);
    let top = margin_y;
    let bottom = height - margin_y;
    let box_h = bottom - top;
    let box_w = ((box_h * 9) / 16).clamp(240, width - 32);
    let left = (width - box_w) / 2;
    let right = left + box_w;
    Some((left, top, right, bottom))
}

fn is_pkg_boundary_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-')
}

fn contains_package_token(line: &str, pkg: &str) -> bool {
    if pkg.is_empty() {
        return false;
    }
    let bytes = line.as_bytes();
    for (start, _) in line.match_indices(pkg) {
        let end = start + pkg.len();
        let before_ok = start == 0 || !is_pkg_boundary_char(bytes[start - 1]);
        let after_ok = bytes.get(end).map_or(true, |&b| !is_pkg_boundary_char(b));
        if before_ok && after_ok {
            return true;
        }
    }
    false
}

fn extract_digits_after(s: &str, marker: &str) -> Option<i32> {
    let mut rest = s;
    while let Some(idx) = rest.find(marker) {
        let after = &rest[idx + marker.len()..];
        let digits: String = after.chars().take_while(|c| c.is_ascii_digit()).collect();
        if !digits.is_empty() {
            if let Ok(id) = digits.parse::<i32>() {
                if id > 0 {
                    return Some(id);
                }
            }
        }
        rest = after;
    }
    None
}

pub fn parse_task_id_for_package(dump: &str, pkg: &str) -> Option<i32> {
    for line in dump.lines() {
        if !contains_package_token(line, pkg) {
            continue;
        }
        if let Some(id) = extract_digits_after(line, "taskId=")
            .or_else(|| extract_digits_after(line, "#"))
        {
            return Some(id);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_inv_mod_2_32() {
        for x in [3u32, 17, 65537, 0xDEAD_BEEF, 0xFFFF_FFFF] {
            let inv = inv_mod_2_32(x);
            assert_eq!(x.wrapping_mul(inv), 1);
        }
    }

    #[test]
    fn test_parse_session_id() {
        assert_eq!(
            parse_session_id("Success: created install session [194827162]"),
            Some("194827162".to_string())
        );
        assert_eq!(parse_session_id("Failure [INSTALL_FAILED]"), None);
    }

    #[test]
    fn test_parse_display_size_prefers_override() {
        assert_eq!(
            parse_display_size("Physical size: 3840x2160\nOverride size: 1920x1080\n"),
            Some((1920, 1080))
        );
        assert_eq!(
            parse_display_size("Physical size: 1280x720"),
            Some((1280, 720))
        );
        assert_eq!(parse_display_size("Unknown"), None);
    }

    #[test]
    fn test_compute_portrait_box_bounds() {
        assert_eq!(
            compute_portrait_box_bounds(1920, 1080),
            Some((668, 21, 1251, 1059))
        );
        assert_eq!(
            compute_portrait_box_bounds(1280, 720),
            Some((445, 14, 834, 706))
        );
        assert_eq!(compute_portrait_box_bounds(1080, 1920), None);
    }

    #[test]
    fn test_parse_task_id_for_package() {
        let android13 = "\
          * Task{a1b2c3d #108 type=standard A=10214:com.example.app.pro U=0 visible=true}\n\
          * Task{f9e8d7c #215 type=standard A=10215:com.example.app U=0 visible=true}";
        assert_eq!(parse_task_id_for_package(android13, "com.example.app"), Some(215));

        let android9 = "TaskRecord{b123 #42 A=com.demo.player U=0 StackId=1 sz=1}";
        assert_eq!(parse_task_id_for_package(android9, "com.demo.player"), Some(42));

        let stack_list = "taskId=77: com.demo.player/com.demo.MainActivity bounds=[0,0][1920,1080]";
        assert_eq!(parse_task_id_for_package(stack_list, "com.demo.player"), Some(77));
    }
}
