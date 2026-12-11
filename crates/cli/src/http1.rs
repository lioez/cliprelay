//! Minimal HTTP/1.1 plumbing: just enough to parse a single request and format
//! a single response. No external HTTP stack, no keep-alive, no chunked bodies.

use std::fmt;

/// Cap on request/response head bytes we are willing to buffer.
pub const MAX_HEAD_BYTES: usize = 16 * 1024;
/// Cap on a request body (PATCH /config is tiny).
pub const MAX_BODY_BYTES: usize = 256 * 1024;

/// The one error type this module needs.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HttpError(pub String);

impl fmt::Display for HttpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for HttpError {}

impl From<HttpError> for std::io::Error {
    fn from(e: HttpError) -> Self {
        std::io::Error::new(std::io::ErrorKind::InvalidData, e.0)
    }
}

/// Position of the CRLFCRLF that ends the header block.
pub fn find_headers_end(buf: &[u8]) -> Option<usize> {
    if buf.len() < 4 {
        return None;
    }
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn hex_value(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

fn percent_decode(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_value(bytes[i + 1]), hex_value(bytes[i + 2])) {
                out.push(hi * 16 + lo);
                i += 3;
                continue;
            }
        }
        if bytes[i] == b'+' {
            out.push(b' ');
        } else {
            out.push(bytes[i]);
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn parse_query(query: &str) -> Vec<(String, String)> {
    query
        .split('&')
        .filter(|pair| !pair.is_empty())
        .map(|pair| match pair.split_once('=') {
            Some((k, v)) => (percent_decode(k), percent_decode(v)),
            None => (percent_decode(pair), String::new()),
        })
        .collect()
}

/// Request line + headers, before the body is read.
#[derive(Debug, Clone)]
pub struct Head {
    pub method: String,
    pub path: String,
    pub query: Vec<(String, String)>,
    pub headers: Vec<(String, String)>,
    pub content_length: Option<usize>,
    pub body_offset: usize,
}

/// Parse the request line and headers out of a buffer that contains them.
pub fn parse_head(buf: &[u8]) -> Result<Head, HttpError> {
    let end = find_headers_end(buf).ok_or_else(|| HttpError("incomplete headers".into()))?;
    let text = std::str::from_utf8(&buf[..end]).map_err(|_| HttpError("non-utf8 head".into()))?;
    let mut lines = text.split("\r\n");
    let request_line = lines
        .next()
        .ok_or_else(|| HttpError("empty request".into()))?;
    let mut parts = request_line.split(' ');
    let method = parts.next().unwrap_or_default().to_ascii_uppercase();
    let target = parts.next().unwrap_or_default();
    if method.is_empty() || target.is_empty() {
        return Err(HttpError("malformed request line".into()));
    }
    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), parse_query(q)),
        None => (target.to_string(), Vec::new()),
    };
    let mut headers = Vec::new();
    for line in lines {
        if line.is_empty() {
            continue;
        }
        if let Some((name, value)) = line.split_once(':') {
            headers.push((name.trim().to_string(), value.trim().to_string()));
        }
    }
    let content_length =
        header_of(&headers, "content-length").and_then(|v| v.parse::<usize>().ok());
    Ok(Head {
        method,
        path,
        query,
        headers,
        content_length,
        body_offset: end + 4,
    })
}

fn header_of<'a>(headers: &'a [(String, String)], name: &str) -> Option<&'a str> {
    headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.as_str())
}

