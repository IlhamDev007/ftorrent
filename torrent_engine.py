"""Manage real libtorrent transfers for the local web application."""

from dataclasses import dataclass, field
import asyncio
import logging
import os
from pathlib import Path
import time
from uuid import uuid4

from torrent_downloader import ROOT, error_message, file_entries, hash_for, lt, request_checkpoint

LOG = logging.getLogger(__name__)
TERMINAL = {'completed', 'cancelled', 'error'}


class TransferError(Exception):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def parse_torrent(data, error):
    try:
        params = lt.load_torrent_buffer(data)
    except (RuntimeError, ValueError) as exc:
        raise TransferError(error) from exc
    if params.ti is None:
        raise TransferError(error)
    return params


def destination_path(value):
    path = Path(value).expanduser() if value else ROOT
    if not path.is_absolute():
        raise TransferError('Enter an absolute local folder path.')
    if os.name == 'nt' and (len(path.drive) != 2 or path.drive[1] != ':'):
        raise TransferError('Choose a folder on a local drive.')
    return path.resolve()


def info_hashes(params):
    hashes = params.ti.info_hashes() if params.ti is not None else params.info_hashes
    return {str(getattr(hashes, kind)) for kind in ('v1', 'v2') if getattr(hashes, f'has_{kind}')()}


@dataclass
class Transfer:
    name: str
    destination: Path
    hashes: set[str]
    handle: object
    id: str = field(default_factory=lambda: uuid4().hex)
    phase: str = 'metadata'
    files: dict = field(default_factory=dict)
    selected: set = field(default_factory=set)
    targets: set = field(default_factory=set)
    total: int = 0
    received: int = 0
    download_rate: int = 0
    upload_rate: int = 0
    peers: int = 0
    error: str | None = None
    deadline: float = field(default_factory=lambda: time.monotonic() + 90)
    last_checkpoint: float = field(default_factory=time.monotonic)
    last_progress: float = field(default_factory=time.monotonic)
    checkpoint_pending: bool = False
    checkpoint_again: bool = False

    def snapshot(self):
        remaining = max(0, self.total - self.received)
        progress = 100 if self.phase == 'completed' else 100 * self.received / self.total if self.total else 0
        return {
            'id': self.id, 'name': self.name, 'destination': str(self.destination),
            'status': self.phase, 'error': self.error, 'total': self.total,
            'received': self.received, 'progress': progress, 'peers': self.peers,
            'downloadRate': self.download_rate, 'uploadRate': self.upload_rate,
            'eta': (remaining + self.download_rate - 1) // self.download_rate
            if self.download_rate and self.phase == 'downloading' else None,
            'files': list(self.files.values()) if self.phase == 'selecting' else
            [entry for index, entry in self.files.items() if index in self.selected],
        }


