//! The lease cache and the last-seen record: the files of docs/validating.md § Caching, shared by every SDK.
//!
//! | File | Content |
//! |---|---|
//! | `lease-<namespace>-<sha256>.json` | `{"format": 1, "lease": "<jws>", "renewal_attempted_at": 1798675200, "last_result": "issued"}` |
//! | `last-seen-<namespace>` | one line: the latest time the check passed, Unix seconds |
//!
//! Writes go to a temporary file in the same directory, then a rename. Files are created readable by the user only
//! where the OS supports it.

use std::fmt;
use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::Value;
use sha2::{Digest, Sha256};

/// The `format` written into lease files.
pub const FORMAT: i64 = 1;

/// `last-seen-<namespace>` is rewritten at most this often, in seconds.
pub const LAST_SEEN_INTERVAL: i64 = 60 * 60;

/// The lowercase hex SHA-256 of a license key after trimming surrounding whitespace.
pub fn key_hash(key: &str) -> String {
    Sha256::digest(key.trim().as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

/// The lease file's name for `key`: `lease-<namespace>-<sha256>.json`. Never contains the key.
pub fn lease_file_name(namespace: &str, key: &str) -> String {
    format!("lease-{namespace}-{}.json", key_hash(key))
}

/// The last-seen file's name: `last-seen-<namespace>`.
pub fn last_seen_file_name(namespace: &str) -> String {
    format!("last-seen-{namespace}")
}

/// The cache directory a product uses: the directory in the environment variable `override_var` (such as
/// `KURKIK_CACHE`) when it is set and not empty, else the product's state directory `app`: macOS
/// `~/Library/Application Support/<app>`, Windows `%LOCALAPPDATA%\<app>`, elsewhere `$XDG_STATE_HOME/<app>`
/// (default `~/.local/state/<app>`). `None` when neither can be found.
pub fn default_cache_dir(override_var: Option<&str>, app: &str) -> Option<PathBuf> {
    default_cache_dir_with(override_var, app, &|name| std::env::var_os(name).map(PathBuf::from))
}

pub(crate) fn default_cache_dir_with(
    override_var: Option<&str>,
    app: &str,
    env: &dyn Fn(&str) -> Option<PathBuf>,
) -> Option<PathBuf> {
    let var = |name: &str| env(name).filter(|p| !p.as_os_str().is_empty());
    if let Some(dir) = override_var.and_then(var) {
        return Some(dir);
    }
    let base = if cfg!(target_os = "macos") {
        var("HOME").map(|h| h.join("Library").join("Application Support"))
    } else if cfg!(windows) {
        var("LOCALAPPDATA")
    } else {
        var("XDG_STATE_HOME").or_else(|| var("HOME").map(|h| h.join(".local").join("state")))
    };
    base.map(|b| b.join(app))
}

/// The answer of the last renewal, as stored in `last_result`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum LastResult {
    /// `200`.
    Issued,
    /// `403`.
    NoAccess,
    /// `400`.
    Rejected,
    /// Anything else: `429`, `5xx`, a timeout, no network.
    Unavailable,
}

impl LastResult {
    /// The value in the file: `issued`, `no_access`, `rejected` or `unavailable`.
    pub fn code(self) -> &'static str {
        match self {
            LastResult::Issued => "issued",
            LastResult::NoAccess => "no_access",
            LastResult::Rejected => "rejected",
            LastResult::Unavailable => "unavailable",
        }
    }

    /// The result for a value in the file, or `None` for an unknown one.
    pub fn from_code(code: &str) -> Option<LastResult> {
        [LastResult::Issued, LastResult::NoAccess, LastResult::Rejected, LastResult::Unavailable]
            .into_iter()
            .find(|r| r.code() == code)
    }
}

impl fmt::Display for LastResult {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.code())
    }
}

/// One lease file.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CacheEntry {
    /// The lease; `None` after a `403`.
    pub lease: Option<String>,
    /// When the last renewal was attempted (recorded before the request), Unix seconds; `0` for never.
    pub renewal_attempted_at: i64,
    /// The answer of the last renewal, when known.
    pub last_result: Option<LastResult>,
}

impl CacheEntry {
    /// Reads a lease file's content. `None` when it isn't a JSON object or its `format` is not `1`. Unknown fields
    /// are ignored; a missing `format` (files written before it existed) counts as `1`.
    pub fn from_json(text: &str) -> Option<CacheEntry> {
        let Value::Object(map) = serde_json::from_str::<Value>(text).ok()? else {
            return None;
        };
        match map.get("format") {
            None => {}
            Some(f) if f.as_i64() == Some(FORMAT) => {}
            Some(_) => return None,
        }
        Some(CacheEntry {
            lease: map.get("lease").and_then(Value::as_str).map(str::to_string).filter(|l| !l.trim().is_empty()),
            renewal_attempted_at: map.get("renewal_attempted_at").and_then(Value::as_i64).unwrap_or(0),
            last_result: map.get("last_result").and_then(Value::as_str).and_then(LastResult::from_code),
        })
    }

