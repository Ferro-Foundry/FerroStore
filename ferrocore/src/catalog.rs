use serde::de::{self, DeserializeSeed, Deserializer, IgnoredAny, MapAccess, Visitor};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fmt;
use std::io::{BufReader, Cursor, Read};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use zip::ZipArchive;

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

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TrackedRepoInput {
    pub owner_repo: String,
    pub package_name: String,
    pub display_name: String,
    pub category: String,
    pub compat_tier: String,
    #[serde(default)]
    pub asset_filter: String,
}

/// Resolves hostnames preferring IPv4 sockets first so dual-stack networks with broken
/// IPv6 routing (common on Jio Fiber / Jio STBs) connect immediately without hanging.
fn ipv4_first_resolver(addr: &str) -> std::io::Result<Vec<std::net::SocketAddr>> {
    use std::net::ToSocketAddrs;
    let mut addrs: Vec<std::net::SocketAddr> = addr.to_socket_addrs()?.collect();
    addrs.sort_by_key(|a| if a.is_ipv4() { 0 } else { 1 });
    Ok(addrs)
}

pub fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .resolver(ipv4_first_resolver)
        .timeout_connect(Duration::from_secs(8))
        .timeout_read(Duration::from_secs(40))
        .user_agent("F-Droid 1.21.0")
        .build()
}

pub fn api_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .resolver(ipv4_first_resolver)
        .timeout_connect(Duration::from_secs(8))
        .timeout_read(Duration::from_secs(20))
        .user_agent("FerroStoreTV/0.6 (Obtainium-Compat)")
        .build()
}

pub(crate) fn download_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .resolver(ipv4_first_resolver)
        .timeout_connect(Duration::from_secs(20))
        .timeout_read(Duration::from_secs(90))
        .user_agent("F-Droid 1.21.0")
        .build()
}

fn de_string_or_null<'de, D: Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    Ok(Option::<String>::deserialize(d)?.unwrap_or_default())
}

fn de_i64_or_null<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
    Ok(Option::<i64>::deserialize(d)?.unwrap_or(0))
}

fn de_vec_or_null<'de, D: Deserializer<'de>, T: Deserialize<'de>>(d: D) -> Result<Vec<T>, D::Error> {
    Ok(Option::<Vec<T>>::deserialize(d)?.unwrap_or_default())
}

fn de_uses_sdk_or_null<'de, D: Deserializer<'de>>(d: D) -> Result<RawUsesSdk, D::Error> {
    Ok(Option::<RawUsesSdk>::deserialize(d)?.unwrap_or_default())
}

fn mirror_candidates(clean_base: &str) -> Vec<String> {
    let mut bases = vec![clean_base.to_string()];
    if clean_base.contains("apt.izzysoft.de/fdroid/repo") {
        bases.push("https://izzyondroid.org/repo".to_string());
    } else if clean_base == "https://f-droid.org/repo" {
        bases.push("https://mirror.cyberbits.eu/fdroid/repo".to_string());
    }
    bases
}

pub fn fetch_fdroid_repo_streaming(
    repo_name: &str,
    base_url: &str,
    sdk_int: i32,
    supported_abis: &[String],
    mut on_status: impl FnMut(&str),
) -> Result<Vec<StoreAppDto>, String> {
    let primary_base = base_url.trim_end_matches('/');
    let agent = http_agent();
    let mut last_err = String::from("Connection failed");

    for (idx, clean_base) in mirror_candidates(primary_base).iter().enumerate() {
        let label = if idx == 0 {
            repo_name.to_string()
        } else {
            format!("{repo_name} (mirror)")
        };
        let index_v2_url = format!("{clean_base}/index-v2.json");
        on_status(&format!("Syncing {label}..."));

        let v2_err_msg = match agent
            .get(&index_v2_url)
            .set("Accept", "application/json")
            .call()
        {
            Ok(resp) => {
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
                match seed.deserialize(&mut deserializer) {
                    Ok(()) => {
                        on_status(&format!("{repo_name}: indexed {} apps", out.len()));
                        return Ok(out);
                    }
                    Err(v2_err) => {
                        on_status(&format!("{label}: falling back to index-v1..."));
                        format!("index-v2 parse error: {v2_err}")
                    }
                }
            }
            Err(http_err) => {
                on_status(&format!("{label}: trying index-v1..."));
                format!("{http_err}")
            }
        };

        match fetch_fdroid_v1_jar(repo_name, clean_base, sdk_int, supported_abis, &mut on_status) {
            Ok(apps) => return Ok(apps),
            Err(v1_err) => {
                last_err = if v2_err_msg.is_empty() {
                    v1_err
                } else {
                    format!("{v2_err_msg} | {v1_err}")
                };
            }
        }
    }

    Err(format!("{repo_name}: {last_err}"))
}

