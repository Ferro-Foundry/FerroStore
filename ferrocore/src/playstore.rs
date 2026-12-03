use crate::adb::{AdbKeyPair, LoopbackAdbClient};
use crate::catalog::{api_agent, StoreAppDto};
use serde::Serialize;
use std::fs::{self, File};
use std::io::{BufReader, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AuroraSessionDto {
    pub email: String,
    pub auth_token: String,
    pub gsf_id: String,
    pub dispenser_url: String,
}

fn build_aurora_device_properties(model: &str, sdk_int: i32, supported_abis: &[String]) -> String {
    let platforms = if supported_abis.is_empty() {
        "armeabi-v7a,armeabi".to_string()
    } else {
        supported_abis.join(",")
    };
    let release = match sdk_int {
        28 => "9",
        29 => "10",
        30 => "11",
        31 => "12",
        32 => "12L",
        33 => "13",
        34 => "14",
        35 => "15",
        _ => "11",
    };

    serde_json::json!({
        "UserReadableName": format!("Android TV ({model})"),
        "Build.HARDWARE": "amlogic",
        "Build.RADIO": "unknown",
        "Build.BOOTLOADER": "unknown",
        "Build.BRAND": "google",
        "Build.DEVICE": "sabrina",
        "Build.MODEL": "Chromecast",
        "Build.MANUFACTURER": "Google",
        "Build.PRODUCT": "sabrina_prod",
        "Build.ID": "STTE.220920.016.H1",
        "Build.TAGS": "release-keys",
        "Build.TYPE": "user",
        "Build.FINGERPRINT": format!("google/sabrina_prod/sabrina:{release}/STTE.220920.016.H1/9214957:user/release-keys"),
        "Build.DISPLAY": format!("STTE.220920.016.H1 release-keys"),
        "Build.VERSION.RELEASE": release,
        "Build.VERSION.SDK_INT": sdk_int.to_string(),
        "GSF.version": "240812037",
        "Vending.version": "84022636",
        "Vending.versionString": "40.2.26-31 [0] [PR] 616849621",
        "Screen.Density": "320",
        "Screen.Width": "1920",
        "Screen.Height": "1080",
        "Platforms": platforms,
        "SharedLibraries": "android.test.base,org.apache.http.legacy,com.google.android.gms",
        "Features": "android.software.leanback,android.hardware.type.television,android.hardware.wifi,android.hardware.faketouch,android.hardware.bluetooth",
        "Locales": "en_US,en_IN",
        "GL.Version": "196610",
        "GL.Extensions": "GL_OES_EGL_image,GL_OES_compressed_ETC1_RGB8_texture,GL_OES_depth24",
        "Client": "android-google",
        "Roaming": "mobile-notroaming",
        "TimeZone": "Asia/Kolkata",
        "CellOperator": "310",
        "SimOperator": "38"
    })
    .to_string()
}

/// Acquires an anonymous Play session token from an Aurora token dispenser using a complete
/// Android TV (Chromecast with Google TV / Leanback) device properties profile.
pub fn acquire_aurora_session(
    dispenser_url: &str,
    model: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<AuroraSessionDto, String> {
    let url = dispenser_url.trim();
    if !url.starts_with("http") {
        return Err("Invalid dispenser URL".to_string());
    }

    let payload = build_aurora_device_properties(model, sdk_int, supported_abis);
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(12))
        .timeout_read(Duration::from_secs(25))
        .user_agent("com.aurora.store-4.6.4-72")
        .build();

    let resp = match agent
        .post(url)
        .set("Content-Type", "application/json; charset=utf-8")
        .set("Accept", "application/json")
        .send_string(&payload)
    {
        Ok(r) => r,
        Err(ureq::Error::Status(code, r)) => {
            let body_snippet: String = r
                .into_string()
                .unwrap_or_default()
                .trim()
                .chars()
                .take(120)
                .collect();
            // Some self-hosted Aurora dispensers accept GET /api/auth with default profile
            if let Ok(get_resp) = agent.get(url).set("Accept", "application/json").call() {
                get_resp
            } else {
                return Err(format!(
                    "Aurora dispenser HTTP {code} ({body_snippet}) — try a custom dispenser URL or sign in with your Google Account"
                ));
            }
        }
        Err(e) => {
            return Err(format!(
                "Aurora dispenser unreachable ({e}) — check network or sign in with your Google Account"
            ));
        }
    };

    let body = resp
        .into_string()
        .map_err(|e| format!("Dispenser read error: {e}"))?;
    let val: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Invalid dispenser JSON: {e}"))?;
    let auth = val
        .get("auth")
        .or_else(|| val.get("authToken"))
        .or_else(|| val.get("aasToken"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    if auth.is_empty() {
        return Err("Dispenser returned empty auth token — try Google Account sign-in".to_string());
    }
    let email = val
        .get("email")
        .and_then(|v| v.as_str())
        .unwrap_or("anonymous@aurora")
        .to_string();
    let gsf_id = val
        .get("gsfId")
        .or_else(|| val.get("androidId"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    Ok(AuroraSessionDto {
        email,
        auth_token: auth,
        gsf_id,
        dispenser_url: url.to_string(),
    })
}

/// Exchanges a Google AAS token (`aas_et/...`) or OAuth token directly against Google's
/// `android.clients.google.com/auth` endpoint for a Play FDFE bearer token.
pub fn exchange_google_token_for_play(
    email: &str,
    aas_or_oauth_token: &str,
    gsf_id: &str,
    sdk_int: i32,
) -> Result<AuroraSessionDto, String> {
    let raw_tok = aas_or_oauth_token.trim();
    if raw_tok.is_empty() {
        return Err("Token is empty".to_string());
    }
    let clean_email = if email.trim().is_empty() {
        "user@gmail.com"
    } else {
        email.trim()
    };

    let mut form = format!(
        "accountType=HOSTED_OR_GOOGLE&Email={}&Token={}&has_permission=1&service={}&source=android&app=com.android.vending&client_sig=38918a453d07199354f8b19af05ec6562ced5788&device_country=in&operatorCountry=in&lang=en_US&sdk_version={sdk_int}",
        percent_encode(clean_email),
        percent_encode(raw_tok),
        percent_encode("oauth2:https://www.googleapis.com/auth/googleplay")
    );
    if !gsf_id.trim().is_empty() {
        form.push_str(&format!("&androidId={}", percent_encode(gsf_id.trim())));
    }

    let resp = api_agent()
        .post("https://android.clients.google.com/auth")
        .set("Content-Type", "application/x-www-form-urlencoded")
        .set("User-Agent", "GoogleAuth/1.4 (sabrina STTE.220920.016.H1)")
        .send_string(&form)
        .map_err(|e| format!("Google Auth exchange failed: {e}"))?;

    let text = resp
        .into_string()
        .map_err(|e| format!("Google Auth read error: {e}"))?;

    let mut auth_token = String::new();
    let mut resolved_email = clean_email.to_string();
    for line in text.lines() {
        if let Some(v) = line.strip_prefix("Auth=") {
            auth_token = v.trim().to_string();
        } else if let Some(e) = line.strip_prefix("Email=") {
            if !e.trim().is_empty() {
                resolved_email = e.trim().to_string();
            }
        }
    }

    if auth_token.is_empty() {
        // If the caller already passed a valid Play bearer token, use it directly
        if !raw_tok.starts_with("aas_et/") && raw_tok.len() > 30 {
            auth_token = raw_tok.to_string();
        } else {
            return Err("Google Auth did not return a Play Auth= token (check AAS token / GSF ID)".to_string());
        }
    }

    Ok(AuroraSessionDto {
        email: resolved_email,
        auth_token,
        gsf_id: gsf_id.trim().to_string(),
        dispenser_url: "google-direct".to_string(),
    })
}

fn apply_fdfe_headers(
    req: ureq::Request,
    auth_token: &str,
    gsf_id: &str,
    sdk_int: i32,
) -> ureq::Request {
    let ua = format!(
        "Android-FDFE/1.0 (api={sdk_int}; pack=com.android.vending; sdk={sdk_int}; dev=sabrina; hardware=amlogic; product=sabrina_prod; vcode=84022636; vname=40.2.26-31 [0] [PR] 616849621)"
    );
    let mut r = req
        .set("Authorization", &format!("Bearer {}", auth_token.trim()))
        .set("X-DFE-Client-Id", "am-android-google")
        .set("X-DFE-SmallestScreenWidthDp", "540")
        .set("X-DFE-Filter-Level", "3")
        .set("Accept-Language", "en-US")
        .set("User-Agent", &ua);
    if !gsf_id.trim().is_empty() {
        r = r.set("X-DFE-Device-Id", gsf_id.trim());
    }
    r
}

pub fn play_search(
    auth_token: &str,
    gsf_id: &str,
    query: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<Vec<StoreAppDto>, String> {
    if auth_token.trim().is_empty() {
        return Err("No Play session active — open Sources to sign in (Anonymous or Google Account)".to_string());
    }
    let encoded_q = percent_encode(query.trim());
    let url = format!("https://android.clients.google.com/fdfe/search?c=3&q={encoded_q}");
    let req = apply_fdfe_headers(api_agent().get(&url), auth_token, gsf_id, sdk_int);
    let resp = req
        .call()
        .map_err(|e| format!("Play FDFE search failed: {e}"))?;

    let mut bytes = Vec::new();
    std::io::Read::read_to_end(&mut resp.into_reader(), &mut bytes)
        .map_err(|e| format!("Play search read failed: {e}"))?;

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let abis_label = if supported_abis.is_empty() {
        "universal".to_string()
    } else {
        supported_abis.join(", ")
    };

    let mut docs = Vec::new();
    collect_doc_v2(&bytes, 0, &mut docs);

    let mut out = Vec::new();
    for doc in docs {
        if doc.package_name.is_empty() || doc.title.is_empty() || doc.version_code <= 0 {
            continue;
        }
        if out.iter().any(|existing: &StoreAppDto| existing.package_name == doc.package_name) {
            continue;
        }
        let hint = format!(
            "{} {} {}",
            doc.title.to_ascii_lowercase(),
            doc.package_name.to_ascii_lowercase(),
            doc.description.to_ascii_lowercase()
        );
        let compat = if hint.contains(" tv") || hint.contains("leanback") || hint.contains("firetv") {
            "TV_NATIVE"
        } else {
            "TV_COMPATIBLE"
        };

        out.push(StoreAppDto {
            package_name: doc.package_name.clone(),
            name: doc.title,
            summary: if doc.creator.is_empty() {
                "Google Play Store".to_string()
            } else {
                format!("By {} • Google Play", doc.creator)
            },
            description: if doc.description.is_empty() {
                "Fetched via Play Store FDFE".to_string()
            } else {
                doc.description.chars().take(1200).collect()
            },
            category: "Play Store".to_string(),
            source: "PLAY".to_string(),
            repo_name: "Google Play".to_string(),
            version_name: if doc.version_string.is_empty() {
                doc.version_code.to_string()
            } else {
                doc.version_string
            },
            version_code: doc.version_code,
            download_url: format!("play://{}:{}", doc.package_name, doc.version_code),
            sha256: String::new(),
            size_bytes: doc.install_size,
            icon_url: doc.icon_url,
            compat_tier: compat.to_string(),
            abis: abis_label.clone(),
            min_sdk: 21,
            updated_epoch_ms: now_ms,
        });
        if out.len() >= 40 {
            break;
        }
    }

    Ok(out)
}

pub fn play_download_and_install(
    key_dir: &Path,
    host: &str,
    port: u16,
    auth_token: &str,
    gsf_id: &str,
    package_name: &str,
    version_code: i64,
    sdk_int: i32,
    supported_abis: &[String],
    cache_dir: &Path,
    mut on_progress: impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    if auth_token.trim().is_empty() {
        return Err("No Play session active — open Sources to sign in (Anonymous or Google Account)".to_string());
    }
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let agent = api_agent();

    on_progress("Play FDFE: acquiring delivery token...", 0, 0);
    let purchase_url = "https://android.clients.google.com/fdfe/purchase";
    let form = format!("ot=1&doc={}&vc={}", percent_encode(package_name), version_code);
    let p_resp = apply_fdfe_headers(
        agent
            .post(purchase_url)
            .set("Content-Type", "application/x-www-form-urlencoded"),
        auth_token,
        gsf_id,
        sdk_int,
    )
    .send_string(&form)
    .map_err(|e| format!("Play purchase failed: {e}"))?;

    let mut p_bytes = Vec::new();
    std::io::Read::read_to_end(&mut p_resp.into_reader(), &mut p_bytes)
        .map_err(|e| format!("Play purchase read failed: {e}"))?;

    let mut delivery = parse_delivery_data(&p_bytes);
    if delivery.download_url.is_empty() {
        let dl_token = extract_download_token(&p_bytes).unwrap_or_default();
        let mut del_url = format!(
            "https://android.clients.google.com/fdfe/delivery?ot=1&doc={}&vc={}",
            percent_encode(package_name),
            version_code
        );
        if !dl_token.is_empty() {
            del_url.push_str(&format!("&dt={}", percent_encode(&dl_token)));
        }
        let d_resp = apply_fdfe_headers(agent.get(&del_url), auth_token, gsf_id, sdk_int)
            .call()
            .map_err(|e| format!("Play delivery failed: {e}"))?;
        let mut d_bytes = Vec::new();
        std::io::Read::read_to_end(&mut d_resp.into_reader(), &mut d_bytes)
            .map_err(|e| format!("Play delivery read failed: {e}"))?;
        delivery = parse_delivery_data(&d_bytes);
    }

    if delivery.download_url.is_empty() {
        return Err("Play delivery returned no APK URL (paid/restricted app or expired session)".to_string());
    }

    let mut targets: Vec<(String, String, i64)> = vec![(
        "base.apk".to_string(),
        delivery.download_url,
        delivery.download_size,
    )];
    for split in delivery.splits {
        if is_compatible_play_split(&split.name, supported_abis) {
            let fname = if split.name.ends_with(".apk") {
                split.name
            } else {
                format!("{}.apk", split.name)
            };
            targets.push((fname, split.download_url, split.size));
        }
    }

    let staging_dir = cache_dir.join("play_staging");
    fs::create_dir_all(&staging_dir).map_err(|e| format!("create play_staging failed: {e}"))?;
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);

    let mut downloaded: Vec<(String, PathBuf, u64)> = Vec::new();
    let res = (|| -> Result<String, String> {
        for (idx, (name, dl_url, expected)) in targets.iter().enumerate() {
            on_progress(&format!("Downloading {name}..."), 0, *expected);
            let mut req = agent.get(dl_url);
            if !delivery.cookie_header.is_empty() {
                req = req.set("Cookie", &delivery.cookie_header);
            }
            let resp = req
                .call()
                .map_err(|e| format!("Play CDN download ({name}) failed: {e}"))?;
            let total = resp
                .header("Content-Length")
                .and_then(|v| v.parse::<i64>().ok())
                .unwrap_or(*expected);

            let out_path = staging_dir.join(format!("play_{stamp}_{idx}.apk"));
            let mut out_f =
                File::create(&out_path).map_err(|e| format!("create split file failed: {e}"))?;
            let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
            let mut buf = [0u8; 32 * 1024];
            let mut written: u64 = 0;
            let mut last_tick = Instant::now();

            loop {
                let n = std::io::Read::read(&mut reader, &mut buf)
                    .map_err(|e| format!("read {name} failed: {e}"))?;
                if n == 0 {
                    break;
                }
                out_f
                    .write_all(&buf[..n])
                    .map_err(|e| format!("write {name} failed: {e}"))?;
                written += n as u64;
                if last_tick.elapsed() >= Duration::from_millis(120) {
                    on_progress(&format!("Downloading {name}..."), written as i64, total);
                    last_tick = Instant::now();
                }
            }
            out_f.flush().map_err(|e| format!("flush {name} failed: {e}"))?;
            downloaded.push((name.clone(), out_path, written));
        }

        let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
            on_progress("Approve 'Allow USB debugging' on TV...", 0, 0);
        })?;
        let mut last_tick = Instant::now();
        let out = adb.install_split_files(&downloaded, |split_name, written, total| {
            if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                on_progress(&format!("Installing {split_name}..."), written as i64, total as i64);
                last_tick = Instant::now();
            }
        })?;
        Ok(format!("Installed from Play ({} splits): {out}", downloaded.len()))
    })();

    for (_, p, _) in downloaded {
        let _ = fs::remove_file(p);
    }
    res
}

fn is_compatible_play_split(split_name: &str, supported_abis: &[String]) -> bool {
    let lower = split_name.to_ascii_lowercase();
    let known_abis = ["arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86"];
    if let Some(matched_abi) = known_abis.iter().find(|abi| lower.contains(*abi)) {
        let normalized = matched_abi.replace('_', "-");
        return supported_abis.iter().any(|s| s.eq_ignore_ascii_case(&normalized));
    }
    let skip_densities = ["config.ldpi", "config.mdpi", "config.xxxhdpi"];
    if skip_densities.iter().any(|d| lower.starts_with(d)) {
        return false;
    }
    true
}

#[derive(Default, Clone)]
struct ParsedDoc {
    package_name: String,
    title: String,
    creator: String,
    description: String,
    version_code: i64,
    version_string: String,
    install_size: i64,
    icon_url: String,
}

#[derive(Default)]
struct DeliveryData {
    download_url: String,
    download_size: i64,
    cookie_header: String,
    splits: Vec<DeliverySplit>,
}

#[derive(Default)]
struct DeliverySplit {
    name: String,
    download_url: String,
    size: i64,
}

struct ProtoCursor<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> ProtoCursor<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    fn read_varint(&mut self) -> Option<u64> {
        let mut val: u64 = 0;
        let mut shift = 0u32;
        while self.pos < self.buf.len() && shift < 64 {
            let b = self.buf[self.pos];
            self.pos += 1;
            val |= ((b & 0x7F) as u64) << shift;
            if (b & 0x80) == 0 {
                return Some(val);
            }
            shift += 7;
        }
        None
    }

    fn next_field(&mut self) -> Option<(u32, u8)> {
        let tag = self.read_varint()?;
        let field_num = (tag >> 3) as u32;
        let wire_type = (tag & 0x07) as u8;
        if field_num == 0 {
            None
        } else {
            Some((field_num, wire_type))
        }
    }

    fn read_bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.read_varint()? as usize;
        if self.pos.saturating_add(len) > self.buf.len() {
            self.pos = self.buf.len();
            return None;
        }
        let slice = &self.buf[self.pos..self.pos + len];
        self.pos += len;
        Some(slice)
    }

    fn skip_field(&mut self, wire_type: u8) -> bool {
        match wire_type {
            0 => self.read_varint().is_some(),
            1 => {
                if self.pos + 8 <= self.buf.len() {
                    self.pos += 8;
                    true
                } else {
                    false
                }
            }
            2 => self.read_bytes().is_some(),
            5 => {
                if self.pos + 4 <= self.buf.len() {
                    self.pos += 4;
                    true
                } else {
                    false
                }
            }
            _ => false,
        }
    }
}

