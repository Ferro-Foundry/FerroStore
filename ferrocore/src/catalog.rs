use serde::de::{self, DeserializeSeed, IgnoredAny, MapAccess, Visitor};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fmt;
use std::io::BufReader;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StoreAppDto {
    pub package_name: String,
    pub name: String,
    pub summary: String,
    pub description: String,
    pub category: String,
    pub source: String,
    pub repo_name: String,
    pub version_name: String,
    pub version_code: i64,
    pub download_url: String,
    pub sha256: String,
    pub size_bytes: i64,
    pub icon_url: String,
    pub compat_tier: String,
    pub abis: String,
    pub min_sdk: i32,
    pub updated_epoch_ms: i64,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrackedGitHubInput {
    pub owner_repo: String,
    pub package_name: String,
    pub display_name: String,
    pub category: String,
    pub compat_tier: String,
}

pub fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(45))
        .user_agent("FerroStoreTV/0.3 (Rust)")
        .build()
}

/// Streams an F-Droid `index-v2.json` directly from HTTP/gzip through a custom serde
/// MapAccess visitor, processing one package at a time in constant ~1-2 MB RAM.
pub fn fetch_fdroid_repo_streaming(
    repo_name: &str,
    base_url: &str,
    sdk_int: i32,
    supported_abis: &[String],
    mut on_status: impl FnMut(&str),
) -> Result<Vec<StoreAppDto>, String> {
    let clean_base = base_url.trim_end_matches('/');
    let index_url = format!("{clean_base}/index-v2.json");
    on_status(&format!("Rust stream: connecting to {repo_name}..."));

    let agent = http_agent();
    let resp = agent
        .get(&index_url)
        .call()
        .map_err(|e| format!("F-Droid HTTP error ({index_url}): {e}"))?;

    let reader = BufReader::with_capacity(32 * 1024, resp.into_reader());
    let mut deserializer = serde_json::Deserializer::from_reader(reader);

    let mut out = Vec::new();
    let seed = RootIndexSeed {
        repo_name,
        base_url: clean_base,
        sdk_int,
        supported_abis,
        out: &mut out,
        on_status: &mut on_status,
    };

    seed.deserialize(&mut deserializer)
        .map_err(|e| format!("F-Droid JSON stream error: {e}"))?;

    on_status(&format!("{repo_name}: indexed {} compatible apps", out.len()));
    Ok(out)
}

struct RootIndexSeed<'a, F> {
    repo_name: &'a str,
    base_url: &'a str,
    sdk_int: i32,
    supported_abis: &'a [String],
    out: &'a mut Vec<StoreAppDto>,
    on_status: &'a mut F,
}

impl<'de, 'a, F: FnMut(&str)> DeserializeSeed<'de> for RootIndexSeed<'a, F> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de, 'a, F: FnMut(&str)> Visitor<'de> for RootIndexSeed<'a, F> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("F-Droid index-v2 root object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        while let Some(key) = map.next_key::<String>()? {
            if key == "packages" {
                let pkg_seed = PackagesMapSeed {
                    repo_name: self.repo_name,
                    base_url: self.base_url,
                    sdk_int: self.sdk_int,
                    supported_abis: self.supported_abis,
                    out: self.out,
                    on_status: self.on_status,
                };
                map.next_value_seed(pkg_seed)?;
            } else {
                let _ = map.next_value::<IgnoredAny>()?;
            }
        }
        Ok(())
    }
}

struct PackagesMapSeed<'a, F> {
    repo_name: &'a str,
    base_url: &'a str,
    sdk_int: i32,
    supported_abis: &'a [String],
    out: &'a mut Vec<StoreAppDto>,
    on_status: &'a mut F,
}

impl<'de, 'a, F: FnMut(&str)> DeserializeSeed<'de> for PackagesMapSeed<'a, F> {
    type Value = ();

    fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de, 'a, F: FnMut(&str)> Visitor<'de> for PackagesMapSeed<'a, F> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("F-Droid packages map")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<(), A::Error> {
        let mut scanned: usize = 0;
        let primary_abi = self.supported_abis.first().map(String::as_str).unwrap_or("");

        while let Some(pkg_name) = map.next_key::<String>()? {
            let raw: RawFDroidPackage = map.next_value()?;
            scanned += 1;
            if let Some(dto) = convert_fdroid_package(
                pkg_name,
                raw,
                self.repo_name,
                self.base_url,
                self.sdk_int,
                self.supported_abis,
                primary_abi,
            ) {
                self.out.push(dto);
            }
            if scanned % 250 == 0 {
                (self.on_status)(&format!(
                    "{}: streamed {scanned} pkgs ({} compatible)...",
                    self.repo_name,
                    self.out.len()
                ));
            }
        }
        Ok(())
    }
}

