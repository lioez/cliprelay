"""Exercise the Rust sender and receiver against an isolated relay."""
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
from e2e_managed_rooms import Relay, credential

with tempfile.TemporaryDirectory() as directory:
    relay = Relay(Path(directory) / "rooms.json")
    try:
        relay.start()
        room = secrets.token_hex(16)
        a, sa, ta = credential(room)
        b, sb, tb = credential(room)
        relay.request("create", room=room, member=a, secret=sa, name="fixture", device="a")
        code = relay.request("invite", ta)["code"]
        relay.request("join", room=room, member=b, secret=sb, code=code, device="b")
        subprocess.run(["cargo", "test", "-p", "cliprelay-cli", "exchange_round_trip",
                        "--", "--ignored", "--nocapture"], check=True, timeout=90,
                       env=dict(os.environ, TEST_TRANSFER_DIR=directory,
                                TEST_TRANSFER_PORT=str(relay.port), TEST_TRANSFER_A=ta, TEST_TRANSFER_B=tb))
    finally:
        relay.stop()
