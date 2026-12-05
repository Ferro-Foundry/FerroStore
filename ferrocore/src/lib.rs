mod adb;
mod cancel;
mod catalog;
mod installer;
mod playstore;

use crate::adb::{AdbKeyPair, LoopbackAdbClient};
use crate::cancel::{cancel_job, format_jni_result, register_job};
use crate::catalog::{
    fetch_aptoide_details, fetch_fdroid_repo_streaming, fetch_multiforge_releases,
    parse_obtainium_export_json, search_aptoide_trusted, TrackedRepoInput,
};
use crate::playstore::{
    acquire_aurora_session, play_download_and_install, play_fetch_details, play_search,
};
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;
use std::path::Path;

fn jstr_to_string(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s)
        .map(Into::into)
        .map_err(|e| format!("JNI get_string failed: {e}"))
}

fn to_jstring(env: &mut JNIEnv, text: &str) -> jstring {
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn emit_progress(env: &mut JNIEnv, callback: &JObject, msg: &str, current: i64, total: i64) {
    if callback.is_null() {
        return;
    }
    if let Ok(jmsg) = env.new_string(msg) {
        let obj = JObject::from(jmsg);
        let _ = env.call_method(
            callback,
            "onProgress",
            "(Ljava/lang/String;JJ)V",
            &[
                JValue::Object(&obj),
                JValue::Long(current),
                JValue::Long(total),
            ],
        );
        let _ = env.delete_local_ref(obj);
    }
}

fn parse_abis(csv: &str) -> Vec<String> {
    csv.split(',')
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect()
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeProbeAdb<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    callback: JObject<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {
            emit_progress(&mut env, &callback, "Approve 'Allow USB debugging' on TV...", 0, 0);
        })?;
        let model = adb.shell("getprop ro.product.model")?;
        let sdk = adb.shell("getprop ro.build.version.sdk")?;
        let abi = adb.shell("getprop ro.product.cpu.abi")?;
        let pkgs = adb
            .shell("pm list packages")?
            .lines()
            .filter(|l| l.starts_with("package:"))
            .count();
        Ok(format!(
            "OK: Connected ({}) | {} | SDK {} | {} | {} pkgs",
            adb.device_banner, model, sdk, abi, pkgs
        ))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeInstallLocalApk<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    apk_path: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let p = jstr_to_string(&mut env, &apk_path)?;
        let out = installer::install_local_apk(Path::new(&kd), &h, port as u16, Path::new(&p))?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeCancelInstall(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    job_id: jlong,
) {
    cancel_job(job_id);
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeEnsureOverlayPermission<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        adb.ensure_overlay_permission()
    })();

    let out = match res {
        Ok(s) => format!("OK: {s}"),
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeDownloadAndInstall<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    job_id: jlong,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    url: JString<'local>,
    sha256: JString<'local>,
    expected_size: jlong,
    cache_dir: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let guard = register_job(job_id);
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let u = jstr_to_string(&mut env, &url)?;
        let s = jstr_to_string(&mut env, &sha256)?;
        let cd = jstr_to_string(&mut env, &cache_dir)?;

        installer::download_and_install(
            Path::new(&kd),
            &h,
            port as u16,
            &u,
            &s,
            expected_size,
            Path::new(&cd),
            &guard.flag,
            |msg, cur, tot| emit_progress(&mut env, &callback, msg, cur, tot),
        )
    })();

    let out = format_jni_result(res);
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeUninstallPackage<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    package_name: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        let out = adb.uninstall_package(&pkg)?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeForceStopPackage<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    package_name: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        let out = adb.force_stop_package(&pkg)?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeSyncFDroidRepo<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    repo_name: JString<'local>,
    base_url: JString<'local>,
    sdk_int: jint,
    abis_csv: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let rn = jstr_to_string(&mut env, &repo_name)?;
        let bu = jstr_to_string(&mut env, &base_url)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let apps = fetch_fdroid_repo_streaming(&rn, &bu, sdk_int, &abis, |status| {
            emit_progress(&mut env, &callback, status, 0, 0);
        })?;
        serde_json::to_string(&apps).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeSyncMultiForgeRepos<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    repos_json: JString<'local>,
    abis_csv: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let rj = jstr_to_string(&mut env, &repos_json)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let repos: Vec<TrackedRepoInput> =
            serde_json::from_str(&rj).map_err(|e| format!("invalid repos JSON: {e}"))?;
        let apps = fetch_multiforge_releases(&repos, &abis, |status| {
            emit_progress(&mut env, &callback, status, 0, 0);
        });
        serde_json::to_string(&apps).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeParseObtainiumJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_json: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let raw = jstr_to_string(&mut env, &raw_json)?;
        let parsed = parse_obtainium_export_json(&raw)?;
        serde_json::to_string(&parsed).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeAcquireAuroraSession<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    dispenser_url: JString<'local>,
    model: JString<'local>,
    sdk_int: jint,
    abis_csv: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let url = jstr_to_string(&mut env, &dispenser_url)?;
        let m = jstr_to_string(&mut env, &model)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let session = acquire_aurora_session(&url, &m, sdk_int, &abis)?;
        serde_json::to_string(&session).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativePlaySearch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    auth_token: JString<'local>,
    gsf_id: JString<'local>,
    query: JString<'local>,
    sdk_int: jint,
    abis_csv: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let token = jstr_to_string(&mut env, &auth_token)?;
        let gsf = jstr_to_string(&mut env, &gsf_id)?;
        let q = jstr_to_string(&mut env, &query)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let apps = play_search(&token, &gsf, &q, sdk_int, &abis)?;
        serde_json::to_string(&apps).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeSearchVerifiedApks<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    abis_csv: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let q = jstr_to_string(&mut env, &query)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let apps = search_aptoide_trusted(&q, &abis)?;
        serde_json::to_string(&apps).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativePlayDetails<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    auth_token: JString<'local>,
    gsf_id: JString<'local>,
    package_name: JString<'local>,
    sdk_int: jint,
    abis_csv: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let token = jstr_to_string(&mut env, &auth_token)?;
        let gsf = jstr_to_string(&mut env, &gsf_id)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let app = play_fetch_details(&token, &gsf, &pkg, sdk_int, &abis)?;
        serde_json::to_string(&app).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativePlayInstall<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    job_id: jlong,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    auth_token: JString<'local>,
    gsf_id: JString<'local>,
    package_name: JString<'local>,
    version_code: jlong,
    sdk_int: jint,
    abis_csv: JString<'local>,
    cache_dir: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let guard = register_job(job_id);
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let token = jstr_to_string(&mut env, &auth_token)?;
        let gsf = jstr_to_string(&mut env, &gsf_id)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let cd = jstr_to_string(&mut env, &cache_dir)?;

        play_download_and_install(
            Path::new(&kd),
            &h,
            port as u16,
            &token,
            &gsf,
            &pkg,
            version_code,
            sdk_int,
            &abis,
            Path::new(&cd),
            &guard.flag,
            |msg, cur, tot| emit_progress(&mut env, &callback, msg, cur, tot),
        )
    })();

    let out = format_jni_result(res);
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeExchangeGoogleToken<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    email: JString<'local>,
    aas_token: JString<'local>,
    gsf_id: JString<'local>,
    sdk_int: jint,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let em = jstr_to_string(&mut env, &email)?;
        let tok = jstr_to_string(&mut env, &aas_token)?;
        let gsf = jstr_to_string(&mut env, &gsf_id)?;
        let session = crate::playstore::exchange_google_token_for_play(&em, &tok, &gsf, sdk_int)?;
        serde_json::to_string(&session).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeSetAspectSafeMode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    allow_resize: jboolean,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        let out = adb.enable_aspect_safe_mode(allow_resize != 0)?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeResetDisplayCompat<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        let out = adb.reset_display_compat()?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeLaunchWithCompatMode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    package_name: JString<'local>,
    mode: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let m = jstr_to_string(&mut env, &mode)?;
        let kp = AdbKeyPair::load_or_create(Path::new(&kd))?;
        let mut adb = LoopbackAdbClient::connect(&kp, &h, port as u16, || {})?;
        let out = adb.launch_with_compat_mode(&pkg, &m)?;
        Ok(format!("OK: {out}"))
    })();

    let out = match res {
        Ok(s) => s,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeFetchVerifiedDetails<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    package_name: JString<'local>,
    abis_csv: JString<'local>,
) -> jstring {
    let res = (|| -> Result<String, String> {
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let app = fetch_aptoide_details(&pkg, &abis)?;
        serde_json::to_string(&app).map_err(|e| format!("JSON encode failed: {e}"))
    })();

    let out = match res {
        Ok(json) => json,
        Err(e) => format!("ERR: {e}"),
    };
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_dev_ferrofoundry_ferrostore_core_FerroNative_nativeInstallVerifiedApp<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    job_id: jlong,
    key_dir: JString<'local>,
    host: JString<'local>,
    port: jint,
    package_name: JString<'local>,
    fallback_url: JString<'local>,
    fallback_sha256: JString<'local>,
    fallback_size: jlong,
    abis_csv: JString<'local>,
    cache_dir: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let guard = register_job(job_id);
    let res = (|| -> Result<String, String> {
        let kd = jstr_to_string(&mut env, &key_dir)?;
        let h = jstr_to_string(&mut env, &host)?;
        let pkg = jstr_to_string(&mut env, &package_name)?;
        let fb_url = jstr_to_string(&mut env, &fallback_url)?;
        let fb_sha = jstr_to_string(&mut env, &fallback_sha256)?;
        let abis = parse_abis(&jstr_to_string(&mut env, &abis_csv)?);
        let cd = jstr_to_string(&mut env, &cache_dir)?;

        installer::install_verified_app(
            Path::new(&kd),
            &h,
            port as u16,
            &pkg,
            &fb_url,
            &fb_sha,
            fallback_size,
            &abis,
            Path::new(&cd),
            &guard.flag,
            |msg, cur, tot| emit_progress(&mut env, &callback, msg, cur, tot),
        )
    })();

    let out = format_jni_result(res);
    to_jstring(&mut env, &out)
}