fn fetch_fdroid_v1_jar(
    repo_name: &str,
    base_url: &str,
    sdk_int: i32,
    supported_abis: &[String],
    on_status: &mut impl FnMut(&str),
) -> Result<Vec<StoreAppDto>, String> {
    let jar_url = format!("{base_url}/index-v1.jar");
    let resp = http_agent()
        .get(&jar_url)
        .call()
        .map_err(|e| format!("{repo_name} index-v1.jar failed: {e}"))?;

    let mut jar_bytes = Vec::new();
    resp.into_reader()
        .take(48 * 1024 * 1024)
        .read_to_end(&mut jar_bytes)
        .map_err(|e| format!("read index-v1.jar failed: {e}"))?;

    let mut archive = ZipArchive::new(Cursor::new(jar_bytes))
        .map_err(|e| format!("invalid index-v1.jar zip: {e}"))?;
    let entry = archive
        .by_name("index-v1.json")
        .map_err(|e| format!("index-v1.json missing in jar: {e}"))?;

    let v1: IndexV1Root = serde_json::from_reader(BufReader::new(entry))
        .map_err(|e| format!("parse index-v1.json failed: {e}"))?;

    let primary_abi = supported_abis.first().map(String::as_str).unwrap_or("");
    let mut out = Vec::new();

    for app in v1.apps {
        let Some(pkgs) = v1.packages.get(&app.package_name) else {
            continue;
        };
        let mut best: Option<&IndexV1Pkg> = None;
        for p in pkgs {
            if !p.apk_name.to_ascii_lowercase().ends_with(".apk") {
                continue;
            }
            if p.min_sdk_version.unwrap_or(21) > sdk_int {
                continue;
            }
            if !p.nativecode.is_empty()
                && !p
                    .nativecode
                    .iter()
                    .any(|a| supported_abis.iter().any(|s| s == a))
            {
                continue;
            }
            let take = match best {
                None => true,
                Some(c) => {
                    if p.version_code != c.version_code {
                        p.version_code > c.version_code
                    } else {
                        p.nativecode.iter().any(|a| a == primary_abi)
                            && !c.nativecode.iter().any(|a| a == primary_abi)
                    }
                }
            };
            if take {
                best = Some(p);
            }
        }
        let Some(ver) = best else { continue };
        let name = app
            .name
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| app.package_name.clone());
        let summary = clean_app_description(
            &app.summary
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| format!("Open-source app from {repo_name}")),
        );
        let desc = clean_app_description(
            &app.description
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| summary.clone()),
        );
        let category = app
            .categories
            .into_iter()
            .next()
            .unwrap_or_else(|| "Open Source".to_string());
        let icon_url = app
            .icon
            .filter(|i| !i.trim().is_empty())
            .map(|i| format!("{base_url}/icons/{}", i.trim_start_matches('/')))
            .unwrap_or_default();
        let compat_tier = classify_tv_compat(&name, &summary, &category, &ver.features);
        let abis = if ver.nativecode.is_empty() {
            "universal".to_string()
        } else {
            ver.nativecode.join(", ")
        };

        out.push(StoreAppDto {
            package_name: app.package_name,
            name,
            summary,
            description: desc.chars().take(1200).collect(),
            category,
            source: "FDROID".to_string(),
            repo_name: repo_name.to_string(),
            version_name: if ver.version_name.is_empty() {
                ver.version_code.to_string()
            } else {
                ver.version_name.clone()
            },
            version_code: ver.version_code,
            download_url: format!("{base_url}/{}", ver.apk_name.trim_start_matches('/')),
            sha256: ver.hash.clone(),
            size_bytes: ver.size,
            icon_url,
            compat_tier: compat_tier.to_string(),
            abis,
            min_sdk: ver.min_sdk_version.unwrap_or(21),
            updated_epoch_ms: app.last_updated.max(ver.added),
        });
    }

    on_status(&format!("{repo_name} (v1): indexed {} compatible apps", out.len()));
    Ok(out)
}

#[derive(Deserialize)]
struct IndexV1Root {
    #[serde(default, deserialize_with = "de_vec_or_null")]
    apps: Vec<IndexV1App>,
    #[serde(default)]
    packages: HashMap<String, Vec<IndexV1Pkg>>,
}

#[derive(Deserialize)]
struct IndexV1App {
    #[serde(default, rename = "packageName", deserialize_with = "de_string_or_null")]
    package_name: String,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    summary: Option<String>,
    #[serde(default)]
    description: Option<String>,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    categories: Vec<String>,
    #[serde(default)]
    icon: Option<String>,
    #[serde(default, rename = "lastUpdated", deserialize_with = "de_i64_or_null")]
    last_updated: i64,
}

#[derive(Deserialize)]
struct IndexV1Pkg {
    #[serde(default, rename = "apkName", deserialize_with = "de_string_or_null")]
    apk_name: String,
    #[serde(default, rename = "versionName", deserialize_with = "de_string_or_null")]
    version_name: String,
    #[serde(default, rename = "versionCode", deserialize_with = "de_i64_or_null")]
    version_code: i64,
    #[serde(default, deserialize_with = "de_string_or_null")]
    hash: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    size: i64,
    #[serde(default, rename = "minSdkVersion")]
    min_sdk_version: Option<i32>,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    nativecode: Vec<String>,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    features: Vec<String>,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    added: i64,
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
    metadata: Option<RawMetadata>,
    #[serde(default)]
    versions: Option<HashMap<String, RawVersion>>,
}

#[derive(Default, Deserialize)]
struct RawMetadata {
    #[serde(default)]
    name: Option<LocalizedText>,
    #[serde(default)]
    summary: Option<LocalizedText>,
    #[serde(default)]
    description: Option<LocalizedText>,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    categories: Vec<String>,
    #[serde(default)]
    icon: Option<HashMap<String, RawIconRef>>,
    #[serde(default, rename = "lastUpdated", deserialize_with = "de_i64_or_null")]
    last_updated: i64,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum LocalizedText {
    Plain(String),
    Map(HashMap<String, Option<String>>),
}

impl LocalizedText {
    fn resolve(self) -> String {
        match self {
            LocalizedText::Plain(s) => s,
            LocalizedText::Map(mut m) => {
                if let Some(Some(v)) = m.remove("en-US") {
                    return v;
                }
                for (k, v) in &m {
                    if k.to_ascii_lowercase().starts_with("en") {
                        if let Some(val) = v {
                            return val.clone();
                        }
                    }
                }
                m.into_values().flatten().next().unwrap_or_default()
            }
        }
    }
}

#[derive(Deserialize)]
#[serde(untagged)]
enum RawIconRef {
    Obj {
        #[serde(default)]
        name: Option<String>,
    },
    Plain(String),
}

#[derive(Deserialize)]
struct RawVersion {
    #[serde(default, deserialize_with = "de_i64_or_null")]
    added: i64,
    #[serde(default)]
    file: Option<RawFile>,
    #[serde(default)]
    manifest: Option<RawManifest>,
}

#[derive(Default, Deserialize)]
struct RawFile {
    #[serde(default, deserialize_with = "de_string_or_null")]
    name: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    sha256: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    size: i64,
}

#[derive(Default, Deserialize)]
struct RawManifest {
    #[serde(default, rename = "versionName", deserialize_with = "de_string_or_null")]
    version_name: String,
    #[serde(default, rename = "versionCode", deserialize_with = "de_i64_or_null")]
    version_code: i64,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    nativecode: Vec<String>,
    #[serde(default, rename = "usesSdk", deserialize_with = "de_uses_sdk_or_null")]
    uses_sdk: RawUsesSdk,
    #[serde(default, deserialize_with = "de_vec_or_null")]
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
    Obj {
        #[serde(default)]
        name: Option<String>,
    },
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
    let versions = raw.versions?;
    let metadata = raw.metadata.unwrap_or_default();
    let mut best: Option<(RawFile, RawManifest, i64)> = None;

