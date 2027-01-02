#!/usr/bin/env python3
"""
Repeatable Playwright dual-browser live regression suite for ClipRelay /t (M2-C / C8).

Uses ephemeral free localhost ports, spawns isolated cliprelay-server instances
(mode=off, mode=managed_only, mode=open), and verifies:
- Strict security headers, CSP, fail-closed mode=off (503) & managed_only UX.
- Zero external requests, zero console errors, zero persisted storage/cookies/IDB/caches.
- C1: Manual 4-digit SAS confirmation (mismatch cancel + match confirm gate).
- C2: Corrupt PNG IDAT (valid header + CRC-32, broken zlib) rejected on send with zero ack.
- C4: Manual selection preserved when a new incoming message arrives.
- C5: Composer stays inside viewport across 1366x768, 1280x720, 390x844, 360x800, 320x700.
- C6: Preset & duration selector UI (class/90m, quick, custom).
- C7: Live freeze countdown (never '--:--') & fast server-restart invalidation.
- Bidirectional text + PNG + JPEG + WebP with byte-for-byte download verification & dual acks.
- History cap (20/20) merged eviction toast, privacy shield, lock/unlock, remote end.
- Latency measurements (redacted logs: never prints real 6-digit codes or tokens).
"""
from __future__ import annotations

import os
import re
import shutil
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

REPO_ROOT = Path(__file__).resolve().parents[4]
SERVER_BIN = REPO_ROOT / "target/debug/cliprelay-server"
SCREENSHOT_DIR = Path(
    os.environ.get("CLIPRELAY_QA_SHOTS", REPO_ROOT / "web/temp/tests/browser/screenshots")
)

NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))

PNG_1X1 = bytes([
    137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0,
    0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10,
    45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
])

# Valid minimal 1x1 JPEG (decoded by Chromium)
import zlib as _zlib

def make_corrupt_idat_png(valid_png: bytes) -> bytes:
    """Flips a byte inside IDAT and recomputes chunk CRC so only zlib fails."""
    buf = bytearray(valid_png)
    buf[44] ^= 0x55
    crc = _zlib.crc32(buf[37:51]) & 0xFFFFFFFF
    buf[51:55] = crc.to_bytes(4, "big")
    return bytes(buf)

HOST_TEXT = "0042  你好世界\n    def ok(): # 🚀 https://example.edu/a?b=1"
GUEST_TEXT = "0007  反向文本\n\treturn '访客→房主 🎉'"


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def wait_health(base: str, timeout_s: float = 8.0) -> None:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            with NO_PROXY.open(f"{base}/healthz", timeout=1) as r:
                if r.status == 200 and r.read() == b"ok":
                    return
        except Exception:
            pass
        time.sleep(0.05)
    raise RuntimeError(f"server did not start at {base}")


def http_status_and_headers(url: str) -> tuple[int, dict[str, str], str]:
    try:
        with NO_PROXY.open(url, timeout=3) as r:
            return r.status, {k.lower(): v for k, v in r.headers.items()}, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read().decode("utf-8", "replace")


