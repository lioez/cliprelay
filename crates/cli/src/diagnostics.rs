use serde_json::{json, Value};
use std::{collections::HashSet, io::Read, path::Path, time::Duration};

fn endpoint(server: &str) -> Option<url::Url> {
    let mut url = url::Url::parse(server).ok()?;
    if url.scheme() != "wss" || !url.username().is_empty() || url.password().is_some() {
        return None;
    }
    url.set_scheme("https").ok()?;
    url.set_path("/v2/diagnostics");
    url.set_query(None);
    url.set_fragment(None);
    Some(url)
}

fn local_events(dir: &Path) -> Vec<Value> {
    let mut rows = cliprelay_diagnostics::read(dir, "faults.jsonl", "faults.previous.jsonl", 2048);
    rows.extend(cliprelay_diagnostics::read(
        dir,
        "menubar.jsonl",
        "menubar.previous.jsonl",
        2048,
    ));
    rows.sort_by_key(|row| row["time_ms"].as_u64().unwrap_or_default());
    rows
}

pub fn local() -> Value {
    let rows = cliprelay_diagnostics::directory("cliprelay").map_or_else(Vec::new, |dir| {
        local_events(&dir).into_iter().rev().take(100).collect()
    });
    json!({"events":rows})
}

pub fn remote() -> Result<Value, String> {
    let server = std::env::var("CLIPRELAY_SERVER").map_err(|_| "No relay configured")?;
    let token = std::env::var("CLIPRELAY_TOKEN").map_err(|_| "No room configured")?;
    let url = endpoint(&server).ok_or("Room diagnostics require a secure relay URL")?;
    let response = http()
        .get(url.as_str())
        .set("Authorization", &format!("Bearer {token}"))
        .call()
        .map_err(|error| match error {
            ureq::Error::Status(401, _) => "Connect to the current room and retry".to_owned(),
            ureq::Error::Status(404, _) => {
                "The relay needs a version that supports diagnostics".to_owned()
            }
            _ => "Could not load room diagnostics".to_owned(),
        })?;
    serde_json::from_reader(response.into_reader().take(128 * 1024))
        .map_err(|_| "Invalid diagnostics response".to_owned())
}

fn http() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(0)
        .timeout(Duration::from_secs(8))
        .build()
}

pub async fn upload_loop(server: String, token: String) {
    let Some(url) = endpoint(&server) else { return };
    let Some(dir) = cliprelay_diagnostics::directory("cliprelay") else {
        return;
    };
    let mut sent = HashSet::new();
    loop {
        let target = url.clone();
        let token = token.clone();
        let dir = dir.clone();
        let result = tokio::task::spawn_blocking(move || {
            let existing: Vec<_> = local_events(&dir)
                .iter()
                .filter_map(|row| {
                    let mut outbound = cliprelay_diagnostics::project_remote(row)?;
                    let component = outbound.as_object_mut()?.remove("source")?;
                    outbound["component"] = component;
                    Some(outbound)
                })
                .collect();
            let eligible: HashSet<_> = existing.iter().map(Value::to_string).collect();
            sent.retain(|event| eligible.contains(event));
            let batch: Vec<_> = existing
                .into_iter()
                .filter(|row| !sent.contains(&row.to_string()))
                .take(32)
                .collect();
            if !batch.is_empty()
                && http()
                    .post(target.as_str())
                    .set("Authorization", &format!("Bearer {token}"))
                    .send_json(json!({"events": batch}))
                    .is_ok()
            {
                sent.extend(batch.iter().map(Value::to_string));
            }
            sent
        })
        .await;
        match result {
            Ok(value) => sent = value,
            Err(_) => return,
        }
        tokio::time::sleep(Duration::from_secs(30)).await;
    }
}