/// A fully read request.
#[derive(Debug, Clone)]
pub struct Request {
    pub method: String,
    pub path: String,
    pub query: Vec<(String, String)>,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Request {
    pub fn from_head(head: Head, body: Vec<u8>) -> Self {
        Self {
            method: head.method,
            path: head.path,
            query: head.query,
            headers: head.headers,
            body,
        }
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        header_of(&self.headers, name)
    }

    /// Value of the bearer token, if the header is present and well formed.
    pub fn bearer_token(&self) -> Option<&str> {
        let raw = self.header("authorization")?.trim();
        let (scheme, rest) = raw.split_once(' ')?;
        if !scheme.eq_ignore_ascii_case("bearer") {
            return None;
        }
        let token = rest.trim();
        if token.is_empty() {
            None
        } else {
            Some(token)
        }
    }

    pub fn query_usize(&self, name: &str) -> Option<usize> {
        self.query
            .iter()
            .find(|(k, _)| k == name)
            .and_then(|(_, v)| v.parse().ok())
    }

    pub fn json(&self) -> Result<serde_json::Value, HttpError> {
        if self.body.is_empty() {
            return Err(HttpError("empty body".into()));
        }
        serde_json::from_slice(&self.body).map_err(|e| HttpError(format!("invalid json: {e}")))
    }
}

pub fn reason_phrase(status: u16) -> &'static str {
    match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Payload Too Large",
        500 => "Internal Server Error",
        _ => "Unknown",
    }
}

/// One complete HTTP/1.1 response, connection will be closed afterwards.
pub fn response(status: u16, body: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 160);
    out.extend_from_slice(format!("HTTP/1.1 {status} {}\r\n", reason_phrase(status)).as_bytes());
    out.extend_from_slice(b"content-type: application/json\r\n");
    out.extend_from_slice(format!("content-length: {}\r\n", body.len()).as_bytes());
    out.extend_from_slice(b"cache-control: no-store\r\nconnection: close\r\n\r\n");
    out.extend_from_slice(body.as_bytes());
    out
}

/// Serialize a client request for the local control socket.
pub fn client_request(
    method: &str,
    path: &str,
    port: u16,
    token: &str,
    body: Option<&str>,
) -> Vec<u8> {
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nhost: 127.0.0.1:{port}\r\naccept: application/json\r\nconnection: close\r\nauthorization: Bearer {token}\r\n"
    );
    if let Some(body) = body {
        req.push_str("content-type: application/json\r\n");
        req.push_str(&format!("content-length: {}\r\n", body.len()));
    }
    req.push_str("\r\n");
    if let Some(body) = body {
        req.push_str(body);
    }
    req.into_bytes()
}

/// Status code and body of a response read until EOF.
pub fn parse_response(raw: &[u8]) -> Result<(u16, Vec<u8>), HttpError> {
    let end = find_headers_end(raw).ok_or_else(|| HttpError("incomplete response".into()))?;
    let text = std::str::from_utf8(&raw[..end]).map_err(|_| HttpError("non-utf8 head".into()))?;
    let status_line = text.split("\r\n").next().unwrap_or_default();
    let mut parts = status_line.split(' ');
    let version = parts.next().unwrap_or_default();
    if !version.starts_with("HTTP/") {
        return Err(HttpError(format!("not an HTTP response: {status_line}")));
    }
    let status = parts
        .next()
        .and_then(|code| code.parse::<u16>().ok())
        .ok_or_else(|| HttpError("missing status code".into()))?;
    Ok((status, raw[end + 4..].to_vec()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_head_and_query() {
        let raw = b"GET /history?limit=7 HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer abc\r\n\r\n";
        let head = parse_head(raw).expect("head");
        assert_eq!(head.method, "GET");
        assert_eq!(head.path, "/history");
        assert_eq!(head.query, vec![("limit".to_string(), "7".to_string())]);
        assert_eq!(head.body_offset, raw.len());
    }

    #[test]
    fn bearer_token_requires_the_scheme() {
        let raw = b"GET /state HTTP/1.1\r\nAuthorization: basic abc\r\n\r\n";
        let head = parse_head(raw).unwrap();
        let req = Request::from_head(head, Vec::new());
        assert_eq!(req.bearer_token(), None);
    }

    #[test]
    fn response_roundtrip() {
        let raw = response(401, "{\"error\":\"unauthorized\"}");
        let (status, body) = parse_response(&raw).unwrap();
        assert_eq!(status, 401);
        assert_eq!(body, b"{\"error\":\"unauthorized\"}");
    }
}
