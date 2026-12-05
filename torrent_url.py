"""Fetch public torrent metadata without using browser credentials or proxies."""

import asyncio
from ipaddress import ip_address, ip_network
import socket

import aiohttp
from aiohttp.abc import AbstractResolver
from yarl import URL

from torrent_engine import TransferError

MAX_TORRENT_BYTES = 16 * 1024 * 1024
MAX_REDIRECTS = 4
TOTAL_TIMEOUT = 20
WEB_PORTS = {'http': 80, 'https': 443}
REDIRECTS = {301, 302, 303, 307, 308}
PUBLIC_IPV6 = ip_network('2000::/3')
SPECIAL_NETWORKS = (
    ip_network('192.0.0.0/24'), ip_network('192.88.99.0/24'),
    ip_network('2001::/23'), ip_network('2002::/16'), ip_network('3fff::/20'),
)


def require_public_address(address):
    ip = ip_address(address)
    if (not ip.is_global or ip.is_multicast or ip.is_reserved
            or ip.version == 6 and (ip.scope_id is not None or ip not in PUBLIC_IPV6)
            or any(ip in network for network in SPECIAL_NETWORKS)):
        raise TransferError('Torrent URLs must point to a public Internet address.')


def parse_url(value):
    if len(value) > 8192 or '\\' in value or any(char.isspace() or ord(char) < 32 or ord(char) == 127 for char in value):
        raise TransferError('Enter a valid HTTP or HTTPS torrent URL.')
    try:
        # Preserve escaped paths and query values in signed attachment URLs.
        return URL(value, encoded=value.isascii())
    except (ValueError, UnicodeError) as exc:
        raise TransferError('Enter a valid HTTP or HTTPS torrent URL.') from exc


def checked_url(url):
    try:
        host, port = url.raw_host, url.port
    except ValueError as exc:
        raise TransferError('Enter a valid HTTP or HTTPS torrent URL.') from exc
    if url.scheme not in WEB_PORTS or not host:
        raise TransferError('Enter a valid HTTP or HTTPS torrent URL.')
    if url.raw_user is not None or url.raw_password is not None:
        raise TransferError('Torrent URLs cannot include a username or password.')
    if port != WEB_PORTS[url.scheme]:
        raise TransferError('Use the standard HTTP or HTTPS port for the torrent URL.')

    host = host.lower().rstrip('.')
    if '%' in host or not host:
        raise TransferError('Enter a valid HTTP or HTTPS torrent URL.')
    try:
        address = ip_address(host)
    except ValueError:
        if ('.' not in host or host.endswith(('.localhost', '.local', '.internal', '.home.arpa'))
                or ':' in host or any(not part or not part.isascii() or
                    any(not (char.isalnum() or char == '-') for char in part)
                    for part in host.split('.'))):
            raise TransferError('Torrent URLs must point to a public Internet address.')
    else:
        require_public_address(str(address))
    return url.with_fragment(None)


class PublicResolver(AbstractResolver):
    async def resolve(self, host, port=0, family=socket.AF_UNSPEC):
        # Use a fully qualified lookup and connect only to addresses from this result.
        loop = asyncio.get_running_loop()
        entries = await loop.getaddrinfo(host.rstrip('.') + '.', port, family=family, type=socket.SOCK_STREAM)
        results = []
        for address_family, _, proto, _, sockaddr in entries:
            address = sockaddr[0]
            require_public_address(address)
            results.append({
                'hostname': host, 'host': address, 'port': port, 'family': address_family,
                'proto': proto, 'flags': socket.AI_NUMERICHOST,
            })
        if not results:
            raise TransferError('The torrent host did not resolve to an Internet address.', 502)
        return results

    async def close(self):
        pass


def public_socket(addr_info):
    family, kind, proto, _, sockaddr = addr_info
    # Also enforce the policy on IP literals, which can skip the DNS resolver.
    require_public_address(sockaddr[0])
    return socket.socket(family, kind, proto)


async def read_metadata(response):
    if response.status in {401, 403, 407, 451}:
        raise TransferError(f'The torrent host denied access (HTTP {response.status}).', 502)
    if response.status != 200:
        raise TransferError(f'The torrent host returned HTTP {response.status}.', 502)
    if response.content_type in {'text/html', 'application/xhtml+xml'}:
        raise TransferError('This URL returned a web page. Use the direct torrent file link.')
    if response.headers.get('Content-Encoding', 'identity').lower().strip() != 'identity':
        raise TransferError('The torrent host returned an unsupported content encoding.', 502)
    limit_message = 'The torrent metadata exceeds the 16 MiB limit.'
    if response.content_length is not None and response.content_length > MAX_TORRENT_BYTES:
        raise TransferError(limit_message, 413)
    data = bytearray()
    async for chunk in response.content.iter_chunked(64 * 1024):
        if len(data) + len(chunk) > MAX_TORRENT_BYTES:
            raise TransferError(limit_message, 413)
        data.extend(chunk)
    return bytes(data)


async def retrieve_metadata(url):
    connector = aiohttp.TCPConnector(resolver=PublicResolver(), use_dns_cache=False, socket_factory=public_socket)
    timeout = aiohttp.ClientTimeout(total=None, connect=6, sock_connect=5, sock_read=6)
    async with aiohttp.ClientSession(
        connector=connector, timeout=timeout, trust_env=False, cookie_jar=aiohttp.DummyCookieJar(),
        auto_decompress=False, headers={'Accept-Encoding': 'identity'},
    ) as session:
        for hop in range(MAX_REDIRECTS + 1):
            async with session.get(url, allow_redirects=False) as response:
                if response.status not in REDIRECTS:
                    return await read_metadata(response)
                if hop == MAX_REDIRECTS:
                    raise TransferError('The torrent URL redirected too many times.', 502)
                location = response.headers.get('Location')
                if not location:
                    raise TransferError('The torrent host returned a redirect without a destination.', 502)
                target = checked_url(url.join(parse_url(location)))
                if url.scheme == 'https' and target.scheme != 'https':
                    raise TransferError('The torrent host redirected from HTTPS to an insecure URL.', 502)
                url = target


async def fetch_metadata(value):
    url = checked_url(parse_url(value))
    try:
        return await asyncio.wait_for(retrieve_metadata(url), timeout=TOTAL_TIMEOUT)
    except asyncio.TimeoutError as exc:
        raise TransferError('The torrent host took too long to respond. Try again.', 504) from exc
    except aiohttp.ClientSSLError as exc:
        raise TransferError('The HTTPS connection to the torrent host could not be verified.', 502) from exc
    except aiohttp.ClientConnectorDNSError as exc:
        raise TransferError('The torrent hostname could not be resolved.', 502) from exc
    except (aiohttp.ClientError, OSError, ValueError) as exc:
        raise TransferError('Could not retrieve a complete torrent response from this URL.', 502) from exc
