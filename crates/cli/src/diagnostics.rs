use serde_json::{json, Value};
use std::{collections::HashSet, io::Read, path::Path, time::Duration};

pub fn describe(mut response: Value, remote: bool) -> Value {
    let catalog: Value =
        serde_json::from_str(include_str!("../../diagnostics/assets/faults-zh.json"))
            .expect("embedded fault catalog");
    let local_name = std::env::var("CLIPRELAY_DEVICE").unwrap_or_else(|_| "本机".into());
    if let Some(events) = response["events"].as_array_mut() {
        for row in events {
            if !row.is_object() {
                continue;
            }
            let platform = match row["source"].as_str().or_else(|| row["component"].as_str()) {
                Some("server") => "中转服务器",
                Some("android") => "Android",
                Some("macos_menubar") => "Mac 菜单栏",
                Some("desktop") => "电脑",
                _ if !remote => "电脑",
                _ => "未知设备",
            };
            let name = if remote {
                row["device"].as_str().unwrap_or_default()
            } else {
                &local_name
            };
            row["device_label"] = json!(if name.trim().is_empty() {
                platform.to_string()
            } else {
                format!("{name} · {platform}")
            });
            let help = row["http_status"]
                .as_u64()
                .and_then(|status| catalog.get(format!("http_{status}")))
                .or_else(|| catalog.get(row["fault"].as_str()?))
                .unwrap_or(&catalog["unknown"]);
            row["summary"] = help[0].clone();
            row["advice"] = help[1].clone();
        }
    }
    response
}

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

pub fn route(server: &str, token: &str) -> Option<String> {
    endpoint(server)?;
    if token.is_empty() {
        return None;
    }
    Some(cliprelay_protocol::room_id(&format!(
        "diagnostics\0{server}\0{token}"
    )))
}

// The menu app never reads credentials. Only the running agent publishes this tag.
pub fn publish_menu_route(server: &str, token: &str) {
    let Some(dir) = cliprelay_diagnostics::directory("cliprelay") else {
        return;
    };
    let path = dir.join("menu-route");
    let _ = std::fs::remove_file(&path);
    if let Some(tag) = route(server, token) {
        let mut builder = std::fs::DirBuilder::new();
        builder.recursive(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::DirBuilderExt;
            builder.mode(0o700);
        }
        if builder.create(&dir).is_ok() {
            let _ = std::fs::write(path, tag);
        }
    }
}

fn local_events(dir: &Path, target: Option<&str>) -> Vec<Value> {
    let mut rows = cliprelay_diagnostics::read(dir, "faults.jsonl", "faults.previous.jsonl", 2048);
    rows.extend(cliprelay_diagnostics::read(
        dir,
        "menubar.jsonl",
        "menubar.previous.jsonl",
        2048,
    ));
    rows.retain_mut(|row| {
        let Some(fields) = row.as_object_mut() else {
            return false;
        };
        let tag = fields.remove("_route");
        target.is_none() || tag.as_ref().and_then(Value::as_str) == target
    });
    rows.sort_by_key(|row| row["time_ms"].as_u64().unwrap_or_default());
    rows
}

pub fn local() -> Value {
    let rows = cliprelay_diagnostics::directory("cliprelay").map_or_else(Vec::new, |dir| {
        local_events(&dir, None)
            .into_iter()
            .rev()
            .take(100)
            .collect()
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
    let Some(tag) = route(&server, &token) else {
        return;
    };
    let mut sent = HashSet::new();
    loop {
        let target = url.clone();
        let tag = tag.clone();
        let token = token.clone();
        let dir = dir.clone();
        let result = tokio::task::spawn_blocking(move || {
            let existing: Vec<_> = local_events(&dir, Some(&tag))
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn room_guidance_is_local_and_has_a_fallback() {
        let result = describe(
            json!({"events":[
                {"source":"android","device":"Phone","fault":"relay_connect_failed","summary":"fake"},
                {"source":"desktop","fault":"future"},
                {"source":"android","fault":"room_request_failed","http_status":401}
            ]}),
            true,
        );
        assert_eq!(result["events"][0]["device_label"], "Phone · Android");
        assert_eq!(result["events"][0]["summary"], "中转连接失败或中断");
        assert_eq!(result["events"][1]["summary"], "未识别的故障");
        assert_eq!(result["events"][2]["summary"], "房间身份验证失败");
    }

    #[test]
    fn local_history_is_private_across_repairing() {
        let dir = std::env::temp_dir().join(cliprelay_protocol::random_id());
        std::fs::create_dir(&dir).unwrap();
        let server = "wss://one.example/ws";
        let tag = route(server, "one").unwrap();
        for file in ["menubar.jsonl", "faults.previous.jsonl"] {
            std::fs::write(
                dir.join(file),
                format!("{}\n{{}}\n", json!({"_route":tag,"fault":"relay_closed"})),
            )
            .unwrap();
        }
        assert_eq!(local_events(&dir, None).len(), 4);
        assert_eq!(local_events(&dir, Some(&tag)).len(), 2);
        assert!(!json!(local_events(&dir, None))
            .to_string()
            .contains("_route"));
        for other in [route(server, "two"), route("wss://two.example/ws", "one")] {
            assert!(local_events(&dir, Some(&other.unwrap())).is_empty());
        }
        std::fs::remove_dir_all(dir).unwrap();
    }
}