fn collect_doc_v2(buf: &[u8], depth: usize, out: &mut Vec<ParsedDoc>) {
    if depth > 6 || out.len() >= 60 {
        return;
    }
    if let Some(doc) = try_parse_doc_v2(buf) {
        out.push(doc);
    }
    let mut cur = ProtoCursor::new(buf);
    while let Some((_, wt)) = cur.next_field() {
        if wt == 2 {
            if let Some(sub) = cur.read_bytes() {
                if sub.len() >= 12 {
                    collect_doc_v2(sub, depth + 1, out);
                }
            }
        } else if !cur.skip_field(wt) {
            break;
        }
    }
}

fn try_parse_doc_v2(buf: &[u8]) -> Option<ParsedDoc> {
    let mut doc = ParsedDoc::default();
    let mut cur = ProtoCursor::new(buf);
    while let Some((field, wt)) = cur.next_field() {
        match (field, wt) {
            (1, 2) => {
                let s = std::str::from_utf8(cur.read_bytes()?).ok()?;
                if is_valid_pkg_id(s) {
                    doc.package_name = s.to_string();
                }
            }
            (5, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    doc.title = s.to_string();
                }
            }
            (6, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    doc.creator = s.to_string();
                }
            }
            (10, 2) => {
                if let Some((img_type, img_url)) = parse_doc_image(cur.read_bytes()?) {
                    if !img_url.is_empty() && (img_type == 4 || doc.icon_url.is_empty()) {
                        doc.icon_url = img_url;
                    }
                }
            }
            (13, 2) => {
                parse_doc_details(cur.read_bytes()?, &mut doc);
            }
            (22, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    doc.description = strip_html_tags(s);
                }
            }
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
    if !doc.package_name.is_empty() && !doc.title.is_empty() && doc.version_code > 0 {
        Some(doc)
    } else {
        None
    }
}