    for (_, ver) in versions {
        let file = match ver.file {
            Some(f) => f,
            None => continue,
        };
        let manifest = match ver.manifest {
            Some(m) => m,
            None => continue,
        };
        if !file.name.to_ascii_lowercase().ends_with(".apk") {
            continue;
        }
        let min_sdk = manifest.uses_sdk.min_sdk_version.unwrap_or(21);
        if min_sdk > sdk_int {
            continue;
        }
        if !manifest.nativecode.is_empty()
            && !manifest
                .nativecode
                .iter()
                .any(|abi| supported_abis.iter().any(|s| s == abi))
        {
            continue;
        }
        let take = match &best {
            None => true,
            Some((_, curr_m, _)) => {
                if manifest.version_code != curr_m.version_code {
                    manifest.version_code > curr_m.version_code
                } else {
                    let v_pri = manifest.nativecode.iter().any(|a| a == primary_abi);
                    let c_pri = curr_m.nativecode.iter().any(|a| a == primary_abi);
                    v_pri && !c_pri
                }
            }
        };
        if take {
            best = Some((file, manifest, ver.added));
        }
    }

    let (file, manifest, added) = best?;
    let name = metadata
        .name
        .map(LocalizedText::resolve)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| pkg_name.clone());
    let summary = clean_app_description(
        &metadata
            .summary
            .map(LocalizedText::resolve)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| format!("Open-source app from {repo_name}")),
    );
    let description = clean_app_description(
        &metadata
            .description
            .map(LocalizedText::resolve)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| summary.clone()),
    );
    let category = metadata
        .categories
        .into_iter()
        .next()
        .unwrap_or_else(|| "Open Source".to_string());

    let icon_path = metadata.icon.and_then(|mut map| {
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

    let features: Vec<String> = manifest
        .features
        .into_iter()
        .filter_map(|f| match f {
            RawFeature::Plain(s) => Some(s),
            RawFeature::Obj { name } => name,
        })
        .collect();

    let compat_tier = classify_tv_compat(&name, &summary, &category, &features);
    let abis = if manifest.nativecode.is_empty() {
        "universal".to_string()
    } else {
        manifest.nativecode.join(", ")
    };

    let version_name = if manifest.version_name.is_empty() {
        manifest.version_code.to_string()
    } else {
        manifest.version_name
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
        version_code: manifest.version_code,
        download_url: format!("{base_url}/{}", file.name.trim_start_matches('/')),
        sha256: file.sha256,
        size_bytes: file.size,
        icon_url,
        compat_tier: compat_tier.to_string(),
        abis,
        min_sdk: manifest.uses_sdk.min_sdk_version.unwrap_or(21),
        updated_epoch_ms: metadata.last_updated.max(added),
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

// =============================================================================
// OBTAINIUM MULTI-FORGE TRACKER (GitHub + GitLab + Codeberg + Asset Filter)
// =============================================================================

#[derive(Default, Deserialize)]
struct GitHubAuthor {
    #[serde(default, rename = "type")]
    author_type: String,
}

#[derive(Deserialize)]
struct GitHubRelease {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    #[serde(default)]
    author: GitHubAuthor,
    #[serde(default)]
    assets: Vec<ReleaseAsset>,
}

#[derive(Clone)]
struct ReleaseAsset {
    name: String,
    url: String,
    size: i64,
}

impl<'de> Deserialize<'de> for ReleaseAsset {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        struct Raw {
            #[serde(default)]
            name: String,
            #[serde(default)]
            browser_download_url: String,
            #[serde(default)]
            size: i64,
        }
        let r = Raw::deserialize(d)?;
        Ok(Self {
            name: r.name,
            url: r.browser_download_url,
            size: r.size,
        })
    }
}

pub fn fetch_multiforge_releases(
    repos: &[TrackedRepoInput],
    supported_abis: &[String],
    mut on_status: impl FnMut(&str),
) -> Vec<StoreAppDto> {
    let agent = api_agent();
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);

    let mut apps = Vec::new();
    for repo in repos {
        on_status(&format!("Obtainium check: {}...", repo.display_name));
        let spec = repo.owner_repo.trim();

        let fetched = if let Some(gitlab_path) = spec.strip_prefix("gitlab:") {
            fetch_gitlab_release(&agent, repo, gitlab_path, supported_abis, now_ms)
        } else if let Some(codeberg_path) = spec.strip_prefix("codeberg:") {
            fetch_gitea_release(&agent, "https://codeberg.org", repo, codeberg_path, supported_abis, now_ms)
        } else {
            let gh_path = spec
                .trim_start_matches("https://github.com/")
                .trim_start_matches("github:")
                .trim_matches('/');
            fetch_github_release(&agent, repo, gh_path, supported_abis, now_ms)
        };

        if let Some(dto) = fetched {
            apps.push(dto);
        }
    }
    apps
}

fn fetch_github_release(
    agent: &ureq::Agent,
    repo: &TrackedRepoInput,
    owner_repo: &str,
    supported_abis: &[String],
    now_ms: i64,
) -> Option<StoreAppDto> {
    let clean_repo = owner_repo.trim_end_matches(".git").trim_matches('/');
    let latest_url = format!("https://api.github.com/repos/{clean_repo}/releases/latest");
    let mut picked: Option<(GitHubRelease, ReleaseAsset)> = None;

    if let Ok(resp) = agent
        .get(&latest_url)
        .set("Accept", "application/vnd.github+json")
        .call()
    {
        if let Ok(rel) = serde_json::from_reader::<_, GitHubRelease>(resp.into_reader()) {
            if let Some(asset) = pick_best_release_asset(&rel.assets, supported_abis, &repo.asset_filter).cloned() {
                picked = Some((rel, asset));
            }
        }
    }

    if picked.is_none() {
        let list_url = format!("https://api.github.com/repos/{clean_repo}/releases?per_page=8");
        let r = agent
            .get(&list_url)
            .set("Accept", "application/vnd.github+json")
            .call()
            .ok()?;
        let list: Vec<GitHubRelease> = serde_json::from_reader(r.into_reader()).ok()?;
        for rel in list {
            if let Some(asset) = pick_best_release_asset(&rel.assets, supported_abis, &repo.asset_filter).cloned() {
                picked = Some((rel, asset));
                break;
            }
        }
    }

    let (release, asset) = picked?;
    let owner = clean_repo.split('/').next().unwrap_or("");
    let icon_url = if release.author.author_type.eq_ignore_ascii_case("Organization") && !owner.is_empty() {
        format!("https://github.com/{owner}.png?size=128")
    } else {
        String::new()
    };
    let notes = clean_app_description(&release.body.unwrap_or_default())
        .chars()
        .take(1200)
        .collect::<String>();

    Some(StoreAppDto {
        package_name: repo.package_name.clone(),
        name: repo.display_name.clone(),
        summary: format!("GitHub {} ({})", release.tag_name, asset.name),
        description: if notes.trim().is_empty() {
            format!("Direct release from github.com/{clean_repo}")
        } else {
            notes
        },
        category: repo.category.clone(),
        source: "OBTAINIUM".to_string(),
        repo_name: repo.owner_repo.clone(),
        version_name: release.tag_name.trim_start_matches('v').to_string(),
        version_code: sortable_version_code(&release.tag_name),
        download_url: asset.url.clone(),
        sha256: String::new(),
        size_bytes: asset.size,
        icon_url,
        compat_tier: repo.compat_tier.clone(),
        abis: detect_abi_label(&asset.name).to_string(),
        min_sdk: 28,
        updated_epoch_ms: now_ms,
    })
}

fn fetch_gitlab_release(
    agent: &ureq::Agent,
    repo: &TrackedRepoInput,
    project_path: &str,
    supported_abis: &[String],
    now_ms: i64,
) -> Option<StoreAppDto> {
    #[derive(Deserialize)]
    struct GlRelease {
        #[serde(default)]
        tag_name: String,
        #[serde(default)]
        description: Option<String>,
        #[serde(default)]
        assets: GlAssets,
    }
    #[derive(Default, Deserialize)]
    struct GlAssets {
        #[serde(default)]
        links: Vec<GlLink>,
    }
    #[derive(Deserialize)]
    struct GlLink {
        #[serde(default)]
        name: String,
        #[serde(default)]
        direct_asset_url: String,
        #[serde(default)]
        url: String,
    }

    let encoded = project_path.trim_matches('/').replace('/', "%2F");
    let url = format!("https://gitlab.com/api/v4/projects/{encoded}/releases?per_page=3");
    let resp = agent.get(&url).call().ok()?;
    let releases: Vec<GlRelease> = serde_json::from_reader(resp.into_reader()).ok()?;
    let rel = releases.into_iter().next()?;

    let assets: Vec<ReleaseAsset> = rel
        .assets
        .links
        .into_iter()
        .map(|l| ReleaseAsset {
            name: l.name,
            url: if l.direct_asset_url.is_empty() { l.url } else { l.direct_asset_url },
            size: 0,
        })
        .collect();

    let asset = pick_best_release_asset(&assets, supported_abis, &repo.asset_filter)?;
    let gl_desc = clean_app_description(
        &rel.description
            .unwrap_or_else(|| format!("Direct release from gitlab.com/{project_path}")),
    );
    Some(StoreAppDto {
        package_name: repo.package_name.clone(),
        name: repo.display_name.clone(),
        summary: format!("GitLab {} ({})", rel.tag_name, asset.name),
        description: gl_desc.chars().take(1200).collect(),
        category: repo.category.clone(),
        source: "OBTAINIUM".to_string(),
        repo_name: repo.owner_repo.clone(),
        version_name: rel.tag_name.trim_start_matches('v').to_string(),
        version_code: sortable_version_code(&rel.tag_name),
        download_url: asset.url.clone(),
        sha256: String::new(),
        size_bytes: 0,
        icon_url: String::new(),
        compat_tier: repo.compat_tier.clone(),
        abis: detect_abi_label(&asset.name).to_string(),
        min_sdk: 28,
        updated_epoch_ms: now_ms,
    })
}

fn fetch_gitea_release(
    agent: &ureq::Agent,
    host_base: &str,
    repo: &TrackedRepoInput,
    owner_repo: &str,
    supported_abis: &[String],
    now_ms: i64,
) -> Option<StoreAppDto> {
    let url = format!("{host_base}/api/v1/repos/{}/releases?limit=3", owner_repo.trim_matches('/'));
    let resp = agent.get(&url).call().ok()?;
    let releases: Vec<GitHubRelease> = serde_json::from_reader(resp.into_reader()).ok()?;
    let rel = releases.into_iter().next()?;
    let asset = pick_best_release_asset(&rel.assets, supported_abis, &repo.asset_filter)?;
    let cb_desc = clean_app_description(
        &rel.body
            .unwrap_or_else(|| format!("Direct release from {host_base}/{owner_repo}")),
    );
    Some(StoreAppDto {
        package_name: repo.package_name.clone(),
        name: repo.display_name.clone(),
        summary: format!("Codeberg {} ({})", rel.tag_name, asset.name),
        description: cb_desc.chars().take(1200).collect(),
        category: repo.category.clone(),
        source: "OBTAINIUM".to_string(),
        repo_name: repo.owner_repo.clone(),
        version_name: rel.tag_name.trim_start_matches('v').to_string(),
        version_code: sortable_version_code(&rel.tag_name),
        download_url: asset.url.clone(),
        sha256: String::new(),
        size_bytes: asset.size,
        icon_url: String::new(),
        compat_tier: repo.compat_tier.clone(),
        abis: detect_abi_label(&asset.name).to_string(),
        min_sdk: 28,
        updated_epoch_ms: now_ms,
    })
}

pub fn parse_obtainium_export_json(raw_json: &str) -> Result<Vec<TrackedRepoInput>, String> {
    let val: serde_json::Value =
        serde_json::from_str(raw_json).map_err(|e| format!("Invalid Obtainium JSON: {e}"))?;
    let arr = if let Some(list) = val.get("apps").and_then(|v| v.as_array()) {
        list
    } else if let Some(list) = val.as_array() {
        list
    } else {
        return Err("Expected Obtainium JSON with 'apps' array".to_string());
    };

    let mut out = Vec::new();
    for item in arr {
        let url = item
            .get("url")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim();
        if url.is_empty() {
            continue;
        }
        let owner_repo = normalize_forge_url(url);
        if owner_repo.is_empty() {
            continue;
        }
        let pkg = item
            .get("id")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| format!("obt.{}", owner_repo.replace(['/', ':'], ".").to_ascii_lowercase()));
        let name = item
            .get("name")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| owner_repo.rsplit('/').next().unwrap_or(&owner_repo).to_string());

        out.push(TrackedRepoInput {
            owner_repo,
            package_name: pkg,
            display_name: name,
            category: "Obtainium".to_string(),
            compat_tier: "TV_COMPATIBLE".to_string(),
            asset_filter: String::new(),
        });
    }
    Ok(out)
}

