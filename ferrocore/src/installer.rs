use crate::adb::{AdbKeyPair, LoopbackAdbClient};
use crate::cancel::check_cancelled;
use crate::catalog::{download_agent, fetch_aptoide_meta_bundle};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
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
    cancel: &AtomicBool,
    mut on_progress: impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    check_cancelled(cancel)?;
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let url_no_query = url.split('?').next().unwrap_or(url).to_ascii_lowercase();
    let is_split_archive = url_no_query.ends_with(".apks")
        || url_no_query.ends_with(".xapk")
        || url_no_query.ends_with(".apkm");

    let agent = download_agent();
    on_progress("Connecting to APK mirror...", 0, expected_size);
    let resp = open_download_with_retry(&agent, &[url], cancel)?;
    check_cancelled(cancel)?;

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
        check_cancelled(cancel)?;
        let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
        let mut last_tick = Instant::now();
        let out = adb.install_single_stream(&mut reader, known_len as u64, cancel, |written, total| {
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
        let total_read = stage_response_to_file(
            resp,
            &staged_path,
            expected_sha256,
            known_len,
            "Downloading...",
            cancel,
            &mut on_progress,
        )?;
        check_cancelled(cancel)?;

        let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
            on_progress("Approve 'Allow USB debugging' on TV...", 0, total_read as i64);
        })?;
        check_cancelled(cancel)?;

        if is_split_archive {
            install_zip_splits(&mut adb, &staged_path, &staging_dir, cancel, &mut on_progress)
        } else {
            let mut f =
                File::open(&staged_path).map_err(|e| format!("reopen staged apk failed: {e}"))?;
            let size = f
                .metadata()
                .map_err(|e| format!("stat staged apk failed: {e}"))?
                .len();
            let mut last_tick = Instant::now();
            let out = adb.install_single_stream(&mut f, size, cancel, |written, total| {
                if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                    on_progress("Installing via pm install-write...", written as i64, total as i64);
                    last_tick = Instant::now();
                }
            })?;
            Ok(format!("Installed: {out}"))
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
    let no_cancel = AtomicBool::new(false);
    adb.install_single_stream(&mut file, size, &no_cancel, |_, _| {})
}

