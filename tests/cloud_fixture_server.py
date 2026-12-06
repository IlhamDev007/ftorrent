"""Browser test service for the locally generated torrent fixtures."""

from cloud_api import create_app
from torrent_engine import TorrentEngine


def fixture_engine():
    # The browser's generated seeder runs on loopback. The deployed app uses
    # the default factory, which installs a public-address filter.
    return TorrentEngine({
        'listen_interfaces': '127.0.0.1:0',
        'enable_dht': False, 'enable_lsd': False, 'enable_upnp': False, 'enable_natpmp': False,
    }, checkpoints=False)


app = create_app(engine_factory=fixture_engine)
