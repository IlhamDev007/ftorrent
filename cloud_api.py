"""Public browser API for temporary, isolated Ftorrent downloads."""

import asyncio
from contextlib import asynccontextmanager, suppress
import hmac
import json
import os
import secrets
import time

from fastapi import Depends, FastAPI, Header, Query, Request, WebSocket
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel, Field, StrictInt, ValidationError
from starlette.websockets import WebSocketDisconnect

from cloud_engine import HostedDownloads, Limits
from torrent_engine import TERMINAL, TransferError, lt, parse_torrent
from torrent_url import MAX_TORRENT_BYTES, fetch_metadata

ATTACHMENT_HEADERS = {
    'Cache-Control': 'private, no-store',
    'Referrer-Policy': 'no-referrer',
    'X-Content-Type-Options': 'nosniff',
    'Content-Security-Policy': "default-src 'none'; sandbox",
}


class FileSelection(BaseModel):
    indices: list[StrictInt] = Field(max_length=5000)


def require_client(x_ftorrent_client: str | None = Header(default=None)):
    if x_ftorrent_client != 'web':
        raise TransferError('Open Ftorrent in its web interface.', 403)


async def bounded_body(request, limit):
    length = request.headers.get('content-length')
    if length and (not length.isdecimal() or int(length) > limit):
        raise TransferError('The torrent request is too large.', 413)
    data = bytearray()
    async for part in request.stream():
        if len(data) + len(part) > limit:
            raise TransferError('The torrent request is too large.', 413)
        data.extend(part)
    return bytes(data)


async def parse_source(request):
    content = request.headers.get('content-type', '').split(';', 1)[0].lower()
    read_limit = MAX_TORRENT_BYTES if content == 'application/octet-stream' else 32768
    try:
        data = await asyncio.wait_for(bounded_body(request, read_limit), timeout=30)
    except asyncio.TimeoutError as exc:
        raise TransferError('The upload took too long.', 408) from exc
    if content == 'application/octet-stream':
        return parse_torrent(data, 'Upload a valid .torrent file.')
    if content != 'application/json':
        raise TransferError('Send a magnet link, torrent URL, or .torrent file.', 415)
    try:
        body = json.loads(data)
        value = body['value'].strip()
        source = body['source']
    except (KeyError, TypeError, ValueError, AttributeError) as exc:
        raise TransferError('Enter a magnet link or a torrent URL.') from exc
    if source == 'url':
        data = await fetch_metadata(value)
        return parse_torrent(data, 'The URL did not return valid torrent metadata.')
    if source == 'magnet' and value.lower().startswith('magnet:?'):
        try:
            return lt.parse_magnet_uri(value)
        except (RuntimeError, ValueError):
            pass
    raise TransferError('Enter a valid magnet link.')


class PinnedFileResponse(FileResponse):
    def __init__(self, service, storage, path):
        super().__init__(path, filename=path.name, media_type='application/octet-stream',
                         headers=ATTACHMENT_HEADERS)
        self.service = service
        self.storage = storage
        service.readers += 1
        storage.readers += 1

    async def __call__(self, scope, receive, send):
        try:
            await asyncio.wait_for(super().__call__(scope, receive, send), self.service.limits.stream_seconds)
        finally:
            self.service.readers -= 1
            self.storage.readers -= 1