pub fn normalize_forge_url(raw: &str) -> String {
    let trimmed = raw.trim().trim_end_matches('/').trim_end_matches(".git");
    for prefix in ["https://github.com/", "http://github.com/"] {
        if let Some(rest) = trimmed.strip_prefix(prefix) {
            let parts: Vec<&str> = rest.split('/').take(2).collect();
            if parts.len() == 2 {
                return format!("{}/{}", parts[0], parts[1].trim_end_matches(".git"));
            }
        }
    }
    for prefix in ["https://gitlab.com/", "http://gitlab.com/"] {
        if let Some(rest) = trimmed.strip_prefix(prefix) {
            return format!("gitlab:{}", rest.trim_end_matches(".git"));
        }
    }
    for prefix in ["https://codeberg.org/", "http://codeberg.org/"] {
        if let Some(rest) = trimmed.strip_prefix(prefix) {
            let parts: Vec<&str> = rest.split('/').take(2).collect();
            if parts.len() == 2 {
                return format!("codeberg:{}/{}", parts[0], parts[1].trim_end_matches(".git"));
            }
        }
    }
    if trimmed.contains('/') && !trimmed.starts_with("http") {
        return trimmed.to_string();
    }
    String::new()
}

fn pick_best_release_asset<'a>(
    assets: &'a [ReleaseAsset],
    supported_abis: &[String],
    asset_filter: &str,
) -> Option<&'a ReleaseAsset> {
    let filter_lower = asset_filter.trim().to_ascii_lowercase();
    assets
        .iter()
        .filter_map(|a| {
            let lower = a.name.to_ascii_lowercase();
            let is_pkg = lower.ends_with(".apk")
                || lower.ends_with(".apks")
                || lower.ends_with(".xapk")
                || lower.ends_with(".apkm");
            if !is_pkg || lower.contains("wear") {
                return None;
            }
            if !filter_lower.is_empty() && !lower.contains(&filter_lower) {
                return None;
            }
            let rank = abi_rank(&lower, supported_abis);
            if rank >= 99 {
                return None;
            }
            let mut score = rank * 10;
            if lower.contains("debug") {
                score += 30;
            }
            if lower.ends_with(".apk") {
                score -= 3;
            }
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

#[derive(Debug, Clone)]
pub struct AptoideSplitEntry {
    pub name: String,
    pub urls: Vec<String>,
    pub sha256: String,
    pub size_bytes: i64,
}

#[derive(Debug, Clone)]
pub struct AptoideInstallBundle {
    pub app: StoreAppDto,
    pub base_urls: Vec<String>,
    pub base_sha256: String,
    pub base_size: i64,
    pub splits: Vec<AptoideSplitEntry>,
}

#[derive(Deserialize)]
struct ApApp {
    #[serde(default, deserialize_with = "de_string_or_null")]
    name: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    package: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    size: i64,
    #[serde(default, deserialize_with = "de_string_or_null")]
    icon: String,
    #[serde(default)]
    file: Option<ApFile>,
    #[serde(default)]
    obb: Option<serde_json::Value>,
    #[serde(default)]
    developer: Option<ApDev>,
    #[serde(default)]
    media: Option<ApMedia>,
    #[serde(default)]
    store: Option<ApStore>,
    #[serde(default)]
    stats: Option<ApStats>,
    #[serde(default)]
    aab: Option<ApAab>,
}

#[derive(Deserialize)]
struct ApFile {
    #[serde(default, deserialize_with = "de_string_or_null")]
    vername: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    vercode: i64,
    #[serde(default, deserialize_with = "de_string_or_null")]
    sha256: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    filesize: i64,
    #[serde(default, deserialize_with = "de_string_or_null")]
    path: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    path_alt: String,
    #[serde(default)]
    malware: Option<ApMalware>,
    #[serde(default)]
    hardware: Option<ApHardware>,
}

#[derive(Deserialize)]
struct ApHardware {
    #[serde(default, deserialize_with = "de_vec_or_null")]
    cpus: Vec<String>,
}

#[derive(Deserialize)]
struct ApMalware {
    #[serde(default, deserialize_with = "de_string_or_null")]
    rank: String,
}

#[derive(Deserialize)]
struct ApDev {
    #[serde(default, deserialize_with = "de_string_or_null")]
    name: String,
}

#[derive(Deserialize)]
struct ApMedia {
    #[serde(default, deserialize_with = "de_string_or_null")]
    description: String,
}

#[derive(Deserialize)]
struct ApStore {
    #[serde(default, deserialize_with = "de_string_or_null")]
    name: String,
}

#[derive(Deserialize)]
struct ApStats {
    #[serde(default, deserialize_with = "de_i64_or_null")]
    downloads: i64,
}

#[derive(Deserialize)]
struct ApAab {
    #[serde(default, deserialize_with = "de_vec_or_null")]
    required_split_types: Vec<String>,
    #[serde(default, deserialize_with = "de_vec_or_null")]
    splits: Vec<ApAabSplit>,
}

#[derive(Deserialize)]
struct ApAabSplit {
    #[serde(default, deserialize_with = "de_string_or_null")]
    name: String,
    #[serde(default, deserialize_with = "de_string_or_null", rename = "type")]
    split_type: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    path: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    path_alt: String,
    #[serde(default, deserialize_with = "de_string_or_null")]
    sha256: String,
    #[serde(default, deserialize_with = "de_i64_or_null")]
    filesize: i64,
}

fn collect_http_urls(primary: &str, alt: &str) -> Vec<String> {
    let mut urls = Vec::new();
    if primary.starts_with("http") {
        urls.push(primary.to_string());
    }
    if alt.starts_with("http") && !urls.iter().any(|u| u == alt) {
        urls.push(alt.to_string());
    }
    urls
}

fn select_aptoide_splits(
    aab: &ApAab,
    supported_abis: &[String],
    package_name: &str,
) -> Result<(Vec<AptoideSplitEntry>, i64), String> {
    let known_abis = ["arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86"];
    let requires_abi = aab
        .required_split_types
        .iter()
        .any(|t| t.eq_ignore_ascii_case("ABI"))
        || aab
            .splits
            .iter()
            .any(|s| s.split_type.eq_ignore_ascii_case("ABI"));

    let mut chosen = Vec::new();
    let mut matched_abi = false;
    let mut density_candidates: Vec<(usize, AptoideSplitEntry)> = Vec::new();
    let density_order = ["xhdpi", "tvdpi", "hdpi", "xxhdpi", "nodpi", "anydpi", "mdpi"];

    for s in &aab.splits {
        let urls = collect_http_urls(&s.path, &s.path_alt);
        if urls.is_empty() {
            continue;
        }
        let lower = s.name.to_ascii_lowercase();
        let entry = AptoideSplitEntry {
            name: if s.name.ends_with(".apk") {
                s.name.clone()
            } else {
                format!("{}.apk", s.name)
            },
            urls,
            sha256: s.sha256.clone(),
            size_bytes: s.filesize,
        };

        let is_abi_split = s.split_type.eq_ignore_ascii_case("ABI")
            || known_abis.iter().any(|abi| lower.contains(*abi));
        if is_abi_split {
            if let Some(abi) = known_abis.iter().find(|abi| lower.contains(**abi)) {
                let norm = abi.replace('_', "-");
                if supported_abis.is_empty()
                    || supported_abis.iter().any(|sup| sup.eq_ignore_ascii_case(&norm))
                {
                    matched_abi = true;
                    chosen.push(entry);
                }
            }
            continue;
        }

        if s.split_type.eq_ignore_ascii_case("DENSITY") {
            let prio = density_order
                .iter()
                .position(|d| lower.contains(*d))
                .unwrap_or(99);
            density_candidates.push((prio, entry));
            continue;
        }

        if s.split_type.eq_ignore_ascii_case("LOCALE") {
            if lower == "config.en" || lower.starts_with("config.en_") || lower.starts_with("config.en-") {
                chosen.push(entry);
            }
            continue;
        }

        chosen.push(entry);
    }

    if !density_candidates.is_empty() {
        density_candidates.sort_by_key(|(prio, _)| *prio);
        chosen.push(density_candidates.remove(0).1);
    }

    if requires_abi && !matched_abi && !supported_abis.is_empty() {
        return Err(format!(
            "Verified APK bundle for {package_name} has no compatible {} ABI split",
            supported_abis.join(", ")
        ));
    }

    let extra_size: i64 = chosen.iter().map(|s| s.size_bytes.max(0)).sum();
    Ok((chosen, extra_size))
}

fn classify_aptoide_compat(name: &str, pkg: &str, cleaned_desc: &str) -> &'static str {
    let pkg_lower = pkg.to_ascii_lowercase();
    let hint = format!(
        "{} {} {}",
        name.to_ascii_lowercase(),
        pkg_lower,
        cleaned_desc.to_ascii_lowercase()
    );
    if hint.contains("android tv")
        || hint.contains("leanback")
        || hint.contains("fire tv")
        || hint.contains("google tv")
        || pkg_lower.ends_with(".tv")
        || pkg_lower.contains(".television")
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
    }
}