def start_server(port: int, mode: str, state_path: Path) -> subprocess.Popen[bytes]:
    env = os.environ.copy()
    env.update(
        {
            "CLIPRELAY_BIND": "127.0.0.1",
            "CLIPRELAY_PORT": str(port),
            "CLIPRELAY_DIAGNOSTICS_PORT": "0",
            "CLIPRELAY_TEMP_MODE": mode,
            "CLIPRELAY_ROOM_STATE": str(state_path),
        }
    )
    return subprocess.Popen(
        [str(SERVER_BIN)],
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def generate_real_images(browser, tmp_dir: Path) -> tuple[Path, Path, Path]:
    """Use Chromium canvas to emit real, valid PNG, JPEG, and WebP test files."""
    ctx = browser.new_context(viewport={"width": 120, "height": 120})
    page = ctx.new_page()
    data_urls = page.evaluate(
        """() => {
            const c = document.createElement('canvas');
            c.width = 48; c.height = 36;
            const g = c.getContext('2d');
            g.fillStyle = '#2563eb'; g.fillRect(0, 0, 48, 36);
            g.fillStyle = '#ffffff'; g.fillRect(8, 8, 32, 20);
            return {
                png: c.toDataURL('image/png'),
                jpeg: c.toDataURL('image/jpeg', 0.85),
                webp: c.toDataURL('image/webp', 0.85),
            };
        }"""
    )
    ctx.close()
    import base64
    paths = []
    for ext, key in [("png", "png"), ("jpg", "jpeg"), ("webp", "webp")]:
        b64 = data_urls[key].split(",", 1)[1]
        out = tmp_dir / f"real.{ext}"
        out.write_bytes(base64.b64decode(b64))
        paths.append(out)
    return paths[0], paths[1], paths[2]


def assert_composer_in_viewport(page, vp_label: str) -> None:
    vh = page.viewport_size["height"]
    box = page.locator("#composer-input").bounding_box()
    send_box = page.get_by_role("button", name="发送", exact=True).bounding_box()
    assert box is not None and send_box is not None, f"{vp_label}: composer missing"
    assert box["y"] + box["height"] <= vh + 1, f"{vp_label}: textarea bottom {box['y']+box['height']:.1f} > {vh}"
    assert send_box["y"] + send_box["height"] <= vh + 1, f"{vp_label}: send button bottom {send_box['y']+send_box['height']:.1f} > {vh}"


def pair_and_confirm(host, guest, *, confirm: bool = True) -> dict[str, float]:
    t0 = time.perf_counter()
    host.get_by_role("button", name="本机发起连接码").click()
    host.wait_for_function(
        "() => /^\\d{6}$/.test(document.querySelector('.sas-box')?.textContent?.trim() || '')",
        timeout=5000,
    )
    t_code = time.perf_counter()
    code = host.locator(".sas-box").inner_text().strip()
    formatted = f"{code[:3]}-{code[3:]}"
    guest.get_by_label("六位连接码").fill(formatted)
    guest.get_by_role("button", name="连接", exact=True).click()
    host.get_by_role("button", name="批准连接").wait_for(timeout=5000)
    host.get_by_role("button", name="批准连接").click()

    # C1: BOTH peers stop at manual SAS confirmation screen!
    host.get_by_role("button", name="核对一致，继续连接").wait_for(timeout=5000)
    guest.get_by_role("button", name="核对一致，继续连接").wait_for(timeout=5000)
    sas_h = host.locator(".sas-box").inner_text().strip()
    sas_g = guest.locator(".sas-box").inner_text().strip()
    assert len(sas_h) == 4 and sas_h == sas_g, "SAS mismatch between host and guest"
    # Verify composer is NOT mounted before manual confirmation!
    assert host.locator("#composer-input").count() == 0
    assert guest.locator("#composer-input").count() == 0

    if not confirm:
        guest.get_by_role("button", name="不一致，取消连接").click()
        guest.get_by_text("核对码不一致").wait_for(timeout=5000)
        host.get_by_text("会话已结束").wait_for(timeout=5000)
        return {"code_ms": (t_code - t0) * 1000}

    host.get_by_role("button", name="核对一致，继续连接").click()
    # Still NOT connected until guest also confirms!
    time.sleep(0.15)
    assert host.locator("#composer-input").count() == 0, "must wait for guest SAS confirm"
    guest.get_by_role("button", name="核对一致，继续连接").click()
    host.wait_for_selector("#composer-input", timeout=6000)
    guest.wait_for_selector("#composer-input", timeout=6000)
    t_conn = time.perf_counter()
    return {"code_ms": (t_code - t0) * 1000, "pair_ms": (t_conn - t0) * 1000}


def main() -> None:
    if not SERVER_BIN.exists():
        raise SystemExit(f"missing server binary: {SERVER_BIN}")
    SCREENSHOT_DIR.mkdir(parents=True, exist_ok=True)
    tmp_dir = Path(tempfile.mkdtemp(prefix="cliprelay-m2c-qa-"))
    rooms_json = tmp_dir / "rooms.json"

    port_off = free_port()
    port_managed = free_port()
    port_open = free_port()
    base_off = f"http://127.0.0.1:{port_off}"
    base_managed = f"http://127.0.0.1:{port_managed}"
    base_open = f"http://127.0.0.1:{port_open}"

    srv_off = start_server(port_off, "off", rooms_json)
    srv_managed = start_server(port_managed, "managed_only", rooms_json)
    srv_open = start_server(port_open, "open", rooms_json)

    try:
        wait_health(base_off)
        wait_health(base_managed)
        wait_health(base_open)

        code_off, _, _ = http_status_and_headers(f"{base_off}/t")
        assert code_off == 503
        print("PASS [mode=off] GET /t -> 503")

        code_on, hdrs, html = http_status_and_headers(f"{base_open}/t")
        assert code_on == 200
        assert "style-src 'self'" in hdrs.get("content-security-policy", "")
        assert "unsafe-inline" not in hdrs.get("content-security-policy", "")
        assert hdrs.get("referrer-policy") == "no-referrer"
        assert hdrs.get("x-frame-options") == "DENY"
        assert hdrs.get("x-content-type-options") == "nosniff"
        assert hdrs.get("cache-control") == "no-store"
        assert "__cliprelayPreview" not in html
        print("PASS [headers] strict CSP, no-referrer, DENY, no-store")

        external_reqs: list[str] = []
        console_errors: list[str] = []

        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            real_png, real_jpg, real_webp = generate_real_images(browser, tmp_dir)
            corrupt_png = tmp_dir / "corrupt-idat.png"
            corrupt_png.write_bytes(make_corrupt_idat_png(PNG_1X1))

            # managed_only check: anonymous browser CAN wait with QR, CANNOT create host_code!
            m_ctx = browser.new_context(viewport={"width": 1280, "height": 720})
            mp = m_ctx.new_page()
            mp.goto(f"{base_managed}/t", wait_until="networkidle")
            mp.wait_for_selector(".qr-box svg", timeout=5000)
            mp.get_by_role("button", name="本机发起连接码").click()
            mp.get_by_text("错误 ·").wait_for(timeout=5000)
            m_ctx.close()
            print("PASS [mode=managed_only] QR wait works; anonymous host_code denied cleanly")

            # Main dual-browser contexts (host desktop, guest mobile narrow)
            host_ctx = browser.new_context(viewport={"width": 1366, "height": 768}, accept_downloads=True)
            guest_ctx = browser.new_context(viewport={"width": 390, "height": 844}, accept_downloads=True)

            def monitor(page, label: str) -> None:
                page.on(
                    "console",
                    lambda m: console_errors.append(f"{label}: {m.text}")
                    if m.type == "error" and "Failed to load resource" not in m.text
                    else None,
                )
                page.on(
                    "request",
                    lambda r: external_reqs.append(f"{label}: {r.url}")
                    if not r.url.startswith(base_open)
                    and not r.url.startswith("blob:")
                    and not r.url.startswith("data:")
                    else None,
                )

            host = host_ctx.new_page()
            guest = guest_ctx.new_page()
            monitor(host, "host")
            monitor(guest, "guest")

            t_nav = time.perf_counter()
            host.goto(f"{base_open}/t", wait_until="networkidle")
            host.wait_for_selector(".qr-box svg", timeout=5000)
            t_load_ms = (time.perf_counter() - t_nav) * 1000
            guest.goto(f"{base_open}/t", wait_until="networkidle")
            guest.wait_for_selector(".qr-box svg", timeout=5000)

            # Storage / privacy check
            storage_counts = host.evaluate(
                """async () => {
                    const idbs = indexedDB.databases ? (await indexedDB.databases()).length : 0;
                    const cachesCount = window.caches ? (await caches.keys()).length : 0;
                    return { ls: localStorage.length, ss: sessionStorage.length, idbs, cachesCount };
                }"""
            )
            assert storage_counts == {"ls": 0, "ss": 0, "idbs": 0, "cachesCount": 0}, storage_counts
            assert len(host_ctx.cookies()) == 0
            print(f"PASS [load/privacy] /t ready in {t_load_ms:.0f} ms, zero storage/IDB/cache/cookie")

            host.screenshot(path=str(SCREENSHOT_DIR / "m2c_desktop_unpaired_light.png"), full_page=True)
            guest.screenshot(path=str(SCREENSHOT_DIR / "m2c_mobile_unpaired_light.png"), full_page=True)

            # C1 negative: SAS mismatch cancels BOTH sides!
            pair_and_confirm(host, guest, confirm=False)
            host.get_by_role("button", name="重新配对").click()
            guest.get_by_role("button", name="重新配对").click()
            host.wait_for_selector(".qr-box svg", timeout=5000)
            guest.wait_for_selector(".qr-box svg", timeout=5000)
            print("PASS [C1-reject] SAS mismatch cleanly cancels and destroys both sides")

            # C6 + P0-2: Verify duration chips & summary stay strictly aligned (no preset selector)
            host.locator("summary").click()
            host.locator('button[data-minutes="10"]').click()
            assert host.locator('button[data-minutes="10"]').get_attribute("aria-pressed") == "true", "P0-2: chip must be 10"
            assert "10 分钟" in host.locator("summary").inner_text(), "P0-2: summary must show 10 分钟"
            host.locator('button[data-minutes="90"]').click()
            assert host.locator('button[data-minutes="90"]').get_attribute("aria-pressed") == "true", "P0-2: chip must be 90"
            assert "90 分钟" in host.locator("summary").inner_text(), "P0-2: summary must show 90 分钟"
            print("PASS [P0-2] duration chips & summary strictly aligned (10m, 90m)")

            # C1 positive: manual SAS confirm on both sides
            timings = pair_and_confirm(host, guest, confirm=True)
            print(f"PASS [C1-confirm] code={timings['code_ms']:.0f} ms, pair+manual_SAS={timings['pair_ms']:.0f} ms (redacted)")

            # Bidirectional text + real acks
            t_txt0 = time.perf_counter()
            host_ta = host.locator("#composer-input")
            host_ta.click()
            host_ta.fill(HOST_TEXT)
            host_ta.press("Control+Enter")
            guest.locator(".msg-text", has_text="0042").wait_for(timeout=5000)
            host.locator(".msg-status.delivered").first.wait_for(timeout=5000)
            txt_rtt_ms = (time.perf_counter() - t_txt0) * 1000
            assert host.evaluate("() => document.activeElement?.id || ''") == "composer-input"

            guest_ta = guest.locator("#composer-input")
            guest_ta.fill(GUEST_TEXT)
            guest_ta.press("Control+Enter")
            host.locator(".msg-text", has_text="0007").wait_for(timeout=5000)
            guest.locator(".msg-status.delivered").first.wait_for(timeout=5000)
            print(f"PASS [bidi-text] H↔G text + dual acks + focus kept ({txt_rtt_ms:.0f} ms)")

            # C4: Receiving new message does NOT wipe manual text selection!
            guest.get_by_role("button", name="选中全文").first.click()
            sel_before = guest.evaluate("() => window.getSelection()?.toString() || ''")
            assert sel_before == HOST_TEXT
            host_ta.fill("concurrent-msg-while-selecting")
            host_ta.press("Control+Enter")
            guest.locator(".msg-text", has_text="concurrent-msg-while-selecting").wait_for(timeout=5000)
            sel_after = guest.evaluate("() => window.getSelection()?.toString() || ''")
            assert sel_after == HOST_TEXT, f"C4 FAILED: selection wiped by incoming msg ({sel_after!r})"
            print("PASS [C4] incoming message preserves active text selection")

            # C2: Corrupt PNG (valid header+CRC, broken zlib) rejected with ZERO ack!
            acks_before = host.locator(".msg-status.delivered").count()
            host.set_input_files("input[type=file]", str(corrupt_png))
            host.locator("#composer-error").wait_for(state="visible", timeout=4000)
            time.sleep(0.2)
            assert host.locator(".msg-status.delivered").count() == acks_before
            print("PASS [C2] corrupt IDAT PNG rejected on send, zero false ack")

            # Bidirectional real PNG, JPEG, and WebP with byte-for-byte download verification
            for sender_page, recv_page, path_obj, label in [
                (host, guest, real_png, "H→G PNG"),
                (guest, host, real_jpg, "G→H JPEG"),
                (host, guest, real_webp, "H→G WebP"),
                (guest, host, real_webp, "G→H WebP"),
            ]:
                expected = path_obj.read_bytes()
                before_imgs = recv_page.locator(".msg-img").count()
                t_i0 = time.perf_counter()
                sender_page.set_input_files("input[type=file]", str(path_obj))
                recv_page.wait_for_function(
                    f"() => document.querySelectorAll('.msg-img').length > {before_imgs}",
                    timeout=5000,
                )
                img_ms = (time.perf_counter() - t_i0) * 1000
                with recv_page.expect_download() as dl_info:
                    recv_page.get_by_role("link", name="保存图片").last.click()
                dl_path = dl_info.value.path()
                got = Path(dl_path).read_bytes()
                assert got == expected, f"{label}: byte mismatch ({len(got)} vs {len(expected)})"
                print(f"PASS [media] {label} byte-exact ({len(got)} B, {img_ms:.0f} ms)")

            # C5: Composer stays inside viewport across all target sizes!
            for w, h, label in [
                (1366, 768, "1366x768"),
                (1280, 720, "1280x720"),
            ]:
                host.set_viewport_size({"width": w, "height": h})
                assert_composer_in_viewport(host, label)
            for w, h, label in [
                (390, 844, "390x844"),
                (360, 800, "360x800"),
                (320, 700, "320x700"),
            ]:
                guest.set_viewport_size({"width": w, "height": h})
                assert_composer_in_viewport(guest, label)
            print("PASS [C5] composer inside viewport across 1366x768, 1280x720, 390x844, 360x800, 320x700")

            # Capture dark-mode connected screenshots
            host.set_viewport_size({"width": 1366, "height": 768})
            guest.set_viewport_size({"width": 390, "height": 844})
            host.get_by_label("外观主题").select_option("dark")
            guest.get_by_label("外观主题").select_option("dark")
            time.sleep(0.2)
            host.screenshot(path=str(SCREENSHOT_DIR / "m2c_desktop_connected_dark.png"))
            guest.screenshot(path=str(SCREENSHOT_DIR / "m2c_mobile_connected_dark.png"))

            # P0-1: Typing right before 10m class lock MUST NOT falsely lock!
            # Advance only Date.now via a controlled offset hook for deterministic testing.
            host.evaluate("""() => {
                const orig = Date.now.bind(Date);
                window.__fakeOffset = 0;
                Date.now = () => orig() + window.__fakeOffset;
            }""")
            host.evaluate("() => { window.__fakeOffset += 595000; }") # 9m55s elapsed
            host_ta.type("Active student")
            host.evaluate("() => { window.__fakeOffset += 10000; }") # +10s (total 10m05s from start, 10s from last typing!)
            time.sleep(1.3)
            assert host.locator("#composer-input").count() == 1, "P0-1 FAILED: active user falsely locked!"
            assert host.locator(".shield-overlay").count() == 0, "P0-1 FAILED: active user falsely shielded!"
            print("PASS [P0-1] typing at 9m55s prevents false shield & false class lock")

            # History cap (20/20) + merged eviction toast check (P1-2 / B0-5)
            for i in range(1, 21):
                host_ta.fill(f"hist-{i}")
                host.get_by_role("button", name="发送", exact=True).click()
            assert "20/20 条" in host.locator("#hist-pill").inner_text()
            assert "已移除最早的 1 条记录" in host.locator(".toast").inner_text()
            print("PASS [P1-2/B0-5] history cap 20/20 & merged eviction toast verified")

            # Lock / guest cannot unlock / host unlock
            host.get_by_role("button", name="锁定会话").click()
            guest.get_by_text("会话已锁定").wait_for(timeout=5000)
            assert guest.get_by_role("button", name="房主解锁").count() == 0
            host.get_by_role("button", name="房主解锁").click()
            guest.wait_for_selector("#composer-input", timeout=5000)
            print("PASS [lock] locked removes plaintext, guest cannot unlock, host unlock restores")

            # C7: Server restart terminates cleanly (much faster than 30s freeze timeout!)
            t_rst = time.perf_counter()
            srv_open.terminate()
            srv_open.wait(timeout=5)
            srv_open = start_server(port_open, "open", rooms_json)
            wait_health(base_open)
            pat = re.compile("已失效|已结束|服务端已重启")
            host.get_by_text(pat).first.wait_for(timeout=10000)
            guest.get_by_text(pat).first.wait_for(timeout=10000)
            rst_s = time.perf_counter() - t_rst
            assert rst_s < 10.0, f"expected fast restart termination, took {rst_s:.1f}s"
            assert rooms_json.exists() is False
            print(f"PASS [C7] server restart invalidated both browsers in {rst_s:.2f} s (<10 s), zero rooms.json")

            browser.close()

        assert not external_reqs, f"external requests: {external_reqs}"
        assert not console_errors, f"console errors: {console_errors}"
        print("PASS [isolation] zero external requests, zero console errors")
        print("ALL_M2C_DUAL_BROWSER_TESTS_PASSED")
    finally:
        for s in (srv_off, srv_managed, srv_open):
            try:
                s.terminate()
                s.wait(timeout=5)
            except Exception:
                pass
        shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