#[derive(Deserialize)]
struct RawFDroidPackage {
    #[serde(default)]
    metadata: RawMetadata,
    #[serde(default)]
    versions: HashMap<String, RawVersion>,
}

#[derive(Default, Deserialize)]
struct RawMetadata {
    #[serde(default)]
    name: Option<LocalizedText>,
    #[serde(default)]
    summary: Option<LocalizedText>,
    #[serde(default)]
    description: Option<LocalizedText>,
    #[serde(default)]
    categories: Vec<String>,
    #[serde(default)]
    icon: Option<HashMap<String, RawIconRef>>,
    #[serde(default, rename = "lastUpdated")]
    last_updated: i64,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum LocalizedText {
    Plain(String),
    Map(HashMap<String, String>),
}

impl LocalizedText {
    fn resolve(self) -> String {
        match self {
            LocalizedText::Plain(s) => s,
            LocalizedText::Map(mut m) => {
                if let Some(v) = m.remove("en-US") {
                    return v;
                }
                if let Some((_, v)) = m.iter().find(|(k, _)| k.to_ascii_lowercase().starts_with("en")) {
                    return v.clone();
                }
                m.into_values().next().unwrap_or_default()
            }
        }
    }
}

#[derive(Deserialize)]
#[serde(untagged)]
enum RawIconRef {
    Obj { name: Option<String> },
    Plain(String),
}

#[derive(Deserialize)]
struct RawVersion {
    #[serde(default)]
    added: i64,
    #[serde(default)]
    file: RawFile,
    #[serde(default)]
    manifest: RawManifest,
}

#[derive(Default, Deserialize)]
struct RawFile {
    #[serde(default)]
    name: String,
    #[serde(default)]
    sha256: String,
    #[serde(default)]
    size: i64,
}

#[derive(Default, Deserialize)]
struct RawManifest {
    #[serde(default, rename = "versionName")]
    version_name: String,
    #[serde(default, rename = "versionCode")]
    version_code: i64,
    #[serde(default)]
    nativecode: Vec<String>,
    #[serde(default, rename = "usesSdk")]
    uses_sdk: RawUsesSdk,
    #[serde(default)]
    features: Vec<RawFeature>,
}

#[derive(Default, Deserialize)]
struct RawUsesSdk {
    #[serde(default, rename = "minSdkVersion")]
    min_sdk_version: Option<i32>,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum RawFeature {
    Plain(String),
    Obj { name: Option<String> },
}

fn convert_fdroid_package(
    pkg_name: String,
    raw: RawFDroidPackage,
    repo_name: &str,
    base_url: &str,
    sdk_int: i32,
    supported_abis: &[String],
    primary_abi: &str,
) -> Option<StoreAppDto> {
    let mut best: Option<RawVersion> = None;

    for (_, ver) in raw.versions {
        if !ver.file.name.to_ascii_lowercase().ends_with(".apk") {
            continue;
        }
        let min_sdk = ver.manifest.uses_sdk.min_sdk_version.unwrap_or(21);
        if min_sdk > sdk_int {
            continue;
        }
        if !ver.manifest.nativecode.is_empty()
            && !ver
                .manifest
                .nativecode
                .iter()
                .any(|abi| supported_abis.iter().any(|s| s == abi))
        {
            continue;
        }
        let take = match &best {
            None => true,
            Some(curr) => {
                if ver.manifest.version_code != curr.manifest.version_code {
                    ver.manifest.version_code > curr.manifest.version_code
                } else {
                    let v_pri = ver.manifest.nativecode.iter().any(|a| a == primary_abi);
                    let c_pri = curr.manifest.nativecode.iter().any(|a| a == primary_abi);
                    v_pri && !c_pri
                }
            }
        };
        if take {
            best = Some(ver);
        }
    }

    let ver = best?;
    let name = raw
        .metadata
        .name
        .map(LocalizedText::resolve)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| pkg_name.clone());
    let summary = raw
        .metadata
        .summary
        .map(LocalizedText::resolve)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("Open-source app from {repo_name}"));
    let description = raw
        .metadata
        .description
        .map(LocalizedText::resolve)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| summary.clone());
    let category = raw
        .metadata
        .categories
        .into_iter()
        .next()
        .unwrap_or_else(|| "Open Source".to_string());

    let icon_path = raw.metadata.icon.and_then(|mut map| {
        let pick = map
            .remove("en-US")
            .or_else(|| {
                map.iter()
                    .find(|(k, _)| k.to_ascii_lowercase().starts_with("en"))
                    .map(|(_, v)| match v {
                        RawIconRef::Obj { name } => RawIconRef::Obj { name: name.clone() },
                        RawIconRef::Plain(s) => RawIconRef::Plain(s.clone()),
                    })
            })
            .or_else(|| map.into_values().next());
        match pick {
            Some(RawIconRef::Obj { name }) => name,
            Some(RawIconRef::Plain(s)) => Some(s),
            None => None,
        }
    });

    let icon_url = icon_path
        .filter(|p| !p.trim().is_empty())
        .map(|p| format!("{base_url}/{}", p.trim_start_matches('/')))
        .unwrap_or_default();

    let features: Vec<String> = ver
        .manifest
        .features
        .into_iter()
        .filter_map(|f| match f {
            RawFeature::Plain(s) => Some(s),
            RawFeature::Obj { name } => name,
        })
        .collect();

    let compat_tier = classify_tv_compat(&name, &summary, &category, &features);
    let abis = if ver.manifest.nativecode.is_empty() {
        "universal".to_string()
    } else {
        ver.manifest.nativecode.join(", ")
    };

    let version_name = if ver.manifest.version_name.is_empty() {
        ver.manifest.version_code.to_string()
    } else {
        ver.manifest.version_name
    };

    Some(StoreAppDto {
        package_name: pkg_name,
        name,
        summary,
        description: description.chars().take(1200).collect(),
        category,
        source: "FDROID".to_string(),
        repo_name: repo_name.to_string(),
        version_name,
        version_code: ver.manifest.version_code,
        download_url: format!("{base_url}/{}", ver.file.name.trim_start_matches('/')),
        sha256: ver.file.sha256,
        size_bytes: ver.file.size,
        icon_url,
        compat_tier: compat_tier.to_string(),
        abis,
        min_sdk: ver.manifest.uses_sdk.min_sdk_version.unwrap_or(21),
        updated_epoch_ms: raw.metadata.last_updated.max(ver.added),
    })
}