fn normalize_cpu_abi(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().replace('_', "-").as_str() {
        "armeabi-v7" | "armv7" | "armeabi-v7a" => "armeabi-v7a".to_string(),
        "arm64-v8a" | "aarch64" | "arm64" => "arm64-v8a".to_string(),
        "x86-64" | "amd64" => "x86_64".to_string(),
        other => other.to_string(),
    }
}

fn check_hardware_cpus_compatible(
    cpus: &[String],
    supported_abis: &[String],
    package_name: &str,
) -> Result<(), String> {
    if cpus.is_empty() || supported_abis.is_empty() {
        return Ok(());
    }
    let norm_sup: Vec<String> = supported_abis.iter().map(|s| normalize_cpu_abi(s)).collect();
    let matches = cpus
        .iter()
        .map(|c| normalize_cpu_abi(c))
        .any(|c| c == "universal" || c == "all" || norm_sup.iter().any(|s| s == &c));
    if matches {
        Ok(())
    } else {
        Err(format!(
            "Verified APK for {package_name} requires [{}] (no compatible {} build)",
            cpus.join(", "),
            supported_abis.join(", ")
        ))
    }
}

fn ap_app_to_store_dto(
    item: ApApp,
    supported_abis: &[String],
    abis_label: &str,
    now_ms: i64,
    require_trusted: bool,
    require_compat: bool,
) -> Result<(StoreAppDto, Vec<String>, bool, i64, i64, Vec<AptoideSplitEntry>, i64), String> {
    if item.package.is_empty() || item.name.is_empty() {
        return Err("Missing package metadata".to_string());
    }
    if item.obb.as_ref().map_or(false, |v| !v.is_null()) {
        return Err("OBB apps are not supported".to_string());
    }
    let file = item
        .file
        .ok_or_else(|| "Verified catalog entry missing APK file".to_string())?;
    let urls = collect_http_urls(&file.path, &file.path_alt);
    let chosen_url = urls
        .first()
        .cloned()
        .ok_or_else(|| "Verified catalog entry missing download URL".to_string())?;

    let is_trusted = file
        .malware
        .as_ref()
        .map_or(false, |m| m.rank.eq_ignore_ascii_case("TRUSTED"));
    if require_trusted && !is_trusted {
        return Err("APK failed Trusted malware check".to_string());
    }

    let hw_cpus = file.hardware.map(|h| h.cpus).unwrap_or_default();
    if require_compat {
        check_hardware_cpus_compatible(&hw_cpus, supported_abis, &item.package)?;
    }

    let official_store = item
        .store
        .as_ref()
        .map_or(false, |s| s.name.eq_ignore_ascii_case("apps"));
    let downloads = item.stats.as_ref().map_or(0, |s| s.downloads);

    let (splits, split_bytes) = if let Some(aab) = item.aab.as_ref() {
        if aab.splits.is_empty() {
            (Vec::new(), 0)
        } else if require_compat {
            select_aptoide_splits(aab, supported_abis, &item.package)?
        } else {
            select_aptoide_splits(aab, supported_abis, &item.package).unwrap_or((Vec::new(), 0))
        }
    } else {
        (Vec::new(), 0)
    };

    let dev_name = item.developer.map(|d| d.name).unwrap_or_default();
    let raw_desc = item.media.map(|m| m.description).unwrap_or_default();
    let cleaned_desc = clean_app_description(&raw_desc);
    let summary = if dev_name.is_empty() {
        "Verified APK Store".to_string()
    } else {
        format!("By {dev_name} • Verified APK")
    };
    let compat_tier = classify_aptoide_compat(&item.name, &item.package, &cleaned_desc);
    let base_size = if file.filesize > 0 { file.filesize } else { item.size };
    let total_size = if splits.is_empty() {
        base_size
    } else {
        base_size.max(0).saturating_add(split_bytes)
    };
    let vercode = file.vercode.max(1);
    let display_abis = if !hw_cpus.is_empty() {
        hw_cpus.join(", ")
    } else {
        abis_label.to_string()
    };

    let dto = StoreAppDto {
        package_name: item.package,
        name: item.name,
        summary: summary.clone(),
        description: if cleaned_desc.is_empty() {
            summary
        } else {
            cleaned_desc.chars().take(2400).collect()
        },
        category: "Verified Store".to_string(),
        source: "APTOIDE".to_string(),
        repo_name: "Aptoide Trusted".to_string(),
        version_name: if file.vername.is_empty() {
            vercode.to_string()
        } else {
            file.vername
        },
        version_code: vercode,
        download_url: chosen_url,
        sha256: file.sha256.clone(),
        size_bytes: total_size,
        icon_url: item.icon,
        compat_tier: compat_tier.to_string(),
        abis: display_abis,
        min_sdk: 21,
        updated_epoch_ms: now_ms,
    };
    Ok((dto, urls, official_store, downloads, vercode, splits, base_size))
}

