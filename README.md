# Ftorrent

Ftorrent is a local Windows download manager. The React interface controls the existing Python libtorrent engine through FastAPI and receives live transfer statistics over WebSocket. The original terminal downloader is still available.

## Local setup on Windows

Install Node.js 22.12 or newer and [uv](https://docs.astral.sh/uv/getting-started/installation/). Use a 64-bit Python with a compatible libtorrent wheel. The commands below use Python 3.13. If you already have the project's working Python 3.10 environment in `venv`, skip the first two commands.

```powershell
uv python install 3.13
uv venv --python 3.13 venv
uv pip install --python .\venv\Scripts\python.exe -r requirements.txt
npm.cmd --prefix frontend ci
```

### Start both services

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start-local.ps1
```

Open [Ftorrent](http://127.0.0.1:5173/) and keep the PowerShell window open. Use Ctrl+C in the window that started the services to stop them. If Ftorrent is already running, the script prints its address. Logs go to `.ftorrent-local`. The script uses the project's `venv` directly. It accepts `-Python`, `-ApiPort`, and `-WebPort` if your Python executable or ports differ.

To run each service in its own terminal, run these commands from the project root:

```powershell
# Terminal 1
.\venv\Scripts\python.exe -m uvicorn web_api:app --host 127.0.0.1 --port 8765

# Terminal 2
npm.cmd --prefix frontend run dev
```

### Download files

1. Choose **Magnet Link**, **Torrent File**, or **Torrent URL**. Paste a link, or drop a `.torrent` file in the upload area.
2. Browse for a destination or enter an absolute local folder path. The default is `%USERPROFILE%\Downloads\Torrents`.
3. Select **Start download** or **Load Torrent**, choose files or whole folders, then select **Download selected**.
4. Use the cards to pause, resume, or cancel. Completed cards can open their destination in Explorer. Cancelling keeps any data already written.

Magnet links may take up to 90 seconds to retrieve metadata from a reachable peer. A `.torrent` file supplies that metadata directly. Some torrents share data pieces across file boundaries, so the engine may download boundary bytes to verify the selected files.

**Torrent URL** fetches metadata from a public HTTP or HTTPS file link on its standard port. Query parameters and extensionless attachment URLs work. The metadata request has a 20-second total deadline, a 16 MiB limit, and up to four redirects. The backend validates every redirect and DNS result, blocks private addresses and HTTPS downgrades, and sends no cookies or stored website credentials. A link to a download page or a sign-in page will return an error.

The dashboard shows transfers from the current backend session. libtorrent checkpoints live under `.torrent_state` in each destination. To continue a saved transfer after restarting Ftorrent, add the same torrent again, choose the same destination, and select the files. Use **Dismiss** to clear a completed, cancelled, or failed card from the dashboard.

### Original CLI

```powershell
.\venv\Scripts\python.exe torrent_downloader.py
```

## Checks and browser testing

Run from the project root with both services running. The browser test uses Microsoft Edge and a local tracker plus a real libtorrent seeder. It generates its own torrent content, compares downloaded file hashes, and checks the desktop and mobile layouts. Browser artifacts are under `frontend/test-results` and generated transfer files are under `.ftorrent-local`.

```powershell
npm.cmd --prefix frontend run lint
npm.cmd --prefix frontend run typecheck
npm.cmd --prefix frontend run build
.\venv\Scripts\python.exe -m unittest discover -s tests
npm.cmd --prefix frontend run test:e2e
```

For custom test settings, use `FTORRENT_TEST_URL` for the frontend URL, `FTORRENT_TEST_PYTHON` for the seeder's Python executable, or `FTORRENT_BROWSER` for a Playwright Chromium channel. To include a live test of the Ubuntu torrent file picker, point `FTORRENT_PUBLIC_TEST_URL` to an official Ubuntu ISO torrent link. [Ubuntu torrent downloads](https://ubuntu.com/download/alternative-downloads)

To serve the production frontend locally with the backend still running:

```powershell
npm.cmd --prefix frontend run preview
```

Open [the production preview](http://127.0.0.1:4173/).

## Frontend and backend boundary

| Browser | Local Python backend |
| --- | --- |
| React interface, clipboard, drag-and-drop, and interactive file selection | Torrent URL retrieval, magnet and torrent parsing, peer discovery, and BitTorrent transfer |
| Renders progress, speed, peers, and ETA received over WebSocket | Measures transfer statistics, estimates time remaining, and checks downloaded pieces |
| Sends requests to browse folders and control transfers | Accesses local drives, writes files and checkpoints, and opens destinations in Explorer |

The app uses same-origin `/api` requests. Vite proxies HTTP and WebSocket traffic to the loopback backend. Copy `frontend/.env.example` to `frontend/.env.local` to change `FTORRENT_BACKEND_URL`. The central API client accepts an optional `VITE_API_BASE` for an alternate API base. The supplied backend is configured for the local proxy and does not enable cross-origin browser access.

The frontend builds to static assets in `frontend/dist`. Any future hosted frontend will need an API and WebSocket relay or a separate connected backend. The Python service keeps a running libtorrent session, listens for BitTorrent peers, and writes to the machine's filesystem. It requires a persistent host and cannot run unchanged as a Vercel function.

### Deploy the frontend to Vercel

When importing the Git repository in Vercel, set its Root Directory to `frontend` and use the Vite framework preset. To deploy from the CLI after signing in:

```powershell
npx.cmd vercel --cwd frontend --prod
```

The hosted page needs a compatible API and WebSocket relay for live downloads. Configure `VITE_API_BASE` before building if the relay uses a different origin. The Windows launcher remains the entry point for local downloads.

## Contributing

Fork the repository, make a focused change, and run the relevant tests. Include a brief description and screenshots for interface changes. When reporting a bug, include your Windows and Python versions and steps to reproduce it.

## License

Ftorrent is licensed under the [MIT License](https://opensource.org/license/mit).