class TorrentEngine:
    def __init__(self, settings=None, *, checkpoints=True, metadata_limits=None):
        self.session = lt.session({
            'listen_interfaces': '0.0.0.0:6881,[::]:6881',
            # Peers may disconnect once a magnet's metadata has been fetched.
            'min_reconnect_time': 5,
            **(settings or {}),
        })
        self.transfers: dict[str, Transfer] = {}
        self.checkpoints = checkpoints
        self.metadata_limits = metadata_limits

    def snapshot(self):
        return [job.snapshot() for job in reversed(self.transfers.values())]

    def find(self, transfer_id):
        try:
            return self.transfers[transfer_id]
        except KeyError:
            raise TransferError('Transfer was not found.', 404) from None

    @staticmethod
    def checkpoint_path(destination, key):
        return destination / '.torrent_state' / f'{key}.fastresume'

    def add(self, params, destination):
        hashes = info_hashes(params)
        if not hashes:
            raise TransferError('The torrent has no valid info hash.')
        if any(job.hashes & hashes and (job.phase not in {'error', 'cancelled'} or job.handle is not None)
               for job in self.transfers.values()):
            raise TransferError('This torrent is already in the session.', 409)
        checkpoint = self.checkpoint_path(destination, hash_for(params))
        if self.checkpoints and checkpoint.is_file() and checkpoint.resolve().is_relative_to(destination):
            try:
                saved = lt.read_resume_data(checkpoint.read_bytes())
                if info_hashes(saved) & hashes and not saved.renamed_files:
                    if params.ti is not None:
                        saved.ti = params.ti
                    if params.trackers:
                        saved.trackers = params.trackers
                        saved.tracker_tiers = params.tracker_tiers
                    params = saved
            except (OSError, RuntimeError, ValueError) as exc:
                LOG.warning('Could not read checkpoint: %s', exc)
        known_info = params.ti
        name = known_info.name() if known_info is not None else params.name or 'Magnet link'
        job = Transfer(name, destination, hashes, None)
        if known_info is not None:
            self.load_metadata(job, known_info)
        params.save_path = str(destination)
        flags = lt.torrent_flags
        params.flags |= flags.upload_mode | flags.duplicate_is_error
        params.flags &= ~(flags.auto_managed | flags.paused | flags.seed_mode)
        if known_info is not None:
            params.flags |= flags.paused
        params.file_priorities = []
        params.piece_priorities = []
        job.handle = self.session.add_torrent(params)
        self.transfers[job.id] = job
        return job.snapshot()

    def load_metadata(self, job, info):
        if self.metadata_limits:
            max_bytes, max_files = self.metadata_limits
            if info.total_size() > max_bytes or info.num_files() > max_files:
                raise TransferError('This torrent exceeds the hosted size or file-count limit.', 413)
        files = {}
        targets = set()
        layout = info.layout()
        for index, path, size in file_entries(info):
            target = (job.destination / path).resolve()
            if (layout.file_flags(index) & lt.file_flags_t.flag_symlink
                    or not target.is_relative_to(job.destination)
                    or target == job.destination
                    or target.is_relative_to(job.destination / '.torrent_state')
                    or target in targets
                    or (os.name == 'nt' and any(
                        ':' in part or Path(part).is_reserved() or part.endswith((' ', '.'))
                        for part in path.parts
                    ))):
                raise TransferError('The torrent contains an unsafe file path.')
            files[index] = {'index': index, 'path': path.as_posix(), 'size': size}
            targets.add(target)
        if not files:
            raise TransferError('The torrent contains no downloadable files.')
        if any(target in targets for path in targets for target in path.parents):
            raise TransferError('The torrent contains conflicting file paths.')
        for other in self.transfers.values():
            if other is job or other.phase in {'error', 'cancelled'} and other.handle is None:
                continue
            if (targets & other.targets
                    or any(parent in other.targets for path in targets for parent in path.parents)
                    or any(parent in targets for path in other.targets for parent in path.parents)):
                raise TransferError('Another transfer uses a file path in this destination.', 409)
        hashes = info_hashes_from_metadata(info)
        if any(other is not job and other.hashes & hashes
               and (other.phase not in {'error', 'cancelled'} or other.handle is not None)
               for other in self.transfers.values()):
            raise TransferError('This torrent is already in the session.', 409)
        job.hashes.update(hashes)
        job.name, job.files, job.targets, job.phase = info.name(), files, targets, 'selecting'

    def select(self, job, indices):
        if job.phase != 'selecting':
            raise TransferError('This transfer is not waiting for file selection.', 409)
        chosen = set(indices)
        if not chosen or not chosen <= job.files.keys():
            raise TransferError('Select at least one file from this torrent.')
        info = job.handle.torrent_file()
        self.load_metadata(job, info)
        job.destination.mkdir(parents=True, exist_ok=True)
        job.selected = chosen
        job.total = sum(job.files[index]['size'] for index in chosen)
        priorities = [4 if index in chosen else 0 for index in range(info.num_files())]
        job.handle.prioritize_files(priorities)
        job.phase, job.deadline = 'preparing', time.monotonic() + 15
        return job.snapshot()

    def control(self, job, action):
        if action == 'cancel' and job.phase not in TERMINAL:
            job.handle.pause()
            job.phase = 'cancelled'
            if job.selected:
                self.checkpoint(job, latest=True)
            if not job.checkpoint_pending:
                self.release(job)
        elif action == 'pause' and job.phase in {'waiting', 'checking', 'downloading'}:
            job.handle.pause()
            job.phase = 'paused'
            self.checkpoint(job, latest=True)
        elif action == 'resume' and job.phase == 'paused':
            job.handle.resume()
            job.phase = 'waiting'
            job.last_progress = time.monotonic()
        else:
            raise TransferError('That action is unavailable in the current state.', 409)
        if action != 'resume':
            job.download_rate = job.upload_rate = job.peers = 0
        return job.snapshot()

    def release(self, job):
        if job.handle is not None:
            self.session.remove_torrent(job.handle)
            job.handle = None

    def dismiss(self, job):
        if job.phase not in TERMINAL:
            raise TransferError('Cancel the transfer before dismissing it.', 409)
        if job.checkpoint_pending:
            raise TransferError('The checkpoint is still being saved. Try again shortly.', 409)
        self.release(job)
        del self.transfers[job.id]

    def checkpoint(self, job, *, latest=False):
        if not self.checkpoints:
            return
        if job.checkpoint_pending:
            job.checkpoint_again |= latest
            return
        job.checkpoint_pending = request_checkpoint(job.handle)
        job.last_checkpoint = time.monotonic()

    def process_alerts(self):
        for alert in self.session.pop_alerts():
            if not isinstance(alert, (lt.save_resume_data_alert, lt.save_resume_data_failed_alert)):
                continue
            job = next((item for item in self.transfers.values() if item.handle == alert.handle), None)
            if job is None:
                continue
            job.checkpoint_pending = False
            if isinstance(alert, lt.save_resume_data_alert):
                try:
                    data = bytes(lt.write_resume_data_buf(alert.params))
                    # A hybrid torrent can be reopened by either its v1 or v2 magnet.
                    keys = {value[:40] for value in info_hashes(alert.params)} | {hash_for(alert.params)}
                    for key in keys:
                        path = self.checkpoint_path(job.destination, key)
                        if not path.resolve().is_relative_to(job.destination):
                            raise OSError('Checkpoint path is outside the destination.')
                        path.parent.mkdir(parents=True, exist_ok=True)
                        temporary = path.with_suffix(f'.{job.id}.tmp')
                        temporary.write_bytes(data)
                        temporary.replace(path)
                except (RuntimeError, OSError) as exc:
                    LOG.warning('Checkpoint write failed: %s', exc)
            if job.checkpoint_again:
                job.checkpoint_again = False
                self.checkpoint(job)
            if job.phase in TERMINAL and not job.checkpoint_pending:
                self.release(job)

    def tick(self):
        self.process_alerts()
        for job in self.transfers.values():
            if job.handle is None or job.phase in TERMINAL:
                continue
            try:
                self.update(job)
            except (TransferError, RuntimeError, OSError, ValueError) as exc:
                job.phase, job.error = 'error', str(exc)
                job.download_rate = job.upload_rate = job.peers = 0
                self.release(job)
                job.checkpoint_pending = False

    def update(self, job):
        status = job.handle.status()
        if error := error_message(status):
            raise TransferError(error)
        now = time.monotonic()
        job.peers = status.num_peers
        if job.phase == 'metadata':
            if info := job.handle.torrent_file():
                self.load_metadata(job, info)
            elif now >= job.deadline:
                raise TransferError('No peer supplied metadata in 90 seconds. Try a .torrent file or retry when peers are online.')
            return
        if job.phase == 'preparing':
            priorities = list(job.handle.get_file_priorities())
            expected = {index for index, priority in enumerate(priorities) if priority}
            if status.is_seeding or expected == job.selected:
                job.handle.unset_flags(lt.torrent_flags.upload_mode)
                job.handle.resume()
                job.handle.force_reannounce()
                job.phase, job.last_progress = 'waiting', now
            elif now >= job.deadline:
                raise TransferError('The engine could not apply the file selection.')
            else:
                return
        if job.phase == 'selecting':
            return
        progress = job.handle.file_progress(job.handle.piece_granularity)
        previous = job.received
        job.received = sum(min(progress[index], job.files[index]['size']) for index in job.selected)
        if job.phase == 'paused':
            return
        job.download_rate, job.upload_rate = status.download_payload_rate, status.upload_payload_rate
        if job.received == job.total and (job.total or status.is_finished):
            job.phase = 'completed'
            job.download_rate = job.upload_rate = job.peers = 0
            job.handle.pause()
            self.checkpoint(job, latest=True)
            if not job.checkpoint_pending:
                self.release(job)
            return
        if status.state in (lt.torrent_status.checking_files, lt.torrent_status.checking_resume_data):
            job.phase = 'checking'
        else:
            job.phase = 'downloading' if job.download_rate or job.peers else 'waiting'
        if job.received != previous:
            job.last_progress = now
        if now - job.last_progress >= 600:
            job.handle.force_reannounce()
            job.last_progress = now
        if now - job.last_checkpoint >= 120:
            self.checkpoint(job)

    async def flush_checkpoints(self):
        for job in self.transfers.values():
            if job.handle is not None and job.selected and job.phase not in TERMINAL:
                self.checkpoint(job, latest=True)
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and any(job.checkpoint_pending for job in self.transfers.values()):
            self.process_alerts()
            await asyncio.sleep(.05)
        return not any(job.checkpoint_pending for job in self.transfers.values())

    async def shutdown(self):
        await self.flush_checkpoints()
        for job in self.transfers.values():
            self.release(job)

    def get_file(self, job, index):
        if index not in job.files:
            raise TransferError('File was not found.', 404)
        path = (job.destination / job.files[index]['path']).resolve()
        if not path.is_relative_to(job.destination):
            raise TransferError('File is outside the destination.')
        return path

    def inspect(self, job, index):
        path = self.get_file(job, index)
        preview = None
        if path.is_file():
            with path.open('rb') as stream:
                preview = stream.read(512).hex(' ')
        coverage = None
        if job.handle is not None and (info := job.handle.torrent_file()):
            layout = info.layout()
            size = layout.file_size(index)
            if size:
                length = info.piece_length()
                first = layout.file_offset(index) // length
                last = (layout.file_offset(index) + size - 1) // length
                counts = job.handle.piece_availability()[first:last + 1]
                coverage = sum(count > 0 for count in counts) / (last - first + 1)
            else:
                coverage = 1
        return {'preview': preview, 'coverage': coverage}


def info_hashes_from_metadata(info):
    params = lt.add_torrent_params()
    params.ti = info
    return info_hashes(params)