fn fetch_aptoide_meta_internal(
    package_name: &str,
    supported_abis: &[String],
    require_compat: bool,
) -> Result<AptoideInstallBundle, String> {
    let encoded = percent_encode_query(package_name.trim());
    let url = format!("https://ws75.aptoide.com/api/7/app/getMeta?package_name={encoded}&aab=1");
    let resp = api_agent()
        .get(&url)
        .set("Accept", "application/json")
        .call()
        .map_err(|e| format!("Verified catalog details failed: {e}"))?;

    #[derive(Deserialize)]
    struct ApMetaResp {
        #[serde(default)]
        data: Option<ApApp>,
    }
    let parsed: ApMetaResp = serde_json::from_reader(resp.into_reader())
        .map_err(|e| format!("Verified catalog meta JSON error: {e}"))?;
    let item = parsed
        .data
        .ok_or_else(|| format!("No Verified catalog entry for {package_name}"))?;

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let abis_label = if supported_abis.is_empty() {
        "universal".to_string()
    } else {
        supported_abis.join(", ")
    };
    let (app, base_urls, _official, _dl, _vc, splits, base_size) =
        ap_app_to_store_dto(item, supported_abis, &abis_label, now_ms, false, require_compat)?;
    let base_sha256 = app.sha256.clone();
    Ok(AptoideInstallBundle {
        app,
        base_urls,
        base_sha256,
        base_size,
        splits,
    })
}