    /// The file's content: `format`, then `lease` when there is one, `renewal_attempted_at`, `last_result` when known.
    pub fn to_json(&self) -> String {
        // Written by hand to keep the documented field order (serde_json's map sorts keys).
        let mut text = format!("{{\"format\":{FORMAT}");
        if let Some(lease) = &self.lease {
            text.push_str(&format!(",\"lease\":{}", Value::from(lease.as_str())));
        }
        text.push_str(&format!(",\"renewal_attempted_at\":{}", self.renewal_attempted_at));
        if let Some(result) = self.last_result {
            text.push_str(&format!(",\"last_result\":\"{}\"", result.code()));
        }
        text.push_str("}\n");
        text
    }
}

/// The lease files of one namespace in one directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LeaseCache {
    dir: PathBuf,
    namespace: String,
}

impl LeaseCache {
    /// The lease files of `namespace` (such as `review`) in `dir`. Nothing is created until the first write.
    pub fn new(dir: impl Into<PathBuf>, namespace: impl Into<String>) -> LeaseCache {
        LeaseCache { dir: dir.into(), namespace: namespace.into() }
    }

    /// The directory.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// The namespace.
    pub fn namespace(&self) -> &str {
        &self.namespace
    }

    /// The path of `key`'s lease file, whether or not it exists.
    pub fn path(&self, key: &str) -> PathBuf {
        self.dir.join(lease_file_name(&self.namespace, key))
    }

    /// `key`'s lease file. `None` when it is missing or unreadable, which counts as no file.
    pub fn load(&self, key: &str) -> Option<CacheEntry> {
        CacheEntry::from_json(&fs::read_to_string(self.path(key)).ok()?)
    }

    /// Writes `key`'s lease file atomically, creating the directory if needed.
    pub fn store(&self, key: &str, entry: &CacheEntry) -> io::Result<()> {
        write_atomic(&self.path(key), entry.to_json().as_bytes())
    }

    /// Deletes `key`'s lease file; `Ok(false)` when there was none.
    pub fn remove(&self, key: &str) -> io::Result<bool> {
        match fs::remove_file(self.path(key)) {
            Ok(()) => Ok(true),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        }
    }
}

/// The last time the check passed here, kept in `last-seen-<namespace>`. Setting the clock back past it (minus the
/// clock skew) makes the check fail with `clock_set_back`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LastSeen {
    path: PathBuf,
}

impl LastSeen {
    /// The record of `namespace` in `dir`.
    pub fn new(dir: impl AsRef<Path>, namespace: &str) -> LastSeen {
        LastSeen { path: dir.as_ref().join(last_seen_file_name(namespace)) }
    }

    /// The file's path.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// The recorded time; `None` when the file is missing or isn't a number.
    pub fn get(&self) -> Option<i64> {
        fs::read_to_string(&self.path).ok()?.trim().parse().ok()
    }

    /// Records `now` after a passing check: written only when there is no record, or when `now` is at least an hour
    /// after it. Never moves the record back. `Ok(true)` when the file was written.
    pub fn record(&self, now: i64) -> io::Result<bool> {
        if self.get().is_some_and(|seen| now < seen.saturating_add(LAST_SEEN_INTERVAL)) {
            return Ok(false);
        }
        write_atomic(&self.path, format!("{now}\n").as_bytes())?;
        Ok(true)
    }
}

