# Ftorrent development and deployment

Ftorrent is a browser-based torrent download manager. A hosted Python service uses libtorrent to retrieve selected files. Once a transfer completes, **Download file** or the **Download** buttons stream the files as standard HTTP attachments. The browser applies the visitor's usual download settings.

## Android

The separate Android app uses Kotlin and on-device libtorrent. See the [Android build, storage and signing guide](../android/README.md).

## Deploy the hosted service

### Backend

For a no-purchase deployment, use the [Oracle Cloud Always Free guide](../deploy/oci-free.md) and its smaller resource profile.

Build the included Linux container from the repository root.

```sh
docker build -t ftorrent-api .
```

Run the image on a persistent Linux container or VM with one process and one replica. The container listens on port `8080` unless your host sets `PORT`. Serve it through an HTTPS endpoint that supports WebSocket upgrades, streams large responses, and preserves HTTP Range headers. Use `GET /api/health` for the health check.

Set `FTORRENT_ORIGINS=https://ftorrent.vercel.app` on the backend, replacing the origin if you use a custom domain. The backend can take a comma-separated list of explicit origins for additional frontends or previews.

Give the service a **private ephemeral scratch volume** with a disk quota and no backups or retained snapshots. Mount it as a writable directory for UID 10001 and set `FTORRENT_TMPDIR` to its path. Size it for the configured reservation limit and leave room for filesystem overhead. The platform should discard that volume when replacing the instance, including instances that crash.

Allow normal public Internet BitTorrent and HTTPS traffic. At the host or container network boundary, block egress to private, loopback, link-local, shared, and special-purpose networks, including the cloud metadata endpoint. Allow DNS through your designated resolver. The application filters nonpublic peers and tracker addresses and validates direct metadata URLs, including every redirect. The network rule also covers native libtorrent traffic and provider-specific internal services. Limit request rates at the public ingress, preserve streaming, and omit download ticket query strings from access logs and telemetry.

### Frontend on Vercel

Import the repository with Root Directory `frontend`, Framework Preset **Vite**, Build Command `npm run build`, and Output Directory `dist`. Set `VITE_API_BASE` to the backend's public HTTPS origin without a trailing `/api`, then build and deploy the frontend. This value is public.

If you use the existing Vercel project, check that its linked Git repository points to the intended Ftorrent repository and that its framework preset is Vite. Verify the production page shows **Engine connected** and can download a small authorized test file before sharing it widely.

### Temporary sessions and limits

Each browser tab gets an opaque, anonymous session capability. There is no account, database, or persistent download history. Each transfer has its own server-generated directory within the visitor's temporary area. Session listings and controls are scoped to that visitor. Files are served using short-lived attachment tickets. A file being sent to a browser is held until the response ends or its streaming deadline is reached.

Cancelled and failed transfers remove partial files. The service expires unselected jobs, unfinished jobs, completed files, and inactive empty sessions. Dismissing a completed transfer removes its server copy. A restart clears the in-memory sessions. Use one replica so control requests, WebSockets, and attachment requests share the same session state and scratch volume.

| Setting | Default |
| --- | --- |
| `FTORRENT_SESSIONS` | 128 anonymous sessions per instance |
| `FTORRENT_ENGINE_SESSIONS` | 16 visitors with an active libtorrent engine |
| `FTORRENT_JOBS_PER_SESSION` | 3 transfers per session |
| `FTORRENT_TORRENT_BYTES` | 4 GiB per torrent |
| `FTORRENT_STORAGE_BYTES` | 12 GiB reserved across the instance |
| `FTORRENT_FILES_PER_TORRENT` | 1,500 files per torrent |
| `FTORRENT_SELECTION_SECONDS` | 600 seconds for metadata and file selection |
| `FTORRENT_TRANSFER_SECONDS` | 3,600 seconds to complete the transfer |
| `FTORRENT_RETENTION_SECONDS` | 1,800 seconds to collect completed files |
| `FTORRENT_IDLE_SECONDS` | 900 seconds for an empty session |
| `FTORRENT_TICKET_SECONDS` | 300 seconds to start a browser download |
| `FTORRENT_STREAM_SECONDS` | 3,600 seconds per attachment response |
| `FTORRENT_UPLOAD_SLOTS` / `FTORRENT_DOWNLOAD_SLOTS` | 4 concurrent source submissions / 12 attachment responses |

Paste a magnet link, drop a `.torrent` file, or paste a direct torrent URL. Direct URLs can contain query parameters and may be extensionless. The metadata fetch accepts public HTTP and HTTPS on standard ports, with a 20-second overall timeout, a 16 MiB limit, and up to four redirects. The host must return valid torrent data. File uploads use the same metadata size cap.

## Local development

Install Node.js 22.12 or newer and 64-bit Python 3.13 with a compatible libtorrent wheel. The existing 64-bit Python 3.10 environment also works on Windows. With [uv](https://docs.astral.sh/uv/getting-started/installation/) installed, run this from the project root in PowerShell:

```powershell
uv python install 3.13
uv venv --python 3.13 venv
uv pip install --python .\venv\Scripts\python.exe -r requirements.txt
npm.cmd --prefix frontend ci
```

Launch the backend and dev frontend in separate terminals. Visit [http://127.0.0.1:5173/](http://127.0.0.1:5173/). Ctrl+C stops each service.

```powershell
# Terminal 1
.\venv\Scripts\python.exe -m uvicorn cloud_api:app --host 127.0.0.1 --port 8765 --no-access-log

# Terminal 2
npm.cmd --prefix frontend run dev
```

The optional `start-local.ps1` developer launcher starts both processes on Windows. Website visitors only need a browser. The original standalone CLI is available for developers through `torrent_downloader.py`.

## Checks and browser tests

Run the following from the project root. Playwright starts a dedicated test backend and frontend, uses Microsoft Edge, and generates its own legal torrent content. The test-only service allows its loopback fixtures. The hosted service uses the public IP filter.

```powershell
.\venv\Scripts\python.exe -m unittest discover -s tests
npm.cmd --prefix frontend run lint
npm.cmd --prefix frontend run typecheck
npm.cmd --prefix frontend run build
npm.cmd --prefix frontend run test:e2e
```

Set `FTORRENT_TEST_PYTHON` to override the interpreter and `FTORRENT_BROWSER` to choose a Playwright Chromium channel. Set `FTORRENT_PUBLIC_TEST_URL` to include a live test against a published Ubuntu ISO torrent. [Ubuntu alternative downloads](https://ubuntu.com/download/alternative-downloads)

## Contributing

Fork the repository, make a focused change, and run the relevant tests. Include a brief description and screenshots for interface changes. When reporting a bug, include your browser, operating system, and steps to reproduce it.

## License

Ftorrent is licensed under the [MIT License](https://opensource.org/license/mit).
