//! Embedded static web app served at `GET /t` (M2-B).
//!
//! Zero external CDN, zero Node runtime dependency, single-binary deployment.

use std::sync::Arc;

use axum::{
    extract::{Path, State},
    http::{header, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Router,
};

use super::{temp::TempMode, App};

include!(concat!(env!("OUT_DIR"), "/temp_web_assets.rs"));

const CSP_HEADER: &str = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self' ws: wss:; base-uri 'none'; frame-ancestors 'none'; form-action 'none'";

pub fn router() -> Router<Arc<App>> {
    Router::new()
        .route("/t", get(index_handler))
        .route("/t/", get(index_handler))
        .route("/t/assets/{*file}", get(asset_handler))
}

fn security_headers(resp: &mut Response, cache_control: &'static str) {
    let headers = resp.headers_mut();
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(CSP_HEADER),
    );
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static(cache_control),
    );
}

async fn index_handler(State(app): State<Arc<App>>) -> Response {
    if app.temp.config.mode == TempMode::Off {
        let mut resp = (
            StatusCode::SERVICE_UNAVAILABLE,
            [(header::CONTENT_TYPE, "text/plain; charset=utf-8")],
            "当前中转未开启临时互传服务（CLIPRELAY_TEMP_MODE=off）。",
        )
            .into_response();
        security_headers(&mut resp, "no-store");
        return resp;
    }
    let Some((mime, bytes)) = lookup("index.html") else {
        let mut resp = (
            StatusCode::SERVICE_UNAVAILABLE,
            [(header::CONTENT_TYPE, "text/plain; charset=utf-8")],
            "临时互传网页产物尚未内嵌构建（web/temp/dist 缺失）。",
        )
            .into_response();
        security_headers(&mut resp, "no-store");
        return resp;
    };
    let mut resp = (StatusCode::OK, [(header::CONTENT_TYPE, mime)], bytes).into_response();
    security_headers(&mut resp, "no-store");
    resp
}

async fn asset_handler(State(app): State<Arc<App>>, Path(file): Path<String>) -> Response {
    if app.temp.config.mode == TempMode::Off {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if file.contains("..") || file.starts_with('/') {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let key = format!("assets/{file}");
    let Some((mime, bytes)) = lookup(&key) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let mut resp = (StatusCode::OK, [(header::CONTENT_TYPE, mime)], bytes).into_response();
    security_headers(&mut resp, "public, max-age=31536000, immutable");
    resp
}