/// Writes `bytes` to a temporary file next to `path`, then renames it over `path`, so a reader sees the old file or
/// the new one, never half of one. The file is readable by the user only where the OS supports it.
pub fn write_atomic(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let dir = path.parent().filter(|d| !d.as_os_str().is_empty()).unwrap_or(Path::new("."));
    fs::create_dir_all(dir)?;
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("file");
    let tmp = dir.join(format!(".{name}.{}.{stamp}.tmp", std::process::id()));
    let result = (|| {
        let mut file = create_private(&tmp)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

#[cfg(unix)]
fn create_private(path: &Path) -> io::Result<fs::File> {
    use std::os::unix::fs::OpenOptionsExt;
    fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(path)
}

#[cfg(not(unix))]
fn create_private(path: &Path) -> io::Result<fs::File> {
    fs::OpenOptions::new().write(true).create_new(true).open(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(crate) fn temp_dir(name: &str) -> PathBuf {
        let stamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        std::env::temp_dir().join(format!("pol-rust-{name}-{}-{stamp}", std::process::id()))
    }

    #[test]
    fn names_hash_the_trimmed_key() {
        let name = lease_file_name("review", " KURKIK-REVIEW-ABC\n");
        assert_eq!(name, lease_file_name("review", "KURKIK-REVIEW-ABC"));
        assert!(!name.contains("ABC"));
        assert_eq!(name.len(), "lease-review-".len() + 64 + ".json".len());
        assert_ne!(name, lease_file_name("cli", "KURKIK-REVIEW-ABC"));
        assert_eq!(last_seen_file_name("review"), "last-seen-review");
    }

    #[test]
    fn entries_round_trip_and_ignore_unknown_fields() {
        let e =
            CacheEntry { lease: Some("a.b.c".into()), renewal_attempted_at: 5, last_result: Some(LastResult::Issued) };
        assert_eq!(
            e.to_json(),
            "{\"format\":1,\"lease\":\"a.b.c\",\"renewal_attempted_at\":5,\"last_result\":\"issued\"}\n"
        );
        assert_eq!(CacheEntry::from_json(&e.to_json()), Some(e));
        let gone = CacheEntry { lease: None, renewal_attempted_at: 7, last_result: Some(LastResult::NoAccess) };
        assert_eq!(gone.to_json(), "{\"format\":1,\"renewal_attempted_at\":7,\"last_result\":\"no_access\"}\n");
        assert_eq!(
            CacheEntry::from_json(
                r#"{"format":1,"lease":"x.y.z","renewal_attempted_at":3,"last_result":"later","extra":[1]}"#
            ),
            Some(CacheEntry { lease: Some("x.y.z".into()), renewal_attempted_at: 3, last_result: None })
        );
        // Files written before `format` existed (Kurkik Review's first version).
        assert_eq!(
            CacheEntry::from_json(r#"{"lease":"x.y.z","renewal_attempted_at":3}"#),
            Some(CacheEntry { lease: Some("x.y.z".into()), renewal_attempted_at: 3, last_result: None })
        );
        assert_eq!(CacheEntry::from_json(r#"{"format":2,"lease":"x.y.z"}"#), None);
        assert_eq!(CacheEntry::from_json("{not json"), None);
        assert_eq!(CacheEntry::from_json("[]"), None);
    }

    #[test]
    fn last_result_codes() {
        for r in [LastResult::Issued, LastResult::NoAccess, LastResult::Rejected, LastResult::Unavailable] {
            assert_eq!(LastResult::from_code(r.code()), Some(r));
        }
        assert_eq!(LastResult::from_code("other"), None);
    }

    #[test]
    fn files_are_written_atomically_and_privately() {
        let dir = temp_dir("cache");
        let cache = LeaseCache::new(dir.join("nested"), "review");
        assert_eq!(cache.load("k"), None);
        let e = CacheEntry { lease: Some("a.b.c".into()), renewal_attempted_at: 1, last_result: None };
        cache.store("k", &e).unwrap();
        cache.store("k", &e).unwrap();
        assert_eq!(cache.load(" k "), Some(e));
        let names: Vec<String> =
            fs::read_dir(cache.dir()).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        assert_eq!(names, vec![lease_file_name("review", "k")]);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(cache.path("k")).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        assert!(cache.remove("k").unwrap());
        assert!(!cache.remove("k").unwrap());
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn last_seen_is_written_at_most_hourly_and_never_back() {
        let dir = temp_dir("seen");
        let seen = LastSeen::new(&dir, "review");
        assert_eq!(seen.get(), None);
        assert!(seen.record(1000).unwrap());
        assert_eq!(fs::read_to_string(seen.path()).unwrap(), "1000\n");
        assert!(!seen.record(1000 + LAST_SEEN_INTERVAL - 1).unwrap());
        assert!(!seen.record(10).unwrap());
        assert_eq!(seen.get(), Some(1000));
        assert!(seen.record(1000 + LAST_SEEN_INTERVAL).unwrap());
        assert_eq!(seen.get(), Some(1000 + LAST_SEEN_INTERVAL));
        fs::write(seen.path(), "garbage").unwrap();
        assert_eq!(seen.get(), None);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn the_cache_dir_prefers_the_override() {
        let env = |name: &str| match name {
            "APP_CACHE" => Some(PathBuf::from("/override")),
            "EMPTY" => Some(PathBuf::new()),
            "HOME" => Some(PathBuf::from("/home/u")),
            "LOCALAPPDATA" => Some(PathBuf::from("C:\\Users\\u\\AppData\\Local")),
            _ => None,
        };
        assert_eq!(default_cache_dir_with(Some("APP_CACHE"), "app", &env), Some(PathBuf::from("/override")));
        let state = default_cache_dir_with(Some("EMPTY"), "app", &env).unwrap();
        assert!(state.ends_with("app"));
        if cfg!(target_os = "macos") {
            assert_eq!(state, PathBuf::from("/home/u/Library/Application Support/app"));
        } else if !cfg!(windows) {
            assert_eq!(state, PathBuf::from("/home/u/.local/state/app"));
        }
        assert_eq!(default_cache_dir_with(None, "app", &|_| None), None);
    }
}
