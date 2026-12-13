#!/usr/bin/env python3
"""Integration checks for managed rooms. Run after cargo build -p cliprelay-server."""
import asyncio
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import websockets

from e2e_ws import connect, frame, blob


def credential(room):
    member, secret = secrets.token_hex(16), secrets.token_hex(32)
    return member, secret, f"m2.{room}.{member}.{secret}"


class Relay:
    def __init__(self, state):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.port = sock.getsockname()[1]
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.diagnostics_port = sock.getsockname()[1]
        self.state = state
        self.process = None

    def start(self):
        self.process = subprocess.Popen(
            ["target/debug/cliprelay-server"],
            env=dict(os.environ, CLIPRELAY_BIND="127.0.0.1",
                     CLIPRELAY_PORT=str(self.port), CLIPRELAY_ROOM_STATE=str(self.state),
                     CLIPRELAY_DIAGNOSTICS_DIR=str(self.state.parent / "diagnostics"),
                     CLIPRELAY_DIAGNOSTICS_PORT=str(self.diagnostics_port)),
            stderr=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
        )
        for _ in range(100):
            if self.process.poll() is not None:
                raise RuntimeError("relay exited before becoming ready")
            try:
                with urlopen(f"http://127.0.0.1:{self.port}/healthz", timeout=.1) as response:
                    assert response.status == 200
                return
            except OSError:
                time.sleep(.03)
        raise RuntimeError("relay did not become ready")

    def stop(self):
        if self.process and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()

    def request(self, op, token=None, status=200, endpoint="rooms", **fields):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        request = Request(
            f"http://127.0.0.1:{self.port}/v2/{endpoint}",
            json.dumps(dict(op=op, **fields)).encode(), headers, method="POST",
        )
        try:
            with urlopen(request, timeout=2) as response:
                assert response.status == status, (op, status, response.status)
                return json.load(response)
        except HTTPError as error:
            assert error.code == status, (op, status, error.code)
            error.close()
            return None

    def diagnostics(self, token=None, events=None, expected=200, local=False):
        port = self.diagnostics_port if local else self.port
        path = "/diagnostics" if local else "/v2/diagnostics"
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        data = json.dumps({"events": events}).encode() if events is not None else None
        request = Request(f"http://127.0.0.1:{port}{path}", headers=headers, data=data)
        try:
            with urlopen(request, timeout=3) as response:
                assert response.status == expected
                return json.load(response) if expected == 200 else None
        except HTTPError as error:
            assert error.code == expected, error.code
            error.close()


    def websocket(self, token, path="/v2/ws"):
        return connect(f"ws://127.0.0.1:{self.port}{path}", {"Authorization": "Bearer " + token})


