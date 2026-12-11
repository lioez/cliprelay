//! ~/.config/cliprelay/env — plain KEY=VALUE lines, read once at agent startup.

use std::{
    fs, io,
    io::Write as _,
    path::{Path, PathBuf},
};

use crate::control;

pub fn env_path() -> PathBuf {
    control::home_dir()
        .join(".config")
        .join("cliprelay")
        .join("env")
}

/// Fill in variables that are not already set. Called before clap parses, so
/// the config file can supply CLIPRELAY_DEVICE and friends.
pub fn load_into_env() {
    let Ok(pairs) = read_pairs(&env_path()) else {
        return;
    };
    for (key, value) in pairs {
        if std::env::var_os(&key).is_none() {
            std::env::set_var(key, value);
        }
    }
}

pub fn read_pairs(path: &Path) -> io::Result<Vec<(String, String)>> {
    let mut pairs = Vec::new();
    let text = match fs::read_to_string(path) {
        Ok(text) => text,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(pairs),
        Err(e) => return Err(e),
    };
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some((key, value)) = line.split_once('=') {
            let key = key.trim();
            if key.is_empty() {
                continue;
            }
            pairs.push((key.to_string(), unquote(value.trim())));
        }
    }
    Ok(pairs)
}

fn unquote(value: &str) -> String {
    let bytes = value.as_bytes();
    if bytes.len() >= 2 {
        let first = bytes[0];
        let last = bytes[bytes.len() - 1];
        if (first == b'"' && last == b'"') || (first == b'\'' && last == b'\'') {
            return value[1..value.len() - 1].to_string();
        }
    }
    value.to_string()
}

/// Rewrite only the given keys; every other line (comments included) is kept.
/// Returns the path that was written.
pub fn lock_updates(path: &Path) -> io::Result<fs::File> {
    let dir = path.parent().ok_or(io::ErrorKind::InvalidInput)?;
    fs::create_dir_all(dir)?;
    control::set_mode(dir, 0o700)?;
    let file = fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(path.with_extension("lock"))?;
    fs2::FileExt::lock_exclusive(&file)?;
    Ok(file)
}

pub fn set_pairs(path: &Path, updates: &[(String, String)]) -> io::Result<PathBuf> {
    let existing = match fs::read_to_string(path) {
        Ok(text) => text,
        Err(e) if e.kind() == io::ErrorKind::NotFound => String::new(),
        Err(e) => return Err(e),
    };
    let mut lines: Vec<String> = existing.lines().map(str::to_string).collect();
    let mut applied: Vec<&str> = Vec::new();

    for line in &mut lines {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let Some((key, _)) = trimmed.split_once('=') else {
            continue;
        };
        let key = key.trim();
        if let Some((update_key, update_value)) = updates.iter().find(|(k, _)| k == key) {
            *line = format!("{update_key}={update_value}");
            applied.push(update_key.as_str());
        }
    }
    for (key, value) in updates {
        if !applied.contains(&key.as_str()) {
            lines.push(format!("{key}={value}"));
        }
    }

    let dir = path.parent().unwrap_or_else(|| Path::new("."));
    fs::create_dir_all(dir)?;
    control::set_mode(dir, 0o700)?;
    let tmp = path.with_extension(cliprelay_protocol::random_id());
    let mut body = lines.join("\n");
    body.push('\n');
    {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        control::set_mode(&tmp, 0o600)?;
        file.write_all(body.as_bytes())?;
        file.flush()?;
    }
    fs::rename(&tmp, path)?;
    control::set_mode(path, 0o600)?;
    Ok(path.to_path_buf())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "cliprelay-env-{tag}-{}-{nanos}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).expect("temp dir");
        dir
    }

    #[test]
    fn config_set_preserves_other_keys_and_mode() {
        let dir = temp_dir("set");
        let path = dir.join("env");
        fs::write(
            &path,
            b"# cliprelay\nCLIPRELAY_TOKEN=abc\nCLIPRELAY_SERVER=wss://x/ws\nCLIPRELAY_DEVICE=old\nRUST_LOG=cliprelay=debug\n",
        )
        .expect("seed");

        set_pairs(
            &path,
            &[
                ("CLIPRELAY_DEVICE".to_string(), "new".to_string()),
                ("CLIPRELAY_IMAGES".to_string(), "off".to_string()),
                ("CLIPRELAY_MAX_BYTES".to_string(), "1048576".to_string()),
            ],
        )
        .expect("set");

        let raw = fs::read_to_string(&path).expect("read");
        assert!(raw.contains("# cliprelay"));
        assert!(raw.contains("CLIPRELAY_TOKEN=abc"));
        assert!(raw.contains("CLIPRELAY_SERVER=wss://x/ws"));
        assert!(raw.contains("CLIPRELAY_DEVICE=new"));
        assert!(!raw.contains("CLIPRELAY_DEVICE=old"));
        assert!(raw.contains("RUST_LOG=cliprelay=debug"));
        assert!(raw.contains("CLIPRELAY_IMAGES=off"));
        assert!(raw.contains("CLIPRELAY_MAX_BYTES=1048576"));

        let pairs = read_pairs(&path).expect("pairs");
        assert!(pairs.contains(&("CLIPRELAY_DEVICE".to_string(), "new".to_string())));
        assert!(pairs.contains(&("CLIPRELAY_IMAGES".to_string(), "off".to_string())));
        assert_eq!(pairs.len(), 6);

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&path).expect("meta").permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }
        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn config_set_creates_a_missing_file() {
        let dir = temp_dir("create");
        let path = dir.join("nested").join("env");
        set_pairs(
            &path,
            &[("CLIPRELAY_DEVICE".to_string(), "mac".to_string())],
        )
        .expect("set");
        assert_eq!(
            read_pairs(&path).expect("pairs"),
            vec![("CLIPRELAY_DEVICE".to_string(), "mac".to_string())]
        );
        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn reader_ignores_comments_and_unquotes() {
        let dir = temp_dir("parse");
        let path = dir.join("env");
        fs::write(&path, b"# c\nA=1\n\nB=\"two words\"\nbroken\n").expect("seed");
        assert_eq!(
            read_pairs(&path).expect("pairs"),
            vec![
                ("A".to_string(), "1".to_string()),
                ("B".to_string(), "two words".to_string()),
            ]
        );
        fs::remove_dir_all(&dir).ok();
    }
}