fn classify_tv_compat(name: &str, summary: &str, category: &str, features: &[String]) -> &'static str {
    let has_leanback = features
        .iter()
        .any(|f| f.to_ascii_lowercase().contains("leanback"));
    let hint = format!("{} {}", name.to_ascii_lowercase(), summary.to_ascii_lowercase());
    if has_leanback || hint.contains("android tv") || hint.contains(" tv ") {
        return "TV_NATIVE";
    }
    let requires_touch = features
        .iter()
        .any(|f| f.eq_ignore_ascii_case("android.hardware.touchscreen"));
    let tv_cat = matches!(
        category,
        "Multimedia" | "Internet" | "System" | "Connectivity" | "Games" | "Reading" | "Development"
    );
    if !requires_touch && tv_cat {
        "TV_COMPATIBLE"
    } else if requires_touch {
        "TOUCH_MOUSE"
    } else {
        "TV_COMPATIBLE"
    }
}

#[derive(Deserialize)]
struct GitHubRelease {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    #[serde(default)]
    assets: Vec<GitHubAsset>,
}

#[derive(Deserialize)]
struct GitHubAsset {
    #[serde(default)]
    name: String,
    #[serde(default)]
    browser_download_url: String,
    #[serde(default)]
    size: i64,
}

pub fn fetch_github_releases(
    repos: &[TrackedGitHubInput],
    supported_abis: &[String],
    mut on_status: impl FnMut(&str),
) -> Vec<StoreAppDto> {
    let agent = http_agent();
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);

    let mut apps = Vec::new();
    for repo in repos {
        on_status(&format!("Rust GitHub check: {}...", repo.owner_repo));
        let url = format!("https://api.github.com/repos/{}/releases/latest", repo.owner_repo);
        let resp = match agent
            .get(&url)
            .set("Accept", "application/vnd.github+json")
            .call()
        {
            Ok(r) => r,
            Err(_) => continue,
        };
        let release: GitHubRelease = match serde_json::from_reader(resp.into_reader()) {
            Ok(r) => r,
            Err(_) => continue,
        };
        let Some(asset) = pick_best_gh_asset(&release.assets, supported_abis) else {
            continue;
        };
        let owner = repo.owner_repo.split('/').next().unwrap_or("github");
        let version_clean = release.tag_name.trim_start_matches('v').to_string();
        let notes = release
            .body
            .unwrap_or_default()
            .chars()
            .take(900)
            .collect::<String>();

        apps.push(StoreAppDto {
            package_name: repo.package_name.clone(),
            name: repo.display_name.clone(),
            summary: format!("GitHub Release {} ({})", release.tag_name, asset.name),
            description: if notes.trim().is_empty() {
                format!("Direct GitHub release from {}", repo.owner_repo)
            } else {
                notes
            },
            category: repo.category.clone(),
            source: "GITHUB".to_string(),
            repo_name: repo.owner_repo.clone(),
            version_name: version_clean,
            version_code: sortable_version_code(&release.tag_name),
            download_url: asset.browser_download_url.clone(),
            sha256: String::new(),
            size_bytes: asset.size,
            icon_url: format!("https://github.com/{owner}.png?size=128"),
            compat_tier: repo.compat_tier.clone(),
            abis: detect_abi_label(&asset.name).to_string(),
            min_sdk: 28,
            updated_epoch_ms: now_ms,
        });
    }
    apps
}

