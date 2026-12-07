"""Seed original test bytes from a loopback-only tracker and attachment server."""

import argparse
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import sys
import time

import libtorrent as lt

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tests" / "fixtures"))
from seed_torrents import Tracker, create_fixture


class AttachmentTracker(Tracker):
    def do_GET(self):
        if not self.path.startswith("/attachment?"):
            return super().do_GET()
        contents = self.server.metadata.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "application/x-bittorrent")
        self.send_header("Content-Length", str(len(contents)))
        self.end_headers()
        self.wfile.write(contents)


parser = argparse.ArgumentParser()
parser.add_argument("directory", type=Path)
parser.add_argument("--size", type=int, default=2 * 1024**2)
parser.add_argument("--upload-rate", type=int, default=0)
options = parser.parse_args()
root = options.directory.resolve()
seeder = lt.session({"listen_interfaces": "127.0.0.1:0", "enable_dht": False, "enable_lsd": False,
                     "enable_upnp": False, "enable_natpmp": False,
                     "upload_rate_limit": options.upload_rate, "ignore_limits_on_local_network": False})
for _ in range(100):
    if seeder.is_listening():
        break
    time.sleep(0.05)
if not seeder.is_listening():
    raise RuntimeError("The test seeder did not start.")
with ThreadingHTTPServer(("127.0.0.1", 0), AttachmentTracker) as server:
    server.seed_port = seeder.listen_port()
    origin = f"http://127.0.0.1:{server.server_port}"
    fixture = create_fixture(seeder, f"{origin}/announce", root, "ftorrent-smoke",
                             [("selected.bin", options.size), ("skip.bin", 512 * 1024)])
    server.metadata = Path(fixture["torrent"])
    (root / "fixture.json").write_text(json.dumps({
        "source": f"{origin}/attachment?id=1", "port": server.server_port, "peer": server.seed_port,
        "magnet": fixture["magnet"], "torrent": fixture["torrent"],
    }), encoding="utf-8")
    server.serve_forever()
