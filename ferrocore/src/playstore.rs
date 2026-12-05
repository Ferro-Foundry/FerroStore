use crate::adb::{AdbKeyPair, LoopbackAdbClient};
use crate::cancel::check_cancelled;
use crate::catalog::{api_agent, clean_app_description, download_agent, StoreAppDto};
use serde::Serialize;
use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::{BufReader, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AuroraSessionDto {
    pub email: String,
    pub auth_token: String,
    pub gsf_id: String,
    pub dispenser_url: String,
    pub device_checkin_token: String,
    pub device_config_token: String,
    pub dfe_cookie: String,
}

#[derive(Default, Clone)]
struct PlayAuthContext {
    auth_token: String,
    gsf_id: String,
    checkin_token: String,
    config_token: String,
    dfe_cookie: String,
}

impl PlayAuthContext {
    fn parse(auth_or_json: &str, fallback_gsf_id: &str) -> Self {
        let trimmed = auth_or_json.trim();
        if trimmed.starts_with('{') {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(trimmed) {
                let auth_token = v
                    .get("authToken")
                    .or_else(|| v.get("auth_token"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let gsf_id = v
                    .get("gsfId")
                    .or_else(|| v.get("gsf_id"))
                    .and_then(|x| x.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| fallback_gsf_id.trim())
                    .to_string();
                let checkin_token = v
                    .get("deviceCheckinToken")
                    .or_else(|| v.get("deviceCheckInConsistencyToken"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let config_token = v
                    .get("deviceConfigToken")
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let dfe_cookie = v
                    .get("dfeCookie")
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                return Self {
                    auth_token,
                    gsf_id,
                    checkin_token,
                    config_token,
                    dfe_cookie,
                };
            }
        }
        Self {
            auth_token: trimmed.to_string(),
            gsf_id: fallback_gsf_id.trim().to_string(),
            ..Default::default()
        }
    }
}

fn is_arm64_device(supported_abis: &[String]) -> bool {
    supported_abis
        .iter()
        .any(|a| a.eq_ignore_ascii_case("arm64-v8a"))
}

fn build_aurora_device_properties(model: &str, sdk_int: i32, supported_abis: &[String]) -> String {
    if !is_arm64_device(supported_abis) {
        let platforms = if supported_abis.is_empty() {
            "armeabi-v7a,armeabi".to_string()
        } else {
            supported_abis.join(",")
        };
        return serde_json::json!({
            "UserReadableName": format!("FerroStore ({model} 32-bit)"),
            "Build.HARDWARE": "qcom",
            "Build.RADIO": "M8953",
            "Build.BOOTLOADER": "0xC000",
            "Build.BRAND": "motorola",
            "Build.DEVICE": "sanders",
            "Build.MODEL": "Moto G (5S) Plus",
            "Build.MANUFACTURER": "motorola",
            "Build.PRODUCT": "sanders_retail",
            "Build.ID": "TP1A.220624.014",
            "Build.TAGS": "release-keys",
            "Build.TYPE": "user",
            "Build.FINGERPRINT": "motorola/sanders_retail/sanders:13/TP1A.220624.014/5e7a:user/release-keys",
            "Build.DISPLAY": "TP1A.220624.014",
            "Build.VERSION.RELEASE": "13",
            "Build.VERSION.SDK_INT": "33",
            "GSF.version": "240812037",
            "Vending.version": "84022636",
            "Vending.versionString": "40.2.26-31 [0] [PR] 616849621",
            "Screen.Density": "480",
            "Screen.Width": "1080",
            "Screen.Height": "1920",
            "Screen.Layout": "2",
            "Platforms": platforms,
            "SharedLibraries": "android.test.base,org.apache.http.legacy,com.google.android.gms",
            "Features": "android.hardware.touchscreen,android.hardware.touchscreen.multitouch,android.hardware.wifi,android.hardware.bluetooth,android.hardware.camera,android.hardware.location,android.hardware.screen.portrait,android.hardware.screen.landscape,android.software.webview,android.hardware.faketouch",
            "Locales": "en_US,en_IN",
            "GL.Version": "196610",
            "GL.Extensions": "GL_OES_EGL_image,GL_OES_compressed_ETC1_RGB8_texture,GL_OES_depth24",
            "Client": "android-google",
            "Roaming": "mobile-notroaming",
            "TimeZone": "Asia/Kolkata",
            "CellOperator": "310",
            "SimOperator": "38"
        })
        .to_string();
    }

    let platforms = if supported_abis.is_empty() {
        "arm64-v8a,armeabi-v7a,armeabi".to_string()
    } else {
        supported_abis.join(",")
    };
    let effective_sdk = sdk_int.max(33);
    let release = match effective_sdk {
        28 => "9",
        29 => "10",
        30 => "11",
        31 => "12",
        32 => "12L",
        33 => "13",
        34 => "14",
        35 => "15",
        _ => "14",
    };

    serde_json::json!({
        "UserReadableName": format!("FerroStore ({model})"),
        "Build.HARDWARE": "lynx",
        "Build.RADIO": "g5123b-122866-230824-B-10700208",
        "Build.BOOTLOADER": "lynx-1.2-10523285",
        "Build.BRAND": "google",
        "Build.DEVICE": "lynx",
        "Build.MODEL": "Pixel 7a",
        "Build.MANUFACTURER": "Google",
        "Build.PRODUCT": "lynx",
        "Build.ID": "UP1A.231005.007",
        "Build.TAGS": "release-keys",
        "Build.TYPE": "user",
        "Build.FINGERPRINT": format!("google/lynx/lynx:{release}/UP1A.231005.007/10754064:user/release-keys"),
        "Build.DISPLAY": "UP1A.231005.007 release-keys",
        "Build.VERSION.RELEASE": release,
        "Build.VERSION.SDK_INT": effective_sdk.to_string(),
        "GSF.version": "240812037",
        "Vending.version": "84022636",
        "Vending.versionString": "40.2.26-31 [0] [PR] 616849621",
        "Screen.Density": "420",
        "Screen.Width": "1080",
        "Screen.Height": "2400",
        "Screen.Layout": "2",
        "Platforms": platforms,
        "SharedLibraries": "android.test.base,org.apache.http.legacy,com.google.android.gms",
        "Features": "android.hardware.touchscreen,android.hardware.touchscreen.multitouch,android.hardware.wifi,android.hardware.bluetooth,android.hardware.camera,android.hardware.camera.autofocus,android.hardware.location,android.hardware.location.network,android.hardware.screen.portrait,android.hardware.screen.landscape,android.software.webview,android.hardware.faketouch",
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

    let mut resp_opt: Option<ureq::Response> = None;
    let mut err_msg = String::new();
    for attempt in 0..3 {
        if attempt > 0 {
            std::thread::sleep(Duration::from_millis(650 * attempt as u64));
        }
        match agent
            .post(url)
            .set("Content-Type", "application/json; charset=utf-8")
            .set("Accept", "application/json")
            .send_string(&payload)
        {
            Ok(r) => {
                resp_opt = Some(r);
                break;
            }
            Err(ureq::Error::Status(code, r)) => {
                let body_snippet: String = r
                    .into_string()
                    .unwrap_or_default()
                    .trim()
                    .chars()
                    .take(120)
                    .collect();
                err_msg = format!(
                    "Aurora dispenser HTTP {code} ({body_snippet}) — try a custom dispenser URL or sign in with your Google Account"
                );
                if matches!(code, 500 | 502 | 503 | 504) {
                    continue;
                }
                break;
            }
            Err(e) => {
                err_msg = format!(
                    "Aurora dispenser unreachable ({e}) — check network or sign in with your Google Account"
                );
            }
        }
    }
    let resp = match resp_opt {
        Some(r) => r,
        None => {
            if let Ok(get_resp) = agent.get(url).set("Accept", "application/json").call() {
                get_resp
            } else {
                return Err(err_msg);
            }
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
        .or_else(|| val.get("gsf_id"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let device_checkin_token = val
        .get("deviceCheckInConsistencyToken")
        .or_else(|| val.get("deviceCheckinToken"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let device_config_token = val
        .get("deviceConfigToken")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let dfe_cookie = val
        .get("dfeCookie")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    Ok(AuroraSessionDto {
        email,
        auth_token: auth,
        gsf_id,
        dispenser_url: url.to_string(),
        device_checkin_token,
        device_config_token,
        dfe_cookie,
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
        .set("User-Agent", "GoogleAuth/1.4 (lynx UP1A.231005.007)")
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
        device_checkin_token: String::new(),
        device_config_token: String::new(),
        dfe_cookie: String::new(),
    })
}

fn apply_fdfe_headers(
    req: ureq::Request,
    ctx: &PlayAuthContext,
    sdk_int: i32,
    supported_abis: &[String],
) -> ureq::Request {
    let (ua, smallest_dp) = if !is_arm64_device(supported_abis) {
        let abis = if supported_abis.is_empty() {
            "armeabi-v7a;armeabi".to_string()
        } else {
            supported_abis.join(";")
        };
        (
            format!(
                "Android-FDFE/1.0 (api=3,versionCode=84022636,sdk=33,device=sanders,hardware=qcom,product=sanders_retail,platformVersionRelease=13,model=Moto G (5S) Plus,buildId=TP1A.220624.014,isWideScreen=0,supportedAbis={abis})"
            ),
            "360",
        )
    } else {
        let effective_sdk = sdk_int.max(33);
        let release = match effective_sdk {
            28 => "9",
            29 => "10",
            30 => "11",
            31 => "12",
            32 => "12L",
            33 => "13",
            34 => "14",
            35 => "15",
            _ => "14",
        };
        let abis = if supported_abis.is_empty() {
            "arm64-v8a;armeabi-v7a;armeabi".to_string()
        } else {
            supported_abis.join(";")
        };
        (
            format!(
                "Android-FDFE/1.0 (api=3,versionCode=84022636,sdk={effective_sdk},device=lynx,hardware=lynx,product=lynx,platformVersionRelease={release},model=Pixel 7a,buildId=UP1A.231005.007,isWideScreen=0,supportedAbis={abis})"
            ),
            "411",
        )
    };
    let mut r = req
        .set("Authorization", &format!("Bearer {}", ctx.auth_token.trim()))
        .set("X-DFE-Client-Id", "am-android-google")
        .set("X-DFE-SmallestScreenWidthDp", smallest_dp)
        .set("X-DFE-Filter-Level", "3")
        .set("X-DFE-Network-Type", "4")
        .set("X-DFE-Hardware-Accelerated", "true")
        .set("Accept-Language", "en-US")
        .set("User-Agent", &ua);
    if !ctx.gsf_id.is_empty() {
        r = r.set("X-DFE-Device-Id", &ctx.gsf_id);
    }
    if !ctx.checkin_token.is_empty() {
        r = r.set("X-DFE-Device-Checkin-Consistency-Token", &ctx.checkin_token);
    }
    if !ctx.config_token.is_empty() {
        r = r.set("X-DFE-Device-Config-Token", &ctx.config_token);
    }
    if !ctx.dfe_cookie.is_empty() {
        r = r.set("X-DFE-Cookie", &ctx.dfe_cookie);
    }
    r
}

fn doc_to_store_app(doc: ParsedDoc, abis_label: &str, now_ms: i64) -> StoreAppDto {
    let pkg_lower = doc.package_name.to_ascii_lowercase();
    let hint = format!(
        "{} {} {}",
        doc.title.to_ascii_lowercase(),
        pkg_lower,
        doc.description.to_ascii_lowercase()
    );
    let compat = if hint.contains("android tv")
        || hint.contains("google tv")
        || hint.contains("fire tv")
        || hint.contains("leanback")
        || hint.contains("firetv")
        || pkg_lower.ends_with(".tv")
    {
        "TV_NATIVE"
    } else if pkg_lower.starts_with("com.mxtech.videoplayer")
        || pkg_lower.contains("jellyfin")
        || pkg_lower.contains("kodi")
        || pkg_lower.contains("plex")
        || pkg_lower.contains("videolan")
    {
        "TV_COMPATIBLE"
    } else {
        "TOUCH_MOUSE"
    };
    let cleaned_desc = clean_app_description(&doc.description);
    let summary = if doc.creator.is_empty() {
        "Google Play Store".to_string()
    } else {
        format!("By {} • Google Play", doc.creator)
    };
    let ver_code = doc.version_code.max(1);
    let ver_name = if doc.version_string.is_empty() {
        if doc.version_code > 0 {
            doc.version_code.to_string()
        } else {
            "Latest".to_string()
        }
    } else {
        doc.version_string
    };

    StoreAppDto {
        package_name: doc.package_name.clone(),
        name: doc.title,
        summary: summary.clone(),
        description: if cleaned_desc.is_empty() {
            summary
        } else {
            cleaned_desc.chars().take(1800).collect()
        },
        category: "Play Store".to_string(),
        source: "PLAY".to_string(),
        repo_name: "Google Play".to_string(),
        version_name: ver_name,
        version_code: ver_code,
        download_url: format!("play://{}:{}", doc.package_name, ver_code),
        sha256: String::new(),
        size_bytes: doc.install_size,
        icon_url: doc.icon_url,
        compat_tier: compat.to_string(),
        abis: abis_label.to_string(),
        min_sdk: 21,
        updated_epoch_ms: now_ms,
    }
}

fn write_varint(buf: &mut Vec<u8>, mut val: usize) {
    while val >= 0x80 {
        buf.push(((val & 0x7f) as u8) | 0x80);
        val >>= 7;
    }
    buf.push(val as u8);
}

fn fetch_play_bulk_details(
    agent: &ureq::Agent,
    ctx: &PlayAuthContext,
    packages: &[String],
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<Vec<ParsedDoc>, String> {
    if packages.is_empty() {
        return Ok(Vec::new());
    }
    let mut body = Vec::with_capacity(packages.len() * 32);
    for pkg in packages.iter().take(18) {
        let p = pkg.trim();
        if !is_valid_pkg_id(p) {
            continue;
        }
        body.push(0x0A); // field 1 (docid), wire type 2 (length-delimited)
        write_varint(&mut body, p.len());
        body.extend_from_slice(p.as_bytes());
    }
    if body.is_empty() {
        return Ok(Vec::new());
    }
    let resp = apply_fdfe_headers(
        agent
            .post("https://android.clients.google.com/fdfe/bulkDetails")
            .set("Content-Type", "application/x-protobuf"),
        ctx,
        sdk_int,
        supported_abis,
    )
    .send_bytes(&body)
    .map_err(|e| format!("Play bulkDetails failed: {e}"))?;

    let mut bytes = Vec::new();
    std::io::Read::read_to_end(&mut resp.into_reader(), &mut bytes)
        .map_err(|e| format!("Play bulkDetails read failed: {e}"))?;
    let mut docs = Vec::new();
    collect_doc_v2(&bytes, &mut docs);
    Ok(docs)
}

fn play_web_search_packages(agent: &ureq::Agent, query: &str) -> Result<Vec<String>, String> {
    let encoded_q = percent_encode(query.trim());
    let url = format!("https://play.google.com/store/search?q={encoded_q}&c=apps&hl=en&gl=us");
    let resp = agent
        .get(&url)
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        )
        .set("Accept-Language", "en-US,en;q=0.9")
        .call()
        .map_err(|e| format!("Play web search failed: {e}"))?;
    let html = resp
        .into_string()
        .map_err(|e| format!("Play web search read failed: {e}"))?;

    let mut out = Vec::new();
    let trimmed = query.trim();
    if trimmed.contains('.') && is_valid_pkg_id(trimmed) {
        out.push(trimmed.to_string());
    }
    let needle = "/store/apps/details?id=";
    let mut rest = html.as_str();
    while let Some(pos) = rest.find(needle) {
        let after = &rest[pos + needle.len()..];
        let pkg_len = after
            .bytes()
            .take_while(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
            .count();
        if pkg_len >= 3 {
            let pkg = &after[..pkg_len];
            if is_valid_pkg_id(pkg) && !out.iter().any(|p| p == pkg) {
                out.push(pkg.to_string());
                if out.len() >= 15 {
                    break;
                }
            }
        }
        rest = after;
    }
    Ok(out)
}

pub fn play_search(
    auth_token: &str,
    gsf_id: &str,
    query: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<Vec<StoreAppDto>, String> {
    let ctx = PlayAuthContext::parse(auth_token, gsf_id);
    if ctx.auth_token.is_empty() {
        return Err("No Play session active — connect Anonymous or Google Account".to_string());
    }
    let q = query.trim();
    if q.is_empty() {
        return Ok(Vec::new());
    }
    let agent = api_agent();
    let mut docs = Vec::new();
    let mut auth_err: Option<String> = None;

    // Fast path: Play Web Search + single /fdfe/bulkDetails (~0.9s total, avoids slow /fdfe/search 429s)
    if let Ok(mut web_pkgs) = play_web_search_packages(&agent, q) {
        if !is_arm64_device(supported_abis)
            && q.to_ascii_lowercase().contains("instagram")
            && !web_pkgs.iter().any(|p| p == "com.instagram.lite")
        {
            web_pkgs.insert(0, "com.instagram.lite".to_string());
        }
        if !web_pkgs.is_empty() {
            match fetch_play_bulk_details(&agent, &ctx, &web_pkgs, sdk_int, supported_abis) {
                Ok(bulk) if !bulk.is_empty() => {
                    for pkg in &web_pkgs {
                        if let Some(d) = bulk.iter().find(|x| &x.package_name == pkg) {
                            if !docs.iter().any(|x: &ParsedDoc| x.package_name == d.package_name) {
                                docs.push(d.clone());
                            }
                        }
                    }
                    for d in bulk {
                        if !docs.iter().any(|x: &ParsedDoc| x.package_name == d.package_name) {
                            docs.push(d);
                        }
                    }
                }
                Err(e) if e.contains("401") || e.contains("403") => return Err(e),
                Err(e) => {
                    auth_err = Some(e);
                }
                _ => {}
            }
        }
    }

    // Fallback path: classic /fdfe/search if web search gave no compatible results
    if docs.is_empty() {
        let encoded_q = percent_encode(q);
        let url = format!("https://android.clients.google.com/fdfe/search?c=3&q={encoded_q}");
        match apply_fdfe_headers(agent.get(&url), &ctx, sdk_int, supported_abis).call() {
            Ok(resp) => {
                let mut bytes = Vec::new();
                if std::io::Read::read_to_end(&mut resp.into_reader(), &mut bytes).is_ok() {
                    collect_doc_v2(&bytes, &mut docs);
                }
            }
            Err(ureq::Error::Status(code, _)) if code == 401 || code == 403 => {
                return Err(format!("Play FDFE search failed: status code {code}"));
            }
            Err(e) => {
                if auth_err.is_none() {
                    auth_err = Some(format!("Play FDFE search failed: {e}"));
                }
            }
        }

        if !docs.is_empty() {
            let pkgs: Vec<String> = docs.iter().take(15).map(|d| d.package_name.clone()).collect();
            if let Ok(enriched) = fetch_play_bulk_details(&agent, &ctx, &pkgs, sdk_int, supported_abis) {
                for e_doc in enriched {
                    if let Some(existing) = docs.iter_mut().find(|d| d.package_name == e_doc.package_name) {
                        if e_doc.description.len() > existing.description.len() {
                            existing.description = e_doc.description;
                        }
                        if e_doc.install_size > 0 && existing.install_size <= 0 {
                            existing.install_size = e_doc.install_size;
                        }
                        if existing.icon_url.is_empty() && !e_doc.icon_url.is_empty() {
                            existing.icon_url = e_doc.icon_url;
                        }
                    }
                }
            }
        }
    }

    if docs.is_empty() {
        if let Some(err) = auth_err {
            return Err(err);
        }
    }

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let abis_label = if supported_abis.is_empty() {
        "universal".to_string()
    } else {
        supported_abis.join(", ")
    };

    let mut out = Vec::new();
    for doc in docs {
        if doc.package_name.is_empty() || doc.title.is_empty() {
            continue;
        }
        if out.iter().any(|existing: &StoreAppDto| existing.package_name == doc.package_name) {
            continue;
        }
        out.push(doc_to_store_app(doc, &abis_label, now_ms));
        if out.len() >= 40 {
            break;
        }
    }

    Ok(out)
}

fn fetch_play_doc_details(
    agent: &ureq::Agent,
    ctx: &PlayAuthContext,
    package_name: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<ParsedDoc, String> {
    let url = format!(
        "https://android.clients.google.com/fdfe/details?doc={}",
        percent_encode(package_name)
    );
    let resp = apply_fdfe_headers(agent.get(&url), ctx, sdk_int, supported_abis)
        .call()
        .map_err(|e| format!("Play details failed: {e}"))?;

    let mut bytes = Vec::new();
    std::io::Read::read_to_end(&mut resp.into_reader(), &mut bytes)
        .map_err(|e| format!("Play details read failed: {e}"))?;

    let mut docs = Vec::new();
    collect_doc_v2(&bytes, &mut docs);
    docs.into_iter()
        .find(|d| d.package_name == package_name)
        .ok_or_else(|| format!("No Play details found for {package_name}"))
}

pub fn play_fetch_details(
    auth_token: &str,
    gsf_id: &str,
    package_name: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<StoreAppDto, String> {
    let ctx = PlayAuthContext::parse(auth_token, gsf_id);
    if ctx.auth_token.is_empty() {
        return Err("No Play session active".to_string());
    }
    let agent = api_agent();
    let doc = fetch_play_doc_details(&agent, &ctx, package_name, sdk_int, supported_abis)?;
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let abis_label = if supported_abis.is_empty() {
        "universal".to_string()
    } else {
        supported_abis.join(", ")
    };
    Ok(doc_to_store_app(doc, &abis_label, now_ms))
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
    cancel: &AtomicBool,
    mut on_progress: impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    check_cancelled(cancel)?;
    let ctx = PlayAuthContext::parse(auth_token, gsf_id);
    if ctx.auth_token.is_empty() {
        return Err("No Play session active — open Search or Sources to connect".to_string());
    }
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let agent = api_agent();

    on_progress("Play FDFE: resolving latest version...", 0, 0);
    let resolved_vc = match fetch_play_doc_details(&agent, &ctx, package_name, sdk_int, supported_abis) {
        Ok(doc) if doc.version_code > 0 => doc.version_code,
        _ => version_code.max(1),
    };
    check_cancelled(cancel)?;

    on_progress("Play FDFE: requesting APK delivery...", 0, 0);
    let mut delivery = DeliveryData::default();

    // 1. Try direct GET /fdfe/delivery first
    let del_url_direct = format!(
        "https://android.clients.google.com/fdfe/delivery?ot=1&doc={}&vc={}",
        percent_encode(package_name),
        resolved_vc
    );
    if let Ok(d_resp) = apply_fdfe_headers(agent.get(&del_url_direct), &ctx, sdk_int, supported_abis).call() {
        let mut d_bytes = Vec::new();
        if std::io::Read::read_to_end(&mut d_resp.into_reader(), &mut d_bytes).is_ok() {
            delivery = parse_delivery_data(&d_bytes);
        }
    }
    check_cancelled(cancel)?;

    // 2. If direct delivery gave no URL, acquire free license via POST /fdfe/purchase
    if delivery.download_url.is_empty() {
        on_progress("Play FDFE: acquiring free license...", 0, 0);
        let purchase_url = "https://android.clients.google.com/fdfe/purchase";
        let form = format!(
            "ot=1&doc={}&vc={}",
            percent_encode(package_name),
            resolved_vc
        );
        let p_resp = apply_fdfe_headers(
            agent
                .post(purchase_url)
                .set("Content-Type", "application/x-www-form-urlencoded"),
            &ctx,
            sdk_int,
            supported_abis,
        )
        .send_string(&form)
        .map_err(|e| format!("Play purchase failed: {e}"))?;

        let mut p_bytes = Vec::new();
        std::io::Read::read_to_end(&mut p_resp.into_reader(), &mut p_bytes)
            .map_err(|e| format!("Play purchase read failed: {e}"))?;
        check_cancelled(cancel)?;

        delivery = parse_delivery_data(&p_bytes);
        if delivery.download_url.is_empty() {
            let dl_token = extract_download_token(&p_bytes).unwrap_or_default();
            let mut del_url = del_url_direct;
            if !dl_token.is_empty() {
                del_url.push_str(&format!("&dt={}", percent_encode(&dl_token)));
            }
            let d_resp = apply_fdfe_headers(agent.get(&del_url), &ctx, sdk_int, supported_abis)
                .call()
                .map_err(|e| format!("Play delivery failed: {e}"))?;
            let mut d_bytes = Vec::new();
            std::io::Read::read_to_end(&mut d_resp.into_reader(), &mut d_bytes)
                .map_err(|e| format!("Play delivery read failed: {e}"))?;
            check_cancelled(cancel)?;
            delivery = parse_delivery_data(&d_bytes);
        }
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
    let dl_agent = download_agent();
    let res = (|| -> Result<String, String> {
        for (idx, (name, dl_url, expected)) in targets.iter().enumerate() {
            check_cancelled(cancel)?;
            on_progress(&format!("Downloading {name}..."), 0, *expected);
            let mut resp_opt = None;
            let mut last_err = String::new();
            for attempt in 0..3 {
                check_cancelled(cancel)?;
                if attempt > 0 {
                    for _ in 0..(attempt * 5) {
                        check_cancelled(cancel)?;
                        std::thread::sleep(Duration::from_millis(100));
                    }
                }
                let mut req = dl_agent.get(dl_url);
                if !delivery.cookie_header.is_empty() {
                    req = req.set("Cookie", &delivery.cookie_header);
                }
                match req.call() {
                    Ok(r) => {
                        check_cancelled(cancel)?;
                        resp_opt = Some(r);
                        break;
                    }
                    Err(e) => {
                        check_cancelled(cancel)?;
                        last_err = format!("Play CDN download ({name}) failed: {e}");
                    }
                }
            }
            let resp = resp_opt.ok_or(last_err)?;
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

            let stream_res = loop {
                if let Err(e) = check_cancelled(cancel) {
                    break Err(e);
                }
                let n = match std::io::Read::read(&mut reader, &mut buf) {
                    Ok(n) => n,
                    Err(e) => break Err(format!("read {name} failed: {e}")),
                };
                if let Err(e) = check_cancelled(cancel) {
                    break Err(e);
                }
                if n == 0 {
                    break Ok(());
                }
                if let Err(e) = out_f.write_all(&buf[..n]) {
                    break Err(format!("write {name} failed: {e}"));
                }
                written += n as u64;
                if last_tick.elapsed() >= Duration::from_millis(120) {
                    on_progress(&format!("Downloading {name}..."), written as i64, total);
                    last_tick = Instant::now();
                }
            };
            drop(out_f);
            if let Err(e) = stream_res {
                let _ = fs::remove_file(&out_path);
                return Err(e);
            }
            downloaded.push((name.clone(), out_path, written));
        }

        check_cancelled(cancel)?;
        let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
            on_progress("Approve 'Allow USB debugging' on TV...", 0, 0);
        })?;
        check_cancelled(cancel)?;
        let mut last_tick = Instant::now();
        let out = adb.install_split_files(&downloaded, cancel, |split_name, written, total| {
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
    if let Some(lang) = lower.strip_prefix("config.") {
        let lang_code = lang.trim_end_matches(".apk");
        if lang_code.len() == 2 && lang_code != "en" {
            return false;
        }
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
            3 => self.skip_group(),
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

    fn skip_group(&mut self) -> bool {
        let mut depth = 1usize;
        while depth > 0 {
            let Some((_, wt)) = self.next_field() else {
                return false;
            };
            match wt {
                0 => {
                    if self.read_varint().is_none() {
                        return false;
                    }
                }
                1 => {
                    if self.pos + 8 <= self.buf.len() {
                        self.pos += 8;
                    } else {
                        return false;
                    }
                }
                2 => {
                    if self.read_bytes().is_none() {
                        return false;
                    }
                }
                3 => {
                    depth += 1;
                    if depth > 16 {
                        return false;
                    }
                }
                4 => depth -= 1,
                5 => {
                    if self.pos + 4 <= self.buf.len() {
                        self.pos += 4;
                    } else {
                        return false;
                    }
                }
                _ => return false,
            }
        }
        true
    }
}

fn collect_doc_v2(root: &[u8], out: &mut Vec<ParsedDoc>) {
    let mut queue: VecDeque<(&[u8], usize)> = VecDeque::new();
    queue.push_back((root, 0));

    while let Some((buf, depth)) = queue.pop_front() {
        if out.len() >= 60 {
            break;
        }
        if let Some(doc) = try_parse_doc_v2(buf) {
            if !out.iter().any(|d: &ParsedDoc| d.package_name == doc.package_name) {
                out.push(doc);
            }
        }
        if depth >= 8 {
            continue;
        }
        let mut cur = ProtoCursor::new(buf);
        while let Some((_, wt)) = cur.next_field() {
            if wt == 2 {
                if let Some(sub) = cur.read_bytes() {
                    if sub.len() >= 12 {
                        queue.push_back((sub, depth + 1));
                    }
                }
            } else if !cur.skip_field(wt) {
                break;
            }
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
            (7, 2) | (22, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    let cleaned = clean_app_description(s);
                    if !cleaned.is_empty() && (doc.description.is_empty() || cleaned.len() > doc.description.len()) {
                        doc.description = cleaned;
                    }
                }
            }
            (27, 2) => {
                if doc.description.is_empty() {
                    if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                        let cleaned = clean_app_description(s);
                        if !cleaned.is_empty() {
                            doc.description = cleaned;
                        }
                    }
                } else {
                    let _ = cur.read_bytes();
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

fn normalize_image_url(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else if trimmed.starts_with("http") {
        trimmed.to_string()
    } else {
        String::new()
    }
}

fn parse_doc_image(buf: &[u8]) -> Option<(u64, String)> {
    let mut cur = ProtoCursor::new(buf);
    let mut img_type = 0u64;
    let mut url = String::new();
    while let Some((f, wt)) = cur.next_field() {
        match (f, wt) {
            (1, 0) => img_type = cur.read_varint()?,
            (5, 2) | (7, 2) => {
                if let Ok(s) = std::str::from_utf8(cur.read_bytes()?) {
                    let norm = normalize_image_url(s);
                    if !norm.is_empty() && (url.is_empty() || f == 5) {
                        url = norm;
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
            (14, 2) => {
                if doc.package_name.is_empty() {
                    if let Some(b) = cur.read_bytes() {
                        if let Ok(s) = std::str::from_utf8(b) {
                            if is_valid_pkg_id(s) {
                                doc.package_name = s.to_string();
                            }
                        }
                    }
                } else {
                    let _ = cur.read_bytes();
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
            if f == 5 || f == 55 || f == 2 {
                if let Ok(s) = std::str::from_utf8(sub) {
                    if s.len() > 16
                        && s.is_ascii()
                        && !s.contains('.')
                        && !s.starts_with("http")
                    {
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
                let Some(sz) = cur.read_varint() else {
                    break;
                };
                if sz > 100 && out.download_size <= 1 {
                    out.download_size = sz as i64;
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
                        if !cname.is_empty() && !cval.is_empty() {
                            if !out.cookie_header.is_empty() {
                                out.cookie_header.push_str("; ");
                            }
                            out.cookie_header.push_str(&format!("{cname}={cval}"));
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
            (5, 2) => {
                let u = std::str::from_utf8(cur.read_bytes()?).ok()?;
                if u.starts_with("http") {
                    split.download_url = u.to_string();
                }
            }
            (4, 2) | (6, 2) => {
                if let Ok(u) = std::str::from_utf8(cur.read_bytes()?) {
                    if u.starts_with("http") && split.download_url.is_empty() {
                        split.download_url = u.to_string();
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

#[cfg(test)]
mod tests {
    use super::*;

    fn pb_field_bytes(field: u32, payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        write_varint(&mut out, ((field as usize) << 3) | 2);
        write_varint(&mut out, payload.len());
        out.extend_from_slice(payload);
        out
    }

    fn pb_field_varint(field: u32, val: usize) -> Vec<u8> {
        let mut out = Vec::new();
        write_varint(&mut out, ((field as usize) << 3) | 0);
        write_varint(&mut out, val);
        out
    }

    #[test]
    fn test_parse_delivery_data_with_status_varint() {
        let cookie = [
            pb_field_bytes(1, b"MarketDA"),
            pb_field_bytes(2, b"123456"),
        ]
        .concat();
        let split = [
            pb_field_bytes(1, b"config.armeabi_v7a"),
            pb_field_varint(2, 12_000_000),
            pb_field_bytes(4, b"sha1hash_ignored"),
            pb_field_bytes(5, b"https://play.googleapis.com/download/split"),
        ]
        .concat();
        let app_deliv = [
            pb_field_varint(1, 45_000_000),
            pb_field_bytes(3, b"https://play.googleapis.com/download/base"),
            pb_field_bytes(5, &cookie),
            pb_field_bytes(15, &split),
        ]
        .concat();
        // DeliveryResponse has field 1 = status=1 (varint) before field 2 = AndroidAppDeliveryData
        let delivery_resp = [pb_field_varint(1, 1), pb_field_bytes(2, &app_deliv)].concat();
        let payload = pb_field_bytes(21, &delivery_resp);
        let wrapper = pb_field_bytes(1, &payload);

        let parsed = parse_delivery_data(&wrapper);
        assert_eq!(parsed.download_url, "https://play.googleapis.com/download/base");
        assert_eq!(parsed.download_size, 45_000_000);
        assert_eq!(parsed.cookie_header, "MarketDA=123456");
        assert_eq!(parsed.splits.len(), 1);
        assert_eq!(parsed.splits[0].name, "config.armeabi_v7a");
        assert_eq!(parsed.splits[0].download_url, "https://play.googleapis.com/download/split");
    }

    #[test]
    fn test_try_parse_doc_v2_requires_positive_version_code() {
        let app_details_zero = pb_field_bytes(4, b"457.0.0.55.73");
        let details_wrap_zero = pb_field_bytes(1, &app_details_zero);
        let doc_zero = [
            pb_field_bytes(1, b"com.instagram.android"),
            pb_field_bytes(5, b"Instagram"),
            pb_field_bytes(13, &details_wrap_zero),
        ]
        .concat();
        assert!(try_parse_doc_v2(&doc_zero).is_none());

        let app_details_ok = [
            pb_field_varint(3, 1_123_078_062),
            pb_field_bytes(4, b"540.0.0"),
        ]
        .concat();
        let details_wrap_ok = pb_field_bytes(1, &app_details_ok);
        let doc_ok = [
            pb_field_bytes(1, b"com.instagram.lite"),
            pb_field_bytes(5, b"Instagram Lite"),
            pb_field_bytes(7, b"<p>Full description</p>"),
            pb_field_bytes(13, &details_wrap_ok),
        ]
        .concat();
        let parsed = try_parse_doc_v2(&doc_ok).expect("valid doc");
        assert_eq!(parsed.version_code, 1_123_078_062);
        assert_eq!(parsed.description, "Full description");
    }

    #[test]
    fn test_parse_doc_image_skips_proto2_group() {
        let mut img_bytes = Vec::new();
        img_bytes.extend_from_slice(&pb_field_varint(1, 4));
        // Proto2 group (field 2, wire type 3 ... wire type 4) before field 5 (imageUrl)
        write_varint(&mut img_bytes, (2 << 3) | 3);
        img_bytes.extend_from_slice(&pb_field_varint(3, 512));
        img_bytes.extend_from_slice(&pb_field_varint(4, 512));
        write_varint(&mut img_bytes, (2 << 3) | 4);
        img_bytes.extend_from_slice(&pb_field_bytes(
            5,
            b"https://play-lh.googleusercontent.com/test_icon",
        ));

        let app_details = pb_field_varint(3, 12345);
        let doc = [
            pb_field_bytes(1, b"com.instagram.lite"),
            pb_field_bytes(5, b"Instagram Lite"),
            pb_field_bytes(10, &img_bytes),
            pb_field_bytes(13, &pb_field_bytes(1, &app_details)),
        ]
        .concat();
        let parsed = try_parse_doc_v2(&doc).expect("valid doc with image group");
        assert_eq!(
            parsed.icon_url,
            "https://play-lh.googleusercontent.com/test_icon"
        );
    }
}
