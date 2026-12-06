import hashlib
from pathlib import Path
import tempfile
import time
import unittest

from cloud_engine import HostedDownloads, Limits, public_ip_filter
from torrent_engine import TorrentEngine, TransferError, lt


def torrent():
    storage = lt.file_storage()
    storage.add_file('example.txt', 3)
    creator = lt.create_torrent(storage, 16384, lt.create_torrent.v1_only)
    creator.set_hash(0, hashlib.sha1(b'abc').digest())
    return lt.load_torrent_buffer(lt.bencode(creator.generate()))


class HostedDownloadsTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.service = HostedDownloads(
            Limits(sessions=2, jobs_per_session=2), self.tmp.name,
            lambda: TorrentEngine({
                'listen_interfaces': '127.0.0.1:0', 'enable_dht': False,
                'enable_upnp': False, 'enable_natpmp': False, 'enable_lsd': False,
            }, checkpoints=False),
        )

    async def asyncTearDown(self):
        await self.service.close()
        self.tmp.cleanup()

    async def test_same_torrent_is_isolated_and_expired_files_are_deleted(self):
        service = self.service
        first = service.visitor(service.create_visitor())
        second = service.visitor(service.create_visitor())
        with self.assertRaisesRegex(TransferError, 'busy'):
            service.create_visitor()
        one = service.add(first, torrent())
        two = service.add(second, torrent())
        self.assertNotIn('destination', one)
        with self.assertRaisesRegex(TransferError, 'not found'):
            service.find(second, one['id'])
        job1 = service.find(first, one['id'])
        job2 = service.find(second, two['id'])
        self.assertNotEqual(job1.destination.parent, job2.destination.parent)
        for visitor, job in ((first, job1), (second, job2)):
            job.destination.mkdir(parents=True)
            (job.destination / 'example.txt').write_bytes(b'abc')
            visitor.engine.release(job)
            job.phase, job.selected = 'completed', {0}
        service.sweep()
        storage = first.jobs[job1.id]
        path, _ = service.file(first, job1, 0)
        self.assertEqual(path.read_bytes(), b'abc')
        storage.expires = time.monotonic() - 1
        storage.readers = 1
        service.sweep()
        self.assertTrue(path.exists())
        storage.readers = 0
        service.sweep()
        self.assertFalse(path.exists())
        self.assertTrue((job2.destination / 'example.txt').exists())

    async def test_cancel_removes_storage_and_idle_visitors_expire(self):
        service = self.service
        token = service.create_visitor()
        visitor = service.visitor(token)
        job = service.find(visitor, service.add(visitor, torrent())['id'])
        job.destination.mkdir(parents=True)
        (job.destination / 'partial').write_bytes(b'a')
        visitor.engine.control(job, 'cancel')
        service.sweep()
        self.assertFalse(job.destination.exists())
        service.remove(visitor, job)
        visitor.last_seen = time.monotonic() - service.limits.idle_seconds - 1
        service.sweep()
        with self.assertRaisesRegex(TransferError, 'expired'):
            service.visitor(token)
        self.assertFalse(Path(visitor.directory).exists())

    def test_public_filter_blocks_private_and_special_addresses(self):
        rules = public_ip_filter()
        for address in ('10.0.0.1', '127.0.0.1', '169.254.169.254', '100.64.0.1', '::1', '::ffff:127.0.0.1', 'fc00::1'):
            with self.subTest(address=address):
                self.assertEqual(rules.access(address), 1)
        self.assertEqual(rules.access('1.1.1.1'), 0)
        self.assertEqual(rules.access('2606:4700:4700::1111'), 0)