fn install_zip_splits(
    adb: &mut LoopbackAdbClient,
    bundle_path: &Path,
    staging_dir: &Path,
    cancel: &AtomicBool,
    on_progress: &mut impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    check_cancelled(cancel)?;
    let file = File::open(bundle_path).map_err(|e| format!("open split bundle failed: {e}"))?;
    let mut archive = ZipArchive::new(file).map_err(|e| format!("invalid ZIP split bundle: {e}"))?;

    let mut extracted: Vec<(String, PathBuf, u64)> = Vec::new();
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);

    let result = (|| -> Result<String, String> {
        for i in 0..archive.len() {
            check_cancelled(cancel)?;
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
        let out = adb.install_split_files(&extracted, cancel, |split_name, written, total| {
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

fn stage_response_to_file(
    resp: ureq::Response,
    staged_path: &Path,
    expected_sha256: &str,
    known_len: i64,
    label: &str,
    cancel: &AtomicBool,
    on_progress: &mut impl FnMut(&str, i64, i64),
) -> Result<u64, String> {
    check_cancelled(cancel)?;
    let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
    let mut out_file =
        File::create(staged_path).map_err(|e| format!("create staging file failed: {e}"))?;
    let mut hasher = if !expected_sha256.trim().is_empty() {
        Some(Sha256::new())
    } else {
        None
    };

    let mut buf = [0u8; 32 * 1024];
    let mut total_read: u64 = 0;
    let mut last_tick = Instant::now();

    loop {
        check_cancelled(cancel)?;
        let n = reader
            .read(&mut buf)
            .map_err(|e| format!("download read failed: {e}"))?;
        check_cancelled(cancel)?;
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
            on_progress(label, total_read as i64, known_len);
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
    Ok(total_read)
}

pub fn install_verified_app(
    key_dir: &Path,
    host: &str,
    port: u16,
    package_name: &str,
    fallback_url: &str,
    fallback_sha256: &str,
    fallback_size: i64,
    supported_abis: &[String],
    cache_dir: &Path,
    cancel: &AtomicBool,
    mut on_progress: impl FnMut(&str, i64, i64),
) -> Result<String, String> {
    check_cancelled(cancel)?;
    on_progress("Resolving Verified APK metadata & splits...", 0, 0);
    let bundle = match fetch_aptoide_meta_bundle(package_name, supported_abis) {
        Ok(b) => b,
        Err(e) => {
            check_cancelled(cancel)?;
            if e.contains("no compatible") || !fallback_url.starts_with("http") {
                return Err(e);
            }
            return download_and_install(
                key_dir,
                host,
                port,
                fallback_url,
                fallback_sha256,
                fallback_size,
                cache_dir,
                cancel,
                on_progress,
            );
        }
    };
    check_cancelled(cancel)?;

    if bundle.splits.is_empty() {
        let key_pair = AdbKeyPair::load_or_create(key_dir)?;
        let agent = download_agent();
        let url_refs: Vec<&str> = bundle.base_urls.iter().map(String::as_str).collect();
        on_progress("Connecting to Verified APK CDN...", 0, bundle.base_size);
        let resp = open_download_with_retry(&agent, &url_refs, cancel)?;
        check_cancelled(cancel)?;
        let header_len = resp
            .header("Content-Length")
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(-1);
        let known_len = if header_len > 0 { header_len } else { bundle.base_size };
        if bundle.base_sha256.trim().is_empty() && known_len > 0 {
            on_progress("Zero-copy streaming to local adbd...", 0, known_len);
            let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
                on_progress("Approve 'Allow USB debugging' on TV...", 0, known_len);
            })?;
            check_cancelled(cancel)?;
            let mut reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
            let mut last_tick = Instant::now();
            let out = adb.install_single_stream(&mut reader, known_len as u64, cancel, |written, total| {
                if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                    on_progress("Streaming APK directly to pm...", written as i64, total as i64);
                    last_tick = Instant::now();
                }
            })?;
            return Ok(format!("Installed (zero-copy Rust stream): {out}"));
        }

        let staging_dir = cache_dir.join("verified_staging");
        fs::create_dir_all(&staging_dir).map_err(|e| format!("create staging dir failed: {e}"))?;
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let staged_path = staging_dir.join(format!("verified_{stamp}.apk"));
        let res = (|| -> Result<String, String> {
            let total_read = stage_response_to_file(
                resp,
                &staged_path,
                &bundle.base_sha256,
                known_len,
                "Downloading...",
                cancel,
                &mut on_progress,
            )?;
            check_cancelled(cancel)?;
            let mut adb = LoopbackAdbClient::connect(&key_pair, host, port, || {
                on_progress("Approve 'Allow USB debugging' on TV...", 0, total_read as i64);
            })?;
            check_cancelled(cancel)?;
            let mut f =
                File::open(&staged_path).map_err(|e| format!("reopen staged apk failed: {e}"))?;
            let size = f.metadata().map_err(|e| format!("stat failed: {e}"))?.len();
            let mut last_tick = Instant::now();
            let out = adb.install_single_stream(&mut f, size, cancel, |written, total| {
                if last_tick.elapsed() >= Duration::from_millis(120) || written >= total {
                    on_progress("Installing via pm install-write...", written as i64, total as i64);
                    last_tick = Instant::now();
                }
            })?;
            Ok(format!("Installed: {out}"))
        })();
        let _ = fs::remove_file(&staged_path);
        return res;
    }

    // Multi-split Verified APK AAB bundle
    let key_pair = AdbKeyPair::load_or_create(key_dir)?;
    let agent = download_agent();
    let staging_dir = cache_dir.join("verified_staging");
    fs::create_dir_all(&staging_dir).map_err(|e| format!("create staging dir failed: {e}"))?;
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);

    let mut targets: Vec<(String, Vec<String>, String, i64)> = vec![(
        "base.apk".to_string(),
        bundle.base_urls,
        bundle.base_sha256,
        bundle.base_size,
    )];
    for split in bundle.splits {
        targets.push((split.name, split.urls, split.sha256, split.size_bytes));
    }

    let mut downloaded: Vec<(String, PathBuf, u64)> = Vec::new();
    let res = (|| -> Result<String, String> {
        for (idx, (name, urls, sha, expected)) in targets.iter().enumerate() {
            check_cancelled(cancel)?;
            let url_refs: Vec<&str> = urls.iter().map(String::as_str).collect();
            on_progress(&format!("Downloading {name}..."), 0, *expected);
            let resp = open_download_with_retry(&agent, &url_refs, cancel)?;
            check_cancelled(cancel)?;
            let header_len = resp
                .header("Content-Length")
                .and_then(|v| v.parse::<i64>().ok())
                .unwrap_or(-1);
            let known_len = if header_len > 0 { header_len } else { *expected };
            let out_path = staging_dir.join(format!("verified_{stamp}_{idx}.apk"));
            let write_res = stage_response_to_file(
                resp,
                &out_path,
                sha,
                known_len,
                &format!("Downloading {name}..."),
                cancel,
                &mut on_progress,
            );
            let written = match write_res {
                Ok(w) => w,
                Err(e) => {
                    let _ = fs::remove_file(&out_path);
                    return Err(e);
                }
            };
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
        Ok(format!("Installed split bundle ({} parts): {out}", downloaded.len()))
    })();

    for (_, p, _) in downloaded {
        let _ = fs::remove_file(p);
    }
    res
}

fn open_download_with_retry(
    agent: &ureq::Agent,
    urls: &[&str],
    cancel: &AtomicBool,
) -> Result<ureq::Response, String> {
    if urls.is_empty() {
        return Err("Empty download URL".to_string());
    }
    let mut last_err = String::new();
    for attempt in 0..3 {
        check_cancelled(cancel)?;
        if attempt > 0 {
            for _ in 0..(attempt * 5) {
                check_cancelled(cancel)?;
                std::thread::sleep(Duration::from_millis(110));
            }
        }
        let url = urls[attempt % urls.len()];
        match agent.get(url).call() {
            Ok(resp) => {
                check_cancelled(cancel)?;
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
                check_cancelled(cancel)?;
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