pub fn fetch_aptoide_meta_bundle(
    package_name: &str,
    supported_abis: &[String],
) -> Result<AptoideInstallBundle, String> {
    fetch_aptoide_meta_internal(package_name, supported_abis, true)
}

pub fn fetch_aptoide_details(
    package_name: &str,
    supported_abis: &[String],
) -> Result<StoreAppDto, String> {
    match fetch_aptoide_meta_internal(package_name, supported_abis, false) {
        Ok(b) => Ok(b.app),
        Err(e) => Err(e),
    }
}

pub fn search_aptoide_trusted(query: &str, supported_abis: &[String]) -> Result<Vec<StoreAppDto>, String> {
    let q = query.trim();
    if q.is_empty() {
        return Ok(Vec::new());
    }
    let encoded = percent_encode_query(q);
    let url = format!("https://ws75.aptoide.com/api/7/apps/search?query={encoded}&limit=40&trusted=true");
    let resp = api_agent()
        .get(&url)
        .set("Accept", "application/json")
        .call()
        .map_err(|e| format!("Verified catalog search failed: {e}"))?;

    #[derive(Deserialize)]
    struct ApResp {
        #[serde(default)]
        datalist: Option<ApDataList>,
    }
    #[derive(Deserialize)]
    struct ApDataList {
        #[serde(default, deserialize_with = "de_vec_or_null")]
        list: Vec<ApApp>,
    }

    let parsed: ApResp = serde_json::from_reader(resp.into_reader())
        .map_err(|e| format!("Verified catalog JSON error: {e}"))?;
    let list = parsed.datalist.map(|d| d.list).unwrap_or_default();
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    let abis_label = if supported_abis.is_empty() {
        "universal".to_string()
    } else {
        supported_abis.join(", ")
    };

    let q_is_pkg = q.contains('.');
    struct RankedCandidate {
        exact_pkg: bool,
        official_store: bool,
        downloads: i64,
        vercode: i64,
        norm_title: String,
        app: StoreAppDto,
    }

    let mut ranked: Vec<RankedCandidate> = Vec::new();
    for item in list {
        let exact_pkg = q_is_pkg && item.package.eq_ignore_ascii_case(q);
        let Ok((dto, _urls, official_store, downloads, vercode, _splits, _base_sz)) =
            ap_app_to_store_dto(item, supported_abis, &abis_label, now_ms, true, false)
        else {
            continue;
        };
        if !exact_pkg && downloads < 25_000 {
            continue;
        }
        let norm_title = normalize_search_title(&dto.name);
        ranked.push(RankedCandidate {
            exact_pkg,
            official_store,
            downloads,
            vercode,
            norm_title,
            app: dto,
        });
    }

    ranked.sort_by(|a, b| {
        b.exact_pkg
            .cmp(&a.exact_pkg)
            .then_with(|| b.official_store.cmp(&a.official_store))
            .then_with(|| b.downloads.cmp(&a.downloads))
            .then_with(|| b.vercode.cmp(&a.vercode))
    });

    let mut out: Vec<StoreAppDto> = Vec::new();
    let mut seen_titles: Vec<String> = Vec::new();
    for cand in ranked {
        if out.iter().any(|e| e.package_name == cand.app.package_name) {
            continue;
        }
        if !q_is_pkg
            && !cand.norm_title.is_empty()
            && seen_titles.iter().any(|t| t == &cand.norm_title)
        {
            continue;
        }
        seen_titles.push(cand.norm_title);
        out.push(cand.app);
    }
    Ok(out)
}