async def check(relay):
    room = secrets.token_hex(16)
    admin, admin_secret, admin_token = credential(room)
    member, secret, token = credential(room)
    other, other_secret, _ = credential(room)
    create = dict(room=room, member=admin, secret=admin_secret, name="test room", device="Mac")
    result = relay.request("create", **create)
    assert result["self"] == admin and result["members"][0]["admin"]
    assert relay.request("create", **create) == result
    invite = relay.request("invite", admin_token)["code"]
    join = dict(room=room, member=member, secret=secret, code=invite, device="Android")
    assert relay.request("join", **join)["self"] == member
    assert relay.request("join", **join)["self"] == member
    relay.request("join", status=409, **(join | {"member": other, "secret": other_secret}))
    relay.request("dissolve", token, status=403)
    relay.request("invite", token, status=403)
    relay.request("kick", token, status=403, member=admin)
    other_room = secrets.token_hex(16)
    outsider, outsider_secret, outsider_token = credential(other_room)
    relay.request("create", room=other_room, member=outsider, secret=outsider_secret,
                  name="separate room", device="outsider")
    transfer_id = secrets.token_hex(16)
    def transfer(op, auth, expected=200, **fields):
        return relay.request(op, auth, expected, "transfers", id=transfer_id, **fields)

    transfer("offer", admin_token, to=member, meta="sealed")
    transfer("put", admin_token, 403, index=0, data="premature")
    transfer("accept", admin_token, 403, route="relay")
    transfer("accept", outsider_token, 404, route="relay")
    assert transfer("list", outsider_token)["items"] == []
    transfer("cancel", token)
    transfer("put", admin_token, 404, index=0, data="declined")
    transfer("report", token, meta="encrypted-report")
    assert transfer("list", admin_token)["items"][0]["meta"] == "encrypted-report"
    transfer("cancel", admin_token, 403)
    transfer("cancel", token)
    report = {
        "component": "android", "level": "WARN", "fault": "clipboard_write_failed",
        "version": "0.2.2", "time_ms": int(time.time() * 1000), "http_status": 401,
        "device": "Fake", "_sender": "Fake", "message": "must-not-be-saved-secret-sentinel"
    }
    relay.diagnostics(expected=401)
    relay.diagnostics(token, [report], expected=204)
    relay.diagnostics(token, [report], expected=204)
    own = relay.diagnostics(admin_token)["events"]
    assert len(own) == 1 and own[0]["fault"] == "clipboard_write_failed"
    assert "must-not-be-saved" not in json.dumps(own)
    assert own[0]["device"] == "Android" and "_sender" not in own[0]
    assert "device" not in relay.diagnostics(local=True)["reported"][0]
    assert relay.diagnostics(outsider_token)["events"] == []
    assert relay.diagnostics(local=True)["reported"][0]["source"] == "android"
    relay.diagnostics(admin_token, [report | {"component": "desktop"}], expected=204)
    assert {row["source"] for row in relay.diagnostics(token)["events"]} == {"android", "desktop"}
    assert relay.diagnostics(token)["events"][0]["device"] == "Mac"
    async with relay.websocket(admin_token) as mac, relay.websocket(token) as phone:
        await mac.recv()
        await phone.recv()
        assert all(m["online"] for m in relay.request("info", admin_token)["members"])
        await phone.send("invalid test frame")
        assert json.loads(await asyncio.wait_for(phone.recv(), 3))["type"] == "error"
        server_event = relay.diagnostics(admin_token)["events"][0]
        assert server_event["source"] == "server" and server_event["fault"] == "invalid_clipboard_frame"
        assert relay.diagnostics(outsider_token)["events"] == []
        sent = blob()
        await phone.send(frame("push", blob=sent))
        assert json.loads(await asyncio.wait_for(mac.recv(), 3))["blob"] == sent
        relay.request("kick", admin_token, member=member)
        try:
            await asyncio.wait_for(phone.recv(), 3)
        except websockets.exceptions.ConnectionClosed as error:
            assert error.code == 4003
        else:
            raise AssertionError("revoked connection still active")
        relay.request("info", token, status=401)
        relay.diagnostics(token, expected=401)
        async with relay.websocket("legacy-room-test-0123456789", path="/ws") as legacy:
            assert json.loads(await legacy.recv())["type"] == "welcome"

    relay.stop()
    relay.start()
    relay.diagnostics(admin_token, [report | {"component": "desktop"}], expected=204)
    assert len(relay.diagnostics(admin_token)["events"]) == 3
    assert {e["source"] for e in relay.diagnostics(admin_token)["events"]} == {"android", "desktop", "server"}
    relay.request("info", token, status=401)
    relay.request("join", status=409, **join)
    assert relay.request("info", admin_token)["members"][0]["admin"]
    invite = relay.request("invite", admin_token)["code"]
    new_secret = secrets.token_hex(32)
    new_token = f"m2.{room}.{member}.{new_secret}"
    relay.request("join", **(join | {"code": invite, "secret": new_secret}))
    relay.request("leave", admin_token)
    assert relay.request("info", new_token)["members"][0]["admin"]
    relay.request("info", admin_token, status=401)
    relay.diagnostics(admin_token, expected=401)
    relay.diagnostics(admin_token, [report], expected=401)
    previous = relay.diagnostics(new_token)["events"]
    assert previous and all("device" not in event for event in previous)
    relay.request("leave", new_token)
    relay.diagnostics(new_token, expected=401)
    replacement, replacement_secret, replacement_token = credential(room)
    relay.request("create", room=room, member=replacement, secret=replacement_secret,
                  name="new room", device="replacement")
    assert relay.diagnostics(replacement_token)["events"] == []
    relay.request("leave", replacement_token)
    relay.request("info", new_token, status=401)
    assert all(value not in relay.state.read_text() for value in (secret, admin_secret, new_secret, invite))

    fresh_room = secrets.token_hex(16)
    owner, owner_secret, owner_token = credential(fresh_room)
    relay.request("create", room=fresh_room, member=owner, secret=owner_secret, name="race", device="creator")
    code = relay.request("invite", owner_token)["code"]

    def redeem():
        member_id, member_secret, _ = credential(fresh_room)
        request = Request(f"http://127.0.0.1:{relay.port}/v2/rooms",
                          json.dumps(dict(op="join", room=fresh_room, member=member_id,
                                          secret=member_secret, code=code, device="tester")).encode(),
                          {"Content-Type": "application/json"})
        try:
            with urlopen(request, timeout=2) as response:
                return response.status
        except HTTPError as error:
            error.close()
            return error.code

    assert sorted(await asyncio.gather(asyncio.to_thread(redeem), asyncio.to_thread(redeem))) == [200, 409]
    expired = relay.request("invite", owner_token)["code"]
    relay.stop()
    data = json.loads(relay.state.read_text())
    for entry in data[fresh_room]["invites"]:
        entry["expires_at"] = 0
    relay.state.write_text(json.dumps(data))
    relay.start()
    new_member, candidate_secret, _ = credential(fresh_room)
    relay.request("join", status=409, room=fresh_room, member=new_member,
                  secret=candidate_secret, code=expired, device="expired")
    pending = relay.request("invite", owner_token)["code"]
    relay.request("dissolve", owner_token)
    relay.request("info", owner_token, status=401)
    assert fresh_room not in json.loads(relay.state.read_text())
    relay.request("join", status=409, room=fresh_room, member=new_member,
                  secret=candidate_secret, code=pending, device="late")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        relay = Relay(Path(directory) / "rooms.json")
        try:
            relay.start()
            asyncio.run(check(relay))
        finally:
            relay.stop()
    print("PASS: managed membership, presence, fan-out, invite retry, revocation, restart, rejoin, admin transfer and persisted room diagnostics")
