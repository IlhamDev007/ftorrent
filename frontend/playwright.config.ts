import { defineConfig } from '@playwright/test'
import { resolve } from 'node:path'

const external = process.env.FTORRENT_TEST_URL
const url = external || 'http://127.0.0.1:5177'
const backend = 'http://127.0.0.1:8777'
const python = process.env.FTORRENT_TEST_PYTHON
  || resolve(process.platform === 'win32' ? '../venv/Scripts/python.exe' : '../venv/bin/python')

export default defineConfig({
  testDir: './tests',
  timeout: 85_000,
  expect: { timeout: 15_000 },
  use: {
    baseURL: url,
    channel: process.env.FTORRENT_BROWSER || 'msedge',
    trace: 'retain-on-failure',
  },
  workers: 1,
  webServer: external ? undefined : [
    {
      command: `"${python}" -m uvicorn cloud_fixture_server:app --app-dir tests --host 127.0.0.1 --port 8777 --no-access-log`,
      cwd: '..',
      url: `${backend}/api/health`,
      env: { FTORRENT_ORIGINS: url },
    },
    {
      command: 'npm run dev -- --port 5177',
      url,
      env: { FTORRENT_BACKEND_URL: backend, VITE_API_BASE: backend },
    },
  ],
})