fn normalize_search_title(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut prev_space = true;
    for ch in input.chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
            prev_space = false;
        } else if !prev_space {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim().to_string()
}

fn percent_encode_query(input: &str) -> String {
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

/// Converts HTML + Markdown + broken template tokens from F-Droid / GitHub / Play Store
/// descriptions into clean, readable plain text for TV display.
pub(crate) fn clean_app_description(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let mut s = raw.replace("\r\n", "\n").replace('\r', "\n");

    // Preserve structural line breaks and list items before stripping HTML tags
    for (pat, rep) in [
        ("<br>", "\n"),
        ("<br/>", "\n"),
        ("<br />", "\n"),
        ("<BR>", "\n"),
        ("</p>", "\n\n"),
        ("</P>", "\n\n"),
        ("</div>", "\n"),
        ("</h1>", "\n\n"),
        ("</h2>", "\n\n"),
        ("</h3>", "\n\n"),
        ("</h4>", "\n"),
        ("</li>", "\n"),
        ("<li>", "• "),
        ("<LI>", "• "),
    ] {
        s = s.replace(pat, rep);
    }

    // Strip HTML tags
    let mut no_tags = String::with_capacity(s.len());
    let mut in_tag = false;
    for ch in s.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => no_tags.push(ch),
            _ => {}
        }
    }

    // Decode common HTML entities
    let mut decoded = no_tags
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&ndash;", "–")
        .replace("&mdash;", "—")
        .replace("&hellip;", "...");

    // Strip unexpanded placeholder tokens like `${editing}`
    while let Some(start) = decoded.find("${") {
        if let Some(rel_end) = decoded[start + 2..].find('}') {
            let end = start + 2 + rel_end + 1;
            if end - start <= 40 {
                decoded.replace_range(start..end, "");
                continue;
            }
        }
        break;
    }

    // Strip markdown links `[label](url)` -> `label`
    decoded = strip_markdown_links(&decoded);

    let mut lines_out: Vec<String> = Vec::new();
    let mut blank_run = 0usize;
    for raw_line in decoded.lines() {
        let mut line = raw_line.trim().to_string();
        if line.is_empty() {
            blank_run += 1;
            if blank_run == 1 && !lines_out.is_empty() {
                lines_out.push(String::new());
            }
            continue;
        }
        blank_run = 0;

        // Clean markdown headings `### Heading`
        if line.starts_with('#') {
            let trimmed_hashes = line.trim_start_matches('#').trim();
            if !trimmed_hashes.is_empty() {
                if !lines_out.is_empty() && !lines_out.last().map_or(false, |l| l.is_empty()) {
                    lines_out.push(String::new());
                }
                line = trimmed_hashes.to_string();
            }
        }

        // Convert leading markdown bullets `* item` or `- item` to clean `• item`
        if let Some(rest) = line.strip_prefix("* ").or_else(|| line.strip_prefix("- ")) {
            line = format!("• {}", rest.trim());
        }

        line = line.replace("**", "").replace("__", "").replace('`', "");
        let collapsed: String = line.split_whitespace().collect::<Vec<_>>().join(" ");
        if !collapsed.is_empty() {
            lines_out.push(collapsed);
        }
    }

    while lines_out.last().map_or(false, |l| l.is_empty()) {
        lines_out.pop();
    }
    lines_out.join("\n")
}

fn strip_markdown_links(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(open) = rest.find('[') {
        out.push_str(&rest[..open]);
        let after_open = &rest[open + 1..];
        if let Some(close_bracket) = after_open.find("](") {
            let label = &after_open[..close_bracket];
            let after_paren = &after_open[close_bracket + 2..];
            if let Some(close_paren) = after_paren.find(')') {
                out.push_str(label);
                rest = &after_paren[close_paren + 1..];
                continue;
            }
        }
        out.push('[');
        rest = after_open;
    }
    out.push_str(rest);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_clean_app_description_html_and_markdown() {
        let html = "<h2><b>View and modify</b></h2><p>Fast editor. ${editing}<br/>• Item &amp; more</p>";
        let cleaned = clean_app_description(html);
        assert_eq!(cleaned, "View and modify\n\nFast editor.\n• Item & more");

        let md = "### New features\n* **Added** [overlay](https://example.com) engine";
        let cleaned_md = clean_app_description(md);
        assert_eq!(cleaned_md, "New features\n• Added overlay engine");
    }

    #[test]
    fn test_normalize_forge_url() {
        assert_eq!(
            normalize_forge_url("https://github.com/NuvioMedia/NuvioTV.git"),
            "NuvioMedia/NuvioTV"
        );
        assert_eq!(
            normalize_forge_url("https://github.com/Owner/Launcher/releases"),
            "Owner/Launcher"
        );
        assert_eq!(
            normalize_search_title("MX Player (Pro / TV)!"),
            "mx player pro tv"
        );
    }
}
