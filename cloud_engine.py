"""Isolate and expire anonymous torrent transfers on a hosted server."""

import asyncio
from dataclasses import dataclass, field
from ipaddress import ip_network
import logging
import os
from pathlib import Path
import secrets
import shutil
from tempfile import TemporaryDirectory
import time
from urllib.parse import urlsplit

from torrent_engine import TERMINAL, TorrentEngine, TransferError, lt
from torrent_url import MAX_TORRENT_BYTES

LOG = logging.getLogger(__name__)
GiB = 1024 ** 3


@dataclass(frozen=True)
class Limits:
    sessions: int = 128
    engine_sessions: int = 16
    jobs_per_session: int = 3
    torrent_bytes: int = 4 * GiB
    storage_bytes: int = 12 * GiB
    files_per_torrent: int = 1500
    upload_slots: int = 4
    download_slots: int = 12
    idle_seconds: int = 900
    selection_seconds: int = 600
    transfer_seconds: int = 3600
    retention_seconds: int = 1800
    ticket_seconds: int = 300
    stream_seconds: int = 3600

    @classmethod
    def from_env(cls):
        defaults = cls()
        values = {}
        for name in cls.__dataclass_fields__:
            value = int(os.environ.get(f'FTORRENT_{name.upper()}', getattr(defaults, name)))
            if value < 1:
                raise ValueError(f'FTORRENT_{name.upper()} must be positive.')
            values[name] = value
        return cls(**values)


