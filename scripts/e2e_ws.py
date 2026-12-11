#!/usr/bin/env python3
"""End-to-end smoke test for the relay, without touching a real clipboard.

Starts nothing: run the server yourself, then:

    python3 scripts/e2e_ws.py --url ws://127.0.0.1:8080/ws --token dev-token-0123456789

Checks:
  1. a second device joins the same room,
  2. a push from device A reaches device B with a server-assigned seq,
  3. a late joiner gets the last blob in its welcome frame,
  4. a different token lands in a different room (no cross-talk),
  5. an oversized blob is rejected with an error frame and the room survives.
"""
import argparse
import asyncio
import base64
import json
import os
import sys

try:
    import websockets
except ImportError:
    sys.exit("pip install websockets")


def connect(url, headers):
    """websockets >= 14 renamed extra_headers -> additional_headers."""
    import inspect

    params = inspect.signature(websockets.connect).parameters
    key = "additional_headers" if "additional_headers" in params else "extra_headers"
    return websockets.connect(url, **{key: headers})


def frame(kind, **kw):
    body = {"v": 1, "type": kind, "id": os.urandom(8).hex(), "ts": 1765000000000}
    body.update(kw)
    return json.dumps(body)


def blob(size=32):
    return {"n": base64.b64encode(os.urandom(24)).decode(), "c": base64.b64encode(os.urandom(size)).decode()}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="ws://127.0.0.1:8080/ws")
    ap.add_argument("--token", default="dev-token-0123456789")
    ap.add_argument("--oversize", action="store_true",
                    help="also push a frame just over the default blob limit (slow and ping-happy over a WAN link)")
    args = ap.parse_args()

    auth = {"Authorization": "Bearer " + args.token}
    ok = True

    async with connect(args.url + "?device=A", auth) as a, connect(args.url + "?device=B", auth) as b:
        wa = json.loads(await asyncio.wait_for(a.recv(), 3))
        wb = json.loads(await asyncio.wait_for(b.recv(), 3))
        print("welcome A:", wa["type"], "seq", wa.get("seq"))
        print("welcome B:", wb["type"], "seq", wb.get("seq"))

        sent = blob()
        await a.send(frame("push", blob=sent))
        got = json.loads(await asyncio.wait_for(b.recv(), 3))
        print("fan-out:", got["type"], "seq", got.get("seq"), "from", got.get("device"))
        ok &= got["blob"]["c"] == sent["c"] and got.get("seq") is not None
        ok &= got["type"] == "push" and got["device"] == "A"

        # echo suppression: A must not receive its own push
        try:
            await asyncio.wait_for(a.recv(), 0.5)
            print("FAIL: sender received its own push")
            ok = False
        except asyncio.TimeoutError:
            print("echo suppression: ok")

        # late joiner receives the latest blob in welcome
        async with connect(args.url + "?device=C", auth) as c:
            wc = json.loads(await asyncio.wait_for(c.recv(), 3))
            ok &= wc.get("blob", {}).get("c") == sent["c"]
            print("catch-up on connect:", "ok" if ok else "FAIL")

    # different token -> different room
    async with connect(args.url + "?device=D", {"Authorization": "Bearer " + args.token + "-other"}) as d:
        wd = json.loads(await asyncio.wait_for(d.recv(), 3))
        ok &= "blob" not in wd or wd.get("blob") is None
        print("room isolation:", "ok" if "blob" not in wd or wd.get("blob") is None else "FAIL")

    # oversized blob rejected, connection survives.
    # Skipped by default off-localhost: the reject only fires after the whole
    # oversized frame has crossed the link, which starves keepalive pings.
    if not args.oversize and "127.0.0.1" not in args.url and "localhost" not in args.url:
        print("oversize: skipped (pass --oversize to force over WAN)")
        print("\nRESULT:", "PASS" if ok else "FAIL")
        return 0 if ok else 1

    async with connect(args.url + "?device=E", auth) as e:
        await asyncio.wait_for(e.recv(), 3)
        await e.send(frame("push", blob=blob(size=6 * 1024 * 1024 + 3)))
        # Over a WAN link the reject has to wait for the whole oversized frame
        # to arrive first, so this is the slowest assertion in the script.
        err = json.loads(await asyncio.wait_for(e.recv(), 45))
        print("oversize:", err["type"], err.get("error"))
        ok &= err["type"] == "error"
        async with connect(args.url + "?device=observer", auth) as observer:
            await observer.recv()
            followup = blob()
            await e.send(frame("push", blob=followup))
            forwarded = json.loads(await asyncio.wait_for(observer.recv(), 3))
            ok &= forwarded.get("blob") == followup
            print("connection survives rejection:", forwarded.get("blob") == followup)

    print("\nRESULT:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