fn pick_best_gh_asset<'a>(assets: &'a [GitHubAsset], supported_abis: &[String]) -> Option<&'a GitHubAsset> {
    assets
        .iter()
        .filter_map(|a| {
            let lower = a.name.to_ascii_lowercase();
            if !lower.ends_with(".apk") || lower.contains("debug") || lower.contains("wear") {
                return None;
            }
            let rank = abi_rank(&lower, supported_abis);
            if rank >= 99 {
                return None;
            }
            let mut score = rank * 10;
            if lower.contains("tv") || lower.contains("leanback") {
                score -= 8;
            }
            if lower.contains("release") || lower.contains("universal") {
                score -= 2;
            }
            if lower.contains("geckoincluded") {
                score += 5;
            }
            Some((score, a))
        })
        .min_by_key(|(score, _)| *score)
        .map(|(_, a)| a)
}

fn abi_rank(name_lower: &str, supported_abis: &[String]) -> i32 {
    for (idx, abi) in supported_abis.iter().enumerate() {
        let alias = match abi.as_str() {
            "arm64-v8a" => "arm64",
            "armeabi-v7a" => "armeabi",
            other => other,
        };
        if name_lower.contains(&abi.to_ascii_lowercase()) || name_lower.contains(alias) {
            return idx as i32;
        }
    }
    let known = ["x86_64", "x86", "arm64-v8a", "armeabi-v7a", "arm64", "armeabi"];
    if known.iter().any(|k| name_lower.contains(k)) {
        99
    } else {
        supported_abis.len() as i32
    }
}

fn detect_abi_label(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
    if lower.contains("arm64") {
        "arm64-v8a"
    } else if lower.contains("armeabi") || lower.contains("armv7") {
        "armeabi-v7a"
    } else if lower.contains("x86_64") {
        "x86_64"
    } else {
        "universal"
    }
}

pub fn sortable_version_code(tag: &str) -> i64 {
    let mut parts = [0i64; 3];
    let mut idx = 0usize;
    let mut current: i64 = 0;
    let mut in_num = false;
    for b in tag.bytes() {
        if b.is_ascii_digit() {
            current = current.saturating_mul(10).saturating_add((b - b'0') as i64);
            in_num = true;
        } else if in_num {
            if idx < 3 {
                parts[idx] = current;
                idx += 1;
            }
            current = 0;
            in_num = false;
        }
    }
    if in_num && idx < 3 {
        parts[idx] = current;
    }
    let code = parts[0]
        .saturating_mul(1_000_000)
        .saturating_add(parts[1].saturating_mul(1_000))
        .saturating_add(parts[2]);
    code.max(1)
}

pub fn test_aurora_dispenser(
    dispenser_url: &str,
    model: &str,
    sdk_int: i32,
    supported_abis: &[String],
) -> Result<String, String> {
    let payload = serde_json::json!({
        "UserReadableName": format!("Android TV ({model})"),
        "Build.HARDWARE": "amlogic",
        "Build.BOOTLOADER": "unknown",
        "Build.BRAND": "google",
        "Build.DEVICE": "sabrina",
        "Build.MODEL": "Chromecast",
        "Build.MANUFACTURER": "Google",
        "Build.PRODUCT": "sabrina_prod",
        "Build.VERSION.SDK_INT": sdk_int.to_string(),
        "Platforms": supported_abis.join(","),
        "Features": "android.software.leanback,android.hardware.type.television"
    })
    .to_string();

    let resp = http_agent()
        .post(dispenser_url)
        .set("Content-Type", "application/json")
        .send_string(&payload)
        .map_err(|e| format!("Dispenser HTTP error: {e}"))?;

    let body = resp
        .into_string()
        .map_err(|e| format!("Dispenser body read error: {e}"))?;
    let val: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Invalid dispenser JSON: {e}"))?;
    let email = val
        .get("email")
        .and_then(|v| v.as_str())
        .unwrap_or("anonymous");
    Ok(format!("Aurora TV session OK ({email})"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sortable_version_code() {
        assert_eq!(sortable_version_code("v24.51.2"), 24_051_002);
        assert_eq!(sortable_version_code("0.17.10"), 17_010);
    }
}
