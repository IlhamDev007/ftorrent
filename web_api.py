"""Loopback-only FastAPI service for Ftorrent's browser interface."""

import asyncio
from contextlib import asynccontextmanager, suppress
import ctypes
import os
from pathlib import Path
from urllib.parse import urlsplit

from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, Request, UploadFile, WebSocket
from fastapi.middleware.trustedhost import TrustedHostMiddleware
from fastapi.responses import JSONResponse
from pydantic import BaseModel, StrictInt
from starlette.websockets import WebSocketDisconnect

from torrent_downloader import ROOT, lt
from torrent_engine import TorrentEngine, TransferError, destination_path
from torrent_url import MAX_TORRENT_BYTES, fetch_metadata

LOCAL_HOSTS = {'127.0.0.1', 'localhost', '::1'}


def parse_torrent(data, error):
    try:
        params = lt.load_torrent_buffer(data)
    except (RuntimeError, ValueError) as exc:
        raise TransferError(error) from exc
    if params.ti is None:
        raise TransferError(error)
    return params


def require_client(x_ftorrent_client: str | None = Header(default=None)):
    # A cross-origin page cannot send this header without a successful CORS preflight.
    if x_ftorrent_client != 'web':
        raise HTTPException(403, 'Open Ftorrent in its local web interface.')


class FileSelection(BaseModel):
    indices: list[StrictInt]


def local_drives():
    if os.name != 'nt':
        return [Path('/')]
    mask = ctypes.windll.kernel32.GetLogicalDrives()
    return [Path(f'{chr(65 + i)}:/') for i in range(26) if mask & (1 << i)]