fn parse_doc_image(buf: &[u8]) -> Option<(u64, String)> {
    let mut cur = ProtoCursor::new(buf);
    let mut img_type = 0u64;
    let mut url = String::new();
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (1, 0) => img_type = cur.read_varint()?,
            (5, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    if s.starts_with("http") {
                        url = s.to_string();
                    }
                }
            }
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
    Some((img_type, url))
}

fn parse_doc_details(buf: &[u8], doc: &mut ParsedDoc) {
    let mut cur = ProtoCursor::new(buf);
    while let Some((f, wt)) = cur.next_field() {
        if f == 1 && wt == 2 {
            if let Some(app_buf) = cur.read_bytes() {
                parse_app_details(app_buf, doc);
            }
        } else if !cur.skip_field(wt) {
            break;
        }
    }
}

fn parse_app_details(buf: &[u8], doc: &mut ParsedDoc) {
    let mut cur = ProtoCursor::new(buf);
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (3, 0) => {
                if let Some(vc) = cur.read_varint() {
                    doc.version_code = vc as i64;
                }
            }
            (4, 2) => {
                if let Some(b) = cur.read_bytes() {
                    if let Ok(s) = std::str::from_utf8(b) {
                        doc.version_string = s.to_string();
                    }
                }
            }
            (9, 0) => {
                if let Some(sz) = cur.read_varint() {
                    doc.install_size = sz as i64;
                }
            }
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
}

