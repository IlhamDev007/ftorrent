"""Generate original files and seed them over BitTorrent for the browser test."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import struct
import sys
from threading import Thread
import time
from urllib.parse import parse_qs, urlsplit

import libtorrent as lt


class Tracker(BaseHTTPRequestHandler):
    def do_GET(self):
        parameters = parse_qs(urlsplit(self.path).query)
        announcing_port = parameters.get('port', [''])[0]
        peers = b''
        if announcing_port != str(self.server.seed_port):
            peers = socket.inet_aton('127.0.0.1') + struct.pack('!H', self.server.seed_port)
        response = lt.bencode({b'interval': 5, b'peers': peers})
        self.send_response(200)
        self.send_header('Content-Length', str(len(response)))
        self.end_headers()
        self.wfile.write(response)

    def log_message(self, *_):
        pass


def create_fixture(session, tracker, root, name, files):
    seed = root / 'seed'
    directory = seed / name
    directory.mkdir(parents=True)
    for filename, size in files:
        (directory / filename).write_bytes(os.urandom(size))
    storage = lt.file_storage()
    lt.add_files(storage, str(directory))
    torrent = lt.create_torrent(storage, 16384, lt.create_torrent.v1_only)
    torrent.add_tracker(tracker)
    lt.set_piece_hashes(torrent, str(seed))
    metainfo = root / f'{name}.torrent'
    metainfo.write_bytes(lt.bencode(torrent.generate()))
    params = lt.load_torrent_file(str(metainfo))
    params.save_path = str(seed)
    params.flags |= lt.torrent_flags.seed_mode
    params.flags &= ~(lt.torrent_flags.auto_managed | lt.torrent_flags.paused)
    handle = session.add_torrent(params)
    return {'torrent': str(metainfo), 'magnet': lt.make_magnet_uri(handle), 'name': name, 'seed': str(directory)}


def main():
    root = Path(sys.argv[1])
    session = lt.session({
        'listen_interfaces': '127.0.0.1:0',
        'enable_dht': False, 'enable_lsd': False, 'enable_upnp': False, 'enable_natpmp': False,
        'ignore_limits_on_local_network': False, 'upload_rate_limit': 320 * 1024,
    })
    for _ in range(100):
        if session.is_listening():
            break
        time.sleep(.05)
    if not session.is_listening():
        raise RuntimeError('Seeder did not start listening.')
    tracker = ThreadingHTTPServer(('127.0.0.1', 0), Tracker)
    tracker.seed_port = session.listen_port()
    Thread(target=tracker.serve_forever, daemon=True).start()
    url = f'http://127.0.0.1:{tracker.server_port}/announce'
    suffix = root.name
    fixtures = {
        'upload': create_fixture(session, url, root, f'upload-{suffix}', [
            ('keep-original.txt', 1024 * 1024), ('skip-original.txt', 512 * 1024),
        ]),
        'magnet': create_fixture(session, url, root, f'magnet-{suffix}', [
            ('long-original.bin', 4 * 1024 * 1024), ('extra-original.bin', 512 * 1024),
        ]),
    }
    print(json.dumps(fixtures), flush=True)
    sys.stdin.read()
    tracker.shutdown()


if __name__ == '__main__':
    main()