def public_ip_filter():
    blocked = (
        '0.0.0.0/8', '10.0.0.0/8', '100.64.0.0/10', '127.0.0.0/8',
        '169.254.0.0/16', '172.16.0.0/12', '192.0.0.0/24', '192.0.2.0/24',
        '192.88.99.0/24', '192.168.0.0/16', '198.18.0.0/15', '198.51.100.0/24',
        '203.0.113.0/24', '224.0.0.0/3',
    )
    rules = lt.ip_filter()
    rules.add_rule('::', 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff', 1)
    rules.add_rule('2000::', '3fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff', 0)
    for cidr in (*blocked, '2001::/23', '2001:db8::/32', '2002::/16', '3fff::/20'):
        network = ip_network(cidr)
        rules.add_rule(str(network.network_address), str(network.broadcast_address), 1)
    return rules


def allowed_source(url, schemes):
    try:
        target = urlsplit(url)
        port = target.port
        return (target.scheme in schemes and target.hostname and target.username is None
                and target.password is None and port != 0)
    except ValueError:
        return False


def restrict_sources(params):
    # Use libtorrent's IP filter even for tracker and web-seed destinations.
    # The deployment also needs a network egress policy for the native engine.
    flags = lt.torrent_flags
    params.flags |= flags.apply_ip_filter | flags.override_trackers | flags.override_web_seeds
    tiers = params.tracker_tiers
    trackers = [(url, tiers[index] if index < len(tiers) else 0)
                for index, url in enumerate(params.trackers)
                if allowed_source(url, {'http', 'https', 'udp'})][:32]
    params.trackers = [url for url, _ in trackers]
    params.tracker_tiers = [tier for _, tier in trackers]
    params.url_seeds = [url for url in params.url_seeds if allowed_source(url, {'http', 'https'})][:16]
    params.http_seeds = [url for url in params.http_seeds if allowed_source(url, {'http', 'https'})][:16]
    params.dht_nodes = []
    params.peers = []


@dataclass
class JobStorage:
    created: float
    expires: float
    reserved: int = 0
    readers: int = 0
    terminal: bool = False


@dataclass
class Visitor:
    directory: Path
    last_seen: float
    engine: TorrentEngine | None = None
    jobs: dict[str, JobStorage] = field(default_factory=dict)
    sockets: int = 0

    def snapshots(self):
        results = self.engine.snapshot() if self.engine else []
        for result in results:
            result.pop('destination')
        return results


class HostedDownloads:
    def __init__(self, limits, directory=None, engine_factory=None):
        self.limits = limits
        self.root = TemporaryDirectory(prefix='ftorrent-', dir=directory, ignore_cleanup_errors=True)
        self.directory = Path(self.root.name).resolve()
        self.engine_factory = engine_factory or self.new_engine
        self.visitors: dict[str, Visitor] = {}
        self.deletions: set[Path] = set()
        self.uploads = 0
        self.readers = 0
        self.sockets = 0

    def new_engine(self):
        engine = TorrentEngine({
            'listen_interfaces': '0.0.0.0:0,[::]:0',
            'enable_upnp': False, 'enable_natpmp': False, 'enable_lsd': False,
            'ssrf_mitigation': True, 'apply_ip_filter_to_trackers': True,
            'no_connect_privileged_ports': True, 'connections_limit': 60,
            'max_peerlist_size': 500, 'max_metadata_size': MAX_TORRENT_BYTES,
            'download_rate_limit': 8 * 1024 ** 2, 'upload_rate_limit': 512 * 1024,
        }, checkpoints=False, metadata_limits=(self.limits.torrent_bytes, self.limits.files_per_torrent))
        engine.session.set_ip_filter(public_ip_filter())
        return engine

    def create_visitor(self):
        if len(self.visitors) >= self.limits.sessions:
            raise TransferError('The download server is busy. Try again shortly.', 503)
        token = secrets.token_urlsafe(32)
        self.visitors[token] = Visitor(self.directory / secrets.token_hex(16), time.monotonic())
        return token

    def visitor(self, token):
        visitor = self.visitors.get(token)
        if visitor is None:
            raise TransferError('This download session has expired.', 401)
        visitor.last_seen = time.monotonic()
        return visitor

    def add(self, visitor, params):
        if len(visitor.jobs) >= self.limits.jobs_per_session:
            raise TransferError('Dismiss a finished transfer before adding another.', 429)
        restrict_sources(params)
        if visitor.engine is None:
            if sum(active.engine is not None for active in self.visitors.values()) >= self.limits.engine_sessions:
                raise TransferError('The download server is at capacity. Try again shortly.', 503)
            visitor.engine = self.engine_factory()
        destination = visitor.directory / secrets.token_hex(16)
        try:
            result = visitor.engine.add(params, destination)
        except Exception:
            if not visitor.jobs:
                visitor.engine = None
            raise
        now = time.monotonic()
        visitor.jobs[result['id']] = JobStorage(now, now + self.limits.selection_seconds)
        result.pop('destination')
        return result

    def find(self, visitor, transfer_id):
        if transfer_id not in visitor.jobs:
            raise TransferError('Transfer was not found.', 404)
        return visitor.engine.find(transfer_id)

    def select(self, visitor, job, indices):
        storage = visitor.jobs[job.id]
        if job.phase != 'selecting':
            raise TransferError('This transfer is not waiting for file selection.', 409)
        size = max(1, job.handle.torrent_file().total_size())
        reserved = sum(item.reserved for active in self.visitors.values() for item in active.jobs.values())
        if size + reserved > self.limits.storage_bytes or size > shutil.disk_usage(self.directory).free:
            raise TransferError('The download server has insufficient temporary storage.', 507)
        result = visitor.engine.select(job, indices)
        storage.reserved = size
        storage.expires = time.monotonic() + self.limits.transfer_seconds
        result.pop('destination')
        return result

    def remove(self, visitor, job):
        if visitor.jobs[job.id].readers:
            raise TransferError('A browser is still receiving this file.', 409)
        visitor.engine.release(job)
        del visitor.engine.transfers[job.id]
        del visitor.jobs[job.id]
        self.deletions.add(job.destination)
        if not visitor.jobs:
            visitor.engine = None

    def sweep(self):
        now = time.monotonic()
        for token, visitor in list(self.visitors.items()):
            if visitor.engine:
                visitor.engine.tick()
            for transfer_id, storage in list(visitor.jobs.items()):
                job = visitor.engine.find(transfer_id)
                if job.phase in TERMINAL and not storage.terminal:
                    storage.terminal = True
                    if job.phase == 'completed':
                        storage.expires = now + self.limits.retention_seconds
                    else:
                        storage.expires = now + min(60, self.limits.retention_seconds)
                        self.deletions.add(job.destination)
                if now >= storage.expires and not storage.readers:
                    self.remove(visitor, job)
            if not visitor.jobs and now - visitor.last_seen >= self.limits.idle_seconds:
                self.deletions.add(visitor.directory)
                del self.visitors[token]
        self.delete_pending()

    def delete_pending(self):
        for path in list(self.deletions):
            try:
                shutil.rmtree(path)
            except FileNotFoundError:
                pass
            except OSError:
                continue
            self.deletions.remove(path)

    def file(self, visitor, job, index):
        if job.phase != 'completed' or index not in job.selected:
            raise TransferError('File was not found.', 404)
        storage = visitor.jobs[job.id]
        if time.monotonic() >= storage.expires:
            raise TransferError('This file has expired.', 404)
        path = visitor.engine.get_file(job, index)
        if not path.is_file() or path.stat().st_size != job.files[index]['size']:
            raise TransferError('File was not found.', 404)
        return path, storage

    async def close(self):
        await asyncio.gather(*(visitor.engine.shutdown() for visitor in self.visitors.values() if visitor.engine))
        self.visitors.clear()
        self.root.cleanup()
