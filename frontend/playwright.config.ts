import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './tests',
  timeout: 85_000,
  expect: { timeout: 15_000 },
  use: {
    baseURL: process.env.FTORRENT_TEST_URL || 'http://127.0.0.1:5173',
    channel: process.env.FTORRENT_BROWSER || 'msedge',
    trace: 'retain-on-failure',
  },
  workers: 1,
})
