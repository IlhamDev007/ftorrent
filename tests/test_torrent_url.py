import asyncio
import hashlib
import socket
import unittest
from unittest.mock import AsyncMock, patch

from aiohttp import web

from torrent_downloader import lt
from torrent_engine import TransferError
from torrent_url import PublicResolver, fetch_metadata, require_public_address
from web_api import parse_torrent


class TorrentUrlTests(unittest.IsolatedAsyncioTestCase):
    async def test_blocks_nonpublic_urls_and_unsupported_targets(self):
        for url in (
            'http://localhost/download', 'http://127.0.0.1/download',
            'http://10.0.0.1/download', 'http://169.254.169.254/download',
            'http://100.64.0.1/download', 'http://[::1]/download',
            'http://[::ffff:127.0.0.1]/download', 'http://[ff02::1]/download',
            'http://[64:ff9b::7f00:1]/download', 'https://user:password@example.com/download',
            'ftp://example.com/download', 'http://example.com:9000/download',
        ):
            with self.subTest(url=url), patch('torrent_url.retrieve_metadata', new_callable=AsyncMock) as transport:
                with self.assertRaises(TransferError):
                    await fetch_metadata(url)
                transport.assert_not_called()

    async def test_resolver_validates_every_address_and_returns_numeric_targets(self):
        def entry(address):
            return socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, '', (address, 443)

        loop = asyncio.get_running_loop()
        with patch.object(loop, 'getaddrinfo', new_callable=AsyncMock, return_value=[entry('93.184.216.34')]) as dns:
            results = await PublicResolver().resolve('mirror.example', 443)
            self.assertEqual(results[0]['host'], '93.184.216.34')
            self.assertEqual(results[0]['flags'], socket.AI_NUMERICHOST)
            self.assertEqual(dns.call_args.args, ('mirror.example.', 443))
            dns.return_value.append(entry('192.168.1.1'))
            with self.assertRaisesRegex(TransferError, 'public Internet'):
                await PublicResolver().resolve('mirror.example', 443)

    async def test_total_deadline(self):
        async def slow(_):
            await asyncio.sleep(1)

        with patch('torrent_url.TOTAL_TIMEOUT', .01), patch('torrent_url.retrieve_metadata', slow):
            with self.assertRaisesRegex(TransferError, 'took too long') as error:
                await fetch_metadata('https://example.com/download')
        self.assertEqual(error.exception.status, 504)

    async def test_attachment_stream_and_redirect_policy(self):
        storage = lt.file_storage()
        storage.add_file('original.txt', 1)
        torrent = lt.create_torrent(storage, 16384, lt.create_torrent.v1_only)
        torrent.set_hash(0, hashlib.sha1(b'x').digest())
        metadata = bytes(lt.bencode(torrent.generate()))
        requests = []

        async def handle(request):
            requests.append((request.raw_path, request.headers.get('Cookie')))
            if request.path == '/attachment':
                return web.Response(body=metadata, headers={'Content-Disposition': 'attachment; filename="original.torrent"'})
            if request.path == '/redirect':
                return web.Response(status=302, headers={'Location': '/attachment?key=a%2Fb%2B%3D', 'Set-Cookie': 'auth=never'})
            if request.path == '/private':
                return web.Response(status=302, headers={'Location': f'http://127.0.0.2:{port}/attachment'})
            if request.path == '/loop':
                return web.Response(status=302, headers={'Location': '/loop'})
            if request.path == '/html':
                return web.Response(text='<html>Sign in</html>', content_type='text/html')
            if request.path == '/denied':
                return web.Response(status=403)
            if request.path == '/stream':
                response = web.StreamResponse()
                await response.prepare(request)
                await response.write(b'x' * 1024)
                return response
            return web.Response(body=b'not torrent data')

        server = web.Application()
        server.router.add_get('/{name}', handle)
        runner = web.AppRunner(server)
        await runner.setup()
        site = web.TCPSite(runner, '127.0.0.1', 0)
        await site.start()
        port = runner.addresses[0][1]
        base = f'http://127.0.0.1:{port}'

        # Permit only the test server while exercising the real HTTP client on the wire.
        def fixture_address(address):
            if address != '127.0.0.1':
                require_public_address(address)

        try:
            with patch('torrent_url.WEB_PORTS', {'http': port, 'https': 443}), patch(
                'torrent_url.require_public_address', fixture_address
            ):
                data = await fetch_metadata(base + '/redirect')
                self.assertEqual(requests[-1], ('/attachment?key=a%2Fb%2B%3D', None))
                self.assertEqual(parse_torrent(data, 'Invalid').ti.name(), 'original.txt')
                for path, message in (
                    ('/private', 'public Internet'), ('/loop', 'too many times'),
                    ('/html', 'web page'), ('/denied', 'denied access'),
                ):
                    with self.subTest(path=path), self.assertRaisesRegex(TransferError, message):
                        await fetch_metadata(base + path)
                self.assertEqual(sum(path == '/loop' for path, _ in requests), 5)
                data = await fetch_metadata(base + '/invalid')
                with self.assertRaisesRegex(TransferError, 'Invalid'):
                    parse_torrent(data, 'Invalid')
                with patch('torrent_url.MAX_TORRENT_BYTES', 512):
                    with self.assertRaisesRegex(TransferError, 'limit') as error:
                        await fetch_metadata(base + '/stream')
                    self.assertEqual(error.exception.status, 413)
        finally:
            await runner.cleanup()
