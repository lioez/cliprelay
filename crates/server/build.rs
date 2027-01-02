use std::{
    env, fs,
    path::{Path, PathBuf},
};

fn collect_files(dir: &Path, base: &Path, out: &mut Vec<(String, PathBuf)>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<_> = entries.filter_map(Result::ok).collect();
    entries.sort_by_key(|e| e.path());
    for entry in entries {
        let path = entry.path();
        if path.is_dir() {
            collect_files(&path, base, out);
        } else if path.is_file() {
            if let Ok(rel) = path.strip_prefix(base) {
                let web_path = rel.to_string_lossy().replace('\\', "/");
                out.push((web_path, path));
            }
        }
    }
}

fn mime_for(rel: &str) -> &'static str {
    if rel.ends_with(".html") {
        "text/html; charset=utf-8"
    } else if rel.ends_with(".js") {
        "text/javascript; charset=utf-8"
    } else if rel.ends_with(".css") {
        "text/css; charset=utf-8"
    } else if rel.ends_with(".svg") {
        "image/svg+xml"
    } else if rel.ends_with(".png") {
        "image/png"
    } else if rel.ends_with(".json") {
        "application/json; charset=utf-8"
    } else {
        "application/octet-stream"
    }
}

fn main() {
    let manifest = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let dist = manifest.join("../../web/temp/dist");
    println!("cargo:rerun-if-changed={}", dist.display());

    let mut files = Vec::new();
    if dist.is_dir() {
        collect_files(&dist, &dist, &mut files);
    }
    if !files.iter().any(|(rel, _)| rel == "index.html") {
        println!(
            "cargo:warning=web/temp/dist/index.html not found; /t will return 503 until built via `cd web/temp && npm run build`"
        );
    }
    for (_, path) in &files {
        println!("cargo:rerun-if-changed={}", path.display());
    }

    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    let dest = out_dir.join("temp_web_assets.rs");
    let mut code = String::from(
        "pub fn lookup(rel: &str) -> Option<(&'static str, &'static [u8])> {\n    match rel {\n",
    );
    for (rel, full) in &files {
        let abs = full.canonicalize().unwrap_or_else(|_| full.clone());
        let mime = mime_for(rel);
        code.push_str(&format!(
            "        {rel:?} => Some(({mime:?}, include_bytes!({:?}))),\n",
            abs.to_string_lossy()
        ));
    }
    code.push_str("        _ => None,\n    }\n}\n");
    fs::write(dest, code).expect("failed to write temp_web_assets.rs");
}