def create_app(engine_settings=None):
    @asynccontextmanager
    async def lifespan(app):
        engine = app.state.engine = TorrentEngine(engine_settings)
        app.state.url_fetches = asyncio.Semaphore(4)

        async def update_transfers():
            while True:
                engine.tick()
                await asyncio.sleep(.35)

        task = asyncio.create_task(update_transfers())
        try:
            yield
        finally:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
            await engine.shutdown()

    app = FastAPI(title='Ftorrent', lifespan=lifespan, docs_url=None, redoc_url=None)
    app.add_middleware(TrustedHostMiddleware, allowed_hosts=['127.0.0.1', 'localhost'])

    @app.exception_handler(TransferError)
    async def transfer_error(_request, exc):
        return JSONResponse({'detail': str(exc)}, status_code=exc.status)

    @app.exception_handler(OSError)
    @app.exception_handler(RuntimeError)
    @app.exception_handler(ValueError)
    async def engine_error(_request, exc):
        return JSONResponse({'detail': str(exc) or 'The transfer could not be processed.'}, status_code=400)

    def get_engine(request: Request):
        return request.app.state.engine

    @app.get('/api/config')
    async def config():
        return {'destination': str(ROOT)}

    @app.get('/api/folders', dependencies=[Depends(require_client)])
    async def folders(path: str = ''):
        directory = destination_path(path)
        while not directory.exists() and directory != directory.parent:
            directory = directory.parent
        if not directory.is_dir():
            raise TransferError('Choose a readable folder.')
        children = await asyncio.to_thread(
            lambda: sorted((item for item in directory.iterdir() if item.is_dir()), key=lambda item: item.name.casefold())
        )
        return {
            'path': str(directory), 'parent': str(directory.parent) if directory != directory.parent else None,
            'folders': [{'name': item.name, 'path': str(item)} for item in children],
            'drives': [str(drive) for drive in local_drives()],
        }

    @app.get('/api/transfers', dependencies=[Depends(require_client)])
    async def transfers(engine=Depends(get_engine)):
        return engine.snapshot()

    @app.post('/api/checkpoints', status_code=204, dependencies=[Depends(require_client)])
    async def checkpoints(engine=Depends(get_engine)):
        if not await engine.flush_checkpoints():
            raise TransferError('The engine is still saving a checkpoint.', 503)

    @app.post('/api/transfers', status_code=201, dependencies=[Depends(require_client)])
    async def add_transfer(
        request: Request,
        destination: str = Form(default=''),
        magnet: str = Form(default=''),
        torrent: UploadFile | None = File(default=None),
        torrent_url: str = Form(default=''),
        engine=Depends(get_engine),
    ):
        magnet = magnet.strip()
        torrent_url = torrent_url.strip()
        if sum(map(bool, (magnet, torrent, torrent_url))) != 1:
            raise TransferError('Provide one magnet link, .torrent file, or torrent URL.')
        path = destination_path(destination.strip())
        if path.exists() and not path.is_dir():
            raise TransferError('The destination must be a folder.')

        if torrent_url:
            slots = request.app.state.url_fetches
            if slots.locked():
                raise TransferError('Too many torrent URLs are loading. Try again shortly.', 429)
            async with slots:
                data = await fetch_metadata(torrent_url)
                params = parse_torrent(data, 'The URL did not return valid torrent metadata. Use the direct torrent file link.')
        elif torrent:
            if not (torrent.filename or '').lower().endswith('.torrent'):
                raise TransferError('Choose a .torrent file.')
            data = await torrent.read(MAX_TORRENT_BYTES + 1)
            if len(data) > MAX_TORRENT_BYTES:
                raise TransferError('The .torrent file exceeds the 16 MiB upload limit.', 413)
            params = parse_torrent(data, 'The .torrent file could not be read.')
        else:
            if not magnet.lower().startswith('magnet:?'):
                raise TransferError('Enter a valid magnet link.')
            try:
                params = lt.parse_magnet_uri(magnet)
            except (RuntimeError, ValueError) as exc:
                raise TransferError('Enter a valid magnet link.') from exc
        return engine.add(params, path)

    @app.post('/api/transfers/{transfer_id}/selection', dependencies=[Depends(require_client)])
    async def select_files(transfer_id: str, selection: FileSelection, engine=Depends(get_engine)):
        return engine.select(engine.find(transfer_id), selection.indices)

    @app.post('/api/transfers/{transfer_id}/actions/{action}', dependencies=[Depends(require_client)])
    async def control(transfer_id: str, action: str, engine=Depends(get_engine)):
        return engine.control(engine.find(transfer_id), action)

    @app.delete('/api/transfers/{transfer_id}', status_code=204, dependencies=[Depends(require_client)])
    async def dismiss(transfer_id: str, engine=Depends(get_engine)):
        engine.dismiss(engine.find(transfer_id))

    @app.get('/api/transfers/{transfer_id}/files/{index}', dependencies=[Depends(require_client)])
    async def inspect(transfer_id: str, index: int, engine=Depends(get_engine)):
        return engine.inspect(engine.find(transfer_id), index)

    @app.post('/api/transfers/{transfer_id}/open-folder', status_code=204, dependencies=[Depends(require_client)])
    async def open_folder(transfer_id: str, engine=Depends(get_engine)):
        job = engine.find(transfer_id)
        if job.phase != 'completed':
            raise TransferError('The transfer must be complete before opening its folder.', 409)
        parents = [str(engine.get_file(job, index).parent) for index in job.selected]
        folder = Path(os.path.commonpath(parents)) if parents else job.destination
        os.startfile(str(folder))

    @app.websocket('/api/live')
    async def live(socket: WebSocket):
        origin = socket.headers.get('origin', '')
        try:
            source = urlsplit(origin)
            allowed = source.scheme in {'http', 'https'} and source.hostname in LOCAL_HOSTS
        except ValueError:
            allowed = False
        if not allowed:
            await socket.close(code=1008)
            return
        await socket.accept()
        previous = None
        try:
            while True:
                snapshot = socket.app.state.engine.snapshot()
                if snapshot != previous:
                    await socket.send_json(snapshot)
                    previous = snapshot
                try:
                    message = await asyncio.wait_for(socket.receive(), .45)
                    if message['type'] == 'websocket.disconnect':
                        break
                except asyncio.TimeoutError:
                    continue
        except (WebSocketDisconnect, OSError):
            pass

    return app


app = create_app()