fn extract_download_token(buf: &[u8]) -> Option<String> {
    let mut cur = ProtoCursor::new(buf);
    while let Some((f, wt)) = cur.next_field() {
        if wt == 2 {
            let sub = cur.read_bytes()?;
            if f == 5 {
                if let Ok(s) = std::str::from_utf8(sub) {
                    if s.len() > 16 && s.is_ascii() {
                        return Some(s.to_string());
                    }
                }
            }
            if let Some(found) = extract_download_token(sub) {
                return Some(found);
            }
        } else if !cur.skip_field(wt) {
            break;
        }
    }
    None
}

fn parse_delivery_data(buf: &[u8]) -> DeliveryData {
    let mut out = DeliveryData::default();
    scan_delivery_submsg(buf, 0, &mut out);
    out
}

fn scan_delivery_submsg(buf: &[u8], depth: usize, out: &mut DeliveryData) {
    if depth > 6 {
        return;
    }
    let mut cur = ProtoCursor::new(buf);
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (1, 0) => {
                if out.download_size == 0 {
                    if let Some(sz) = cur.read_varint() {
                        out.download_size = sz as i64;
                    }
                }
            }
            (3, 2) => {
                if let Some(b) = cur.read_bytes() {
                    if let Ok(s) = std::str::from_utf8(b) {
                        if s.starts_with("http") && out.download_url.is_empty() {
                            out.download_url = s.to_string();
                        }
                    }
                    scan_delivery_submsg(b, depth + 1, out);
                }
            }
            (5, 2) => {
                if let Some(b) = cur.read_bytes() {
                    if let Some((cname, cval)) = parse_cookie_msg(b) {
                        if !cname.is_empty() && !cval.is_empty() && out.cookie_header.is_empty() {
                            out.cookie_header = format!("{cname}={cval}");
                        }
                    }
                    scan_delivery_submsg(b, depth + 1, out);
                }
            }
            (15, 2) => {
                if let Some(b) = cur.read_bytes() {
                    if let Some(split) = parse_split_msg(b) {
                        out.splits.push(split);
                    }
                }
            }
            (_, 2) => {
                if let Some(b) = cur.read_bytes() {
                    scan_delivery_submsg(b, depth + 1, out);
                }
            }
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
}