def create_app(*, origins=None, limits=None, directory=None, engine_factory=None):
    signing_key = secrets.token_bytes(32)
    origins = frozenset(origins if origins is not None else (
        origin.strip().rstrip('/') for origin in os.environ.get(
            'FTORRENT_ORIGINS', 'http://127.0.0.1:5173,http://127.0.0.1:4173'
        ).split(',') if origin.strip()
    ))
    if '*' in origins or 'null' in origins:
        raise ValueError('FTORRENT_ORIGINS must list explicit browser origins.')

    @asynccontextmanager
    async def lifespan(app):
        service = app.state.service = HostedDownloads(
            limits or Limits.from_env(), directory or os.environ.get('FTORRENT_TMPDIR'), engine_factory
        )

        async def tick():
            while True:
                service.sweep()
                await asyncio.sleep(.35)

        task = asyncio.create_task(tick())
        try:
            yield
        finally:
            task.cancel()
            try:
                with suppress(asyncio.CancelledError):
                    await task
            finally:
                await service.close()

    app = FastAPI(title='Ftorrent', lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    app.add_middleware(
        CORSMiddleware, allow_origins=list(origins), allow_methods=['GET', 'POST', 'DELETE'],
        allow_headers=['Authorization', 'Content-Type', 'X-Ftorrent-Client'], max_age=600,
    )

    @app.middleware('http')
    async def private_api(request, call_next):
        if request.headers.get('origin') and request.headers['origin'] not in origins:
            return JSONResponse({'detail': 'This browser origin is not allowed.'}, status_code=403,
                                headers=ATTACHMENT_HEADERS)
        response = await call_next(request)
        response.headers.setdefault('Cache-Control', 'private, no-store')
        response.headers.setdefault('Referrer-Policy', 'no-referrer')
        return response

    @app.exception_handler(TransferError)
    async def transfer_error(_request, exc):
        return JSONResponse({'detail': str(exc)}, status_code=exc.status)

    @app.exception_handler(OSError)
    @app.exception_handler(RuntimeError)
    async def engine_error(_request, _exc):
        return JSONResponse({'detail': 'The download could not be processed.'}, status_code=422)

    def get_service(request: Request):
        return request.app.state.service

    async def get_visitor(authorization: str = Header(default=''), service=Depends(get_service)):
        token = authorization[7:] if authorization.startswith('Bearer ') else ''
        return service.visitor(token)

    @app.get('/api/health')
    async def health():
        return {'status': 'ok', 'mode': 'hosted'}

    @app.post('/api/session', status_code=201, dependencies=[Depends(require_client)])
    async def session(service=Depends(get_service)):
        return {'token': service.create_visitor()}

    @app.get('/api/transfers', dependencies=[Depends(require_client)])
    async def transfers(visitor=Depends(get_visitor)):
        return visitor.snapshots()

    @app.post('/api/transfers', status_code=201, dependencies=[Depends(require_client)])
    async def add_transfer(request: Request, visitor=Depends(get_visitor), service=Depends(get_service)):
        if service.uploads >= service.limits.upload_slots:
            raise TransferError('The download server is busy. Try again shortly.', 503)
        service.uploads += 1
        try:
            params = await parse_source(request)
            if not any(active is visitor for active in service.visitors.values()):
                raise TransferError('This download session has expired.', 401)
            return service.add(visitor, params)
        finally:
            service.uploads -= 1

    @app.post('/api/transfers/{transfer_id}/selection', dependencies=[Depends(require_client)])
    async def select(transfer_id: str, request: Request, visitor=Depends(get_visitor), service=Depends(get_service)):
        try:
            data = await asyncio.wait_for(bounded_body(request, 32768), timeout=10)
            body = FileSelection.model_validate_json(data)
        except ValidationError as exc:
            raise TransferError('Select at least one file from the torrent.', 422) from exc
        except asyncio.TimeoutError as exc:
            raise TransferError('The file selection request took too long.', 408) from exc
        return service.select(visitor, service.find(visitor, transfer_id), body.indices)

    @app.post('/api/transfers/{transfer_id}/actions/{action}', dependencies=[Depends(require_client)])
    async def control(transfer_id: str, action: str, visitor=Depends(get_visitor), service=Depends(get_service)):
        job = service.find(visitor, transfer_id)
        result = visitor.engine.control(job, action)
        result.pop('destination')
        return result

    @app.delete('/api/transfers/{transfer_id}', status_code=204, dependencies=[Depends(require_client)])
    async def dismiss(transfer_id: str, visitor=Depends(get_visitor), service=Depends(get_service)):
        job = service.find(visitor, transfer_id)
        if job.phase not in TERMINAL:
            raise TransferError('Cancel the transfer before dismissing it.', 409)
        service.remove(visitor, job)

    @app.get('/api/transfers/{transfer_id}/files/{index}', dependencies=[Depends(require_client)])
    async def inspect(transfer_id: str, index: int, visitor=Depends(get_visitor), service=Depends(get_service)):
        job = service.find(visitor, transfer_id)
        return visitor.engine.inspect(job, index)

    def signature(transfer_id, index, expires):
        return hmac.digest(signing_key, f'{transfer_id}:{index}:{expires}'.encode(), 'sha256').hex()

    @app.post('/api/transfers/{transfer_id}/files/{index}/ticket', dependencies=[Depends(require_client)])
    async def ticket(transfer_id: str, index: int, visitor=Depends(get_visitor), service=Depends(get_service)):
        job = service.find(visitor, transfer_id)
        _, storage = service.file(visitor, job, index)
        expires = int(min(storage.expires, time.monotonic() + service.limits.ticket_seconds))
        return {'ticket': f'{expires}.{signature(transfer_id, index, expires)}'}

    @app.api_route('/api/download/{transfer_id}/{index}', methods=['GET', 'HEAD'])
    async def download(transfer_id: str, index: int, ticket: str = Query(max_length=100), service=Depends(get_service)):
        expires, _, mac = ticket.partition('.')
        if (not expires.isascii() or not expires.isdecimal() or len(expires) > 16
                or int(expires) <= time.monotonic() or not mac.isascii()
                or not hmac.compare_digest(mac, signature(transfer_id, index, int(expires)))):
            raise TransferError('This download link is invalid or expired.', 404)
        visitor = next((item for item in service.visitors.values() if transfer_id in item.jobs), None)
        if visitor is None:
            raise TransferError('This download link is invalid or expired.', 404)
        path, storage = service.file(visitor, service.find(visitor, transfer_id), index)
        if service.readers >= service.limits.download_slots or sum(job.readers for job in visitor.jobs.values()) >= 2:
            raise TransferError('Too many downloads are in progress. Try again shortly.', 429)
        return PinnedFileResponse(service, storage, path)

    @app.websocket('/api/live')
    async def live(socket: WebSocket):
        service = socket.app.state.service
        if socket.headers.get('origin') not in origins or service.sockets >= service.limits.sessions * 3:
            await socket.close(code=1008)
            return
        service.sockets += 1
        visitor = None
        try:
            await socket.accept()
            message = await asyncio.wait_for(socket.receive(), 5)
            token = message.get('text')
            if not token:
                if message['type'] != 'websocket.disconnect':
                    await socket.close(code=4401)
                return
            candidate = service.visitor(token)
            if candidate.sockets >= 3:
                await socket.close(code=4409)
                return
            visitor = candidate
            visitor.sockets += 1
            previous = None
            while token in service.visitors:
                snapshot = visitor.snapshots()
                if snapshot != previous:
                    await asyncio.wait_for(socket.send_json(snapshot), 5)
                    previous = snapshot
                try:
                    message = await asyncio.wait_for(socket.receive(), .45)
                    if message['type'] == 'websocket.disconnect':
                        return
                except asyncio.TimeoutError:
                    continue
            await socket.close(code=4401)
        except TransferError:
            await socket.close(code=4401)
        except (WebSocketDisconnect, OSError, asyncio.TimeoutError):
            pass
        finally:
            service.sockets -= 1
            if visitor:
                visitor.sockets -= 1

    return app


app = create_app()

if __name__ == '__main__':
    import uvicorn

    uvicorn.run(
        app, host='0.0.0.0', port=int(os.environ.get('PORT', '8080')), access_log=False,
        limit_concurrency=128, ws_max_size=4096, ws_max_queue=4, timeout_graceful_shutdown=15,
    )
