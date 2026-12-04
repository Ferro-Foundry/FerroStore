use crate::adb::{AdbKeyPair, LoopbackAdbClient};
use crate::catalog::download_agent;
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use zip::ZipArchive;

pub fn download_and_install(
    key_dir: &Path,
    host: &str,
    port: u16,
    url: &str,
    expected_sha256: &str,
    expected_size: i64,
    cache_dir: &Path,
    mut on_progress: impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let url_no_query = url.split('?').next().unwrap_or(url).to_ascii_lowercase();
    let is_split_archive = url_no_query.ends_with(".apks")
        || url_no_query.ends_with(".xapk")
        || url_no_query.ends_with(".apkm");

    let agent = download_agent();
    on_progress("Connecting to APK mirror...", 0, expected_size);
    let resp = open_download_with_retry(&agent, url)?;

    let header_len = resp
        .header("Content-Length")
        .and_then(|v| v.parse::<i64>().ok())
        .unwrap_or(-1);
    let known_len = if header_len > 0 { header_len } else { expected_size };

    if !is_split_archive && expected_sha256.trim().is_empty() && known_len > 0 {
        on_progress("Zero-copy streaming to local adbd...", 0, known_len);
        let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
            on_progress("Approve 'Allow USB debugging' on TV...", 0, known_len);
        })?;
        let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
        let mut last_tick = Instant::now();
        let out = adb.install_single_stream(&mut reader, known_len as u64, |written, total| {
            if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                on_progress("Streaming APK directly to pm...", written as i64, total as i64);
                last_tick = Instant::now();
            }
        })?;
        return Ok(format!("Installed (zero-copy Rust stream): {out}"));
    }

    let staging_dir = cache_dir.join("rust_staging");
    fs::create_dir_all(&staging_dir).map_err(|e| format!("create staging dir failed: {e}"))?;
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let staged_path = staging_dir.join(format!("pkg_{stamp}.tmp"));

    let install_res = (|| -> Result<String, String> {
        let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
        let mut out_file =
            File::create(&staged_path).map_err(|e| format!("create staging file failed: {e}"))?;
        let mut hasher = if !expected_sha256.trim().is_empty() {
            Some(Sha256::new())
        } else {
            None
        };

        let mut buf = [0u8; 32 * 1024];
        let mut total_read: u64 = 0;
        let mut last_tick = Instant::now();

        loop {
            let n = reader
                .read(&mut buf)
                .map_err(|e| format!("download read failed: {e}"))?;
            if n == 0 {
                break;
            }
            out_file
                .write_all(&buf[..n])
                .map_err(|e| format!("staging write failed: {e}"))?;
            if let Some(h) = hasher.as_mut() {
                h.update(&buf[..n]);
            }
            total_read += n as u64;
            if last_tick.elapsed() >= Duration::from_millis(120) {
                on_progress("Downloading...", total_read as i64, known_len);
                last_tick = Instant::now();
            }
        }
        out_file
            .flush()
            .map_err(|e| format!("staging flush failed: {e}"))?;
        drop(out_file);

        if let Some(h) = hasher {
            let actual = hex_lower(&h.finalize());
            if !actual.eq_ignore_ascii_case(expected_sha256.trim()) {
                return Err(format!(
                    "SHA-256 mismatch! Expected {}..., got {}...",
                    &expected_sha256.trim()[..expected_sha256.trim().len().min(12)],
                    &actual[..12]
                ));
            }
        }

        let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
            on_progress("Approve 'Allow USB debugging' on TV...", 0, total_read as i64);
        })?;

        if is_split_archive {
            install_zip_splits(&mut adb, &staged_path, &staging_dir, &mut on_progress)
        } else {
            let mut f =
                File::open(&staged_path).map_err(|e| format!("reopen staged apk failed: {e}"))?;
            let size = f
                .metadata()
                .map_err(|e| format!("stat staged apk failed: {e}"))?
                .len();
            let mut last_tick = Instant::now();
            let out = adb.install_single_stream(&mut f, size, |written, total| {
                if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                    on_progress("Installing via pm install-write...", written as i64, total as i64);
                    last_tick = Instant::now();
                }
            })?;
            Ok(format!("Installed silently: {out}"))
        }
    })();

    let _ = fs::remove_file(&staged_path);
    install_res
}

pub fn install_local_apk(
    key_dir: &Path,
    host: &str,
    port: u16,
    file_path: &Path,
) -> Result<String, String> {
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let mut file = File::open(file_path).map_err(|e| format!("open local APK failed: {e}"))?;
    let size = file
        .metadata()
        .map_err(|e| format!("stat local APK failed: {e}"))?
        .len();
    let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {})?;
    adb.install_single_stream(&mut file, size, |_, _| {})
}

fn install_zip_splits(
    adb: &mut LoopbackAdbClient,
    bundle_path: &Path,
    staging_dir: &Path,
    on_progress: &mut impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    let file = File::open(bundle_path).map_err(|e| format!("open split bundle failed: {e}"))?;
    let mut archive = ZipArchive::new(file).map_err(|e| format!("invalid ZIP split bundle: {e}"))?;

    let mut extracted: Vec<(String, PathBuf, u64)> = Vec::new();
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);

    let result = (|| -> Result<String, String> {
        for i in 0..archive.len() {
            let mut entry = archive
                .by_index(i)
                .map_err(|e| format!("zip entry read failed: {e}"))?;
            if entry.is_dir() || !entry.name().to_ascii_lowercase().ends_with(".apk") {
                continue;
            }
            let split_name = entry.name().rsplit('/').next().unwrap_or(entry.name()).to_string();
            let out_path = staging_dir.join(format!("split_{stamp}_{i}.apk"));
            let mut out_f =
                File::create(&out_path).map_err(|e| format!("create split temp failed: {e}"))?;
            let size = std::io::copy(&mut entry, &mut out_f)
                .map_err(|e| format!("extract split {split_name} failed: {e}"))?;
            extracted.push((split_name, out_path, size));
        }

        if extracted.is_empty() {
            return Err("Split bundle contains no .apk entries".to_string());
        }

        let mut last_tick = Instant::now();
        let out = adb.install_split_files(&extracted, |split_name, written, total| {
            if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                on_progress(&format!("Split: {split_name}"), written as i64, total as i64);
                last_tick = Instant::now();
            }
        })?;
        Ok(format!("Installed split bundle: {out}"))
    })();

    for (_, p, _) in extracted {
        let _ = fs::remove_file(p);
    }
    result
}

fn open_download_with_retry(agent: &ureq::Agent, url: &str) -> Result<ureq::Response, String> {
    let mut last_err = String::new();
    for attempt in 0..2 {
        if attempt > 0 {
            std::thread::sleep(Duration::from_millis(450));
        }
        match agent.get(url).call() {
            Ok(resp) => {
                let is_html = resp
                    .header("Content-Type")
                    .map_or(false, |ct| ct.to_ascii_lowercase().starts_with("text/html"));
                if is_html {
                    last_err = format!("Mirror returned HTML error page instead of APK ({url})");
                    continue;
                }
                return Ok(resp);
            }
            Err(e) => {
                last_err = format!("HTTP download failed: {e}");
            }
        }
    }
    Err(last_err)
}

fn hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0x0f) as usize] as char);
    }
    s
}