fn parse_cookie_msg(buf: &[u8]) -> Option<(String, String)> {
    let mut cur = ProtoCursor::new(buf);
    let mut name = String::new();
    let mut val = String::new();
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (1, 2) => name = std::str::from_utf8(cur.read_bytes()?).ok()?.to_string(),
            (2, 2) => val = std::str::from_utf8(cur.read_bytes()?).ok()?.to_string(),
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
    Some((name, val))
}

fn parse_split_msg(buf: &[u8]) -> Option<DeliverySplit> {
    let mut cur = ProtoCursor::new(buf);
    let mut split = DeliverySplit::default();
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (1, 2) => split.name = std::str::from_utf8(cur.read_bytes()?).ok()?.to_string(),
            (2, 0) => split.size = cur.read_varint()? as i64,
            (4, 2) => {
                let u = std::str::from_utf8(cur.read_bytes()?).ok()?;
                if u.starts_with("http") {
                    split.download_url = u.to_string();
                }
            }
            _ => {
                if !cur.skip_field(wt) {
                    break;
                }
            }
        }
    }
    if !split.name.is_empty() && !split.download_url.is_empty() {
        Some(split)
    } else {
        None
    }
}

fn is_valid_pkg_id(s: &str) -> bool {
    s.len() >= 3
        && s.contains('.')
        && !s.contains('/')
        && !s.contains(' ')
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

fn strip_html_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => {
                in_tag = false;
                out.push(' ');
            }
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else if b == b' ' {
            out.push('+');
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}
