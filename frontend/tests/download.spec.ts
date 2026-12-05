import { expect, test } from '@playwright/test'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { access, mkdir, mkdtemp, readFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { createInterface } from 'node:readline'
import type { Transfer } from '../src/api'

interface Fixture {
  torrent: string
  magnet: string
  name: string
  seed: string
}

async function digest(path: string) {
  return createHash('sha256').update(await readFile(path)).digest('hex')
}

test('real uploads and magnets download selected files with live controls', async ({ page, browser, context, request }, testInfo) => {
  const testRoot = resolve('../.ftorrent-local')
  await mkdir(testRoot, { recursive: true })
  const fixturePath = await mkdtemp(join(testRoot, 'test-'))
  const output = join(fixturePath, 'output')
  await mkdir(output)
  const python = process.env.FTORRENT_TEST_PYTHON || resolve('../venv/Scripts/python.exe')
  const seed = spawn(python, ['tests/seed_fixture.py', fixturePath], { stdio: 'pipe', windowsHide: true })
  const seedErrors: string[] = []
  seed.stderr.on('data', (chunk) => seedErrors.push(String(chunk)))
  const fixtures = await new Promise<{ upload: Fixture; magnet: Fixture }>((ready, fail) => {
    const lines = createInterface({ input: seed.stdout })
    seed.once('error', fail)
    seed.once('exit', (code) => fail(new Error(`Seeder exited ${code}: ${seedErrors.join('')}`)))
    lines.once('line', (line) => {
      try { ready(JSON.parse(line)) } catch (error) { fail(error) }
    })
  })

  const snapshots: Transfer[][] = []
  const browserErrors: string[] = []
  page.on('pageerror', (error) => browserErrors.push(error.message))
  page.on('websocket', (socket) => {
    if (!socket.url().endsWith('/api/live')) return
    socket.on('framereceived', ({ payload }) => snapshots.push(JSON.parse(String(payload)) as Transfer[]))
  })
  const active = page.getByRole('region', { name: 'Active downloads' })
  const completed = page.getByRole('region', { name: 'Completed this session' })
  const magnetField = page.getByRole('textbox', { name: 'Magnet link', exact: true })

  try {
    await page.goto('/')
    await expect(page.getByRole('status')).toHaveText('Engine connected')
    await expect.poll(async () => (await request.post('/api/transfers')).status()).toBe(403)
    await page.screenshot({ path: testInfo.outputPath('desktop.png'), fullPage: true })

    await page.getByLabel('Save to', { exact: true }).fill(fixturePath)
    await page.getByRole('button', { name: 'Browse', exact: true }).click()
    const folders = page.getByRole('dialog', { name: 'Choose a destination' })
    await folders.getByRole('button', { name: 'output', exact: true }).click()
    await folders.getByRole('button', { name: 'Use this folder' }).click()
    await expect(page.getByLabel('Save to', { exact: true })).toHaveValue(output)

    await page.getByRole('tab', { name: 'Torrent File' }).click()
    const bytes = [...await readFile(fixtures.upload.torrent)]
    const drag = await page.evaluateHandle(({ bytes, name }) => {
      const data = new DataTransfer()
      data.items.add(new File([new Uint8Array(bytes)], name, { type: 'application/x-bittorrent' }))
      return data
    }, { bytes, name: 'original.torrent' })
    await page.locator('.drop-target').dispatchEvent('drop', { dataTransfer: drag })
    await drag.dispose()
    await expect(page.getByRole('button', { name: 'original.torrent' })).toBeVisible()
    await page.getByRole('button', { name: 'Start download' }).click()
    const selection = page.getByRole('dialog', { name: 'Select torrent files' })
    await expect(selection).toBeVisible()
    await selection.getByRole('checkbox', { name: /skip-original/ }).uncheck()
    await expect(selection.getByText('1 of 2 selected')).toBeVisible()
    await selection.getByRole('button', { name: 'Download selected' }).click()
    const uploadCard = completed.getByRole('article').filter({ hasText: fixtures.upload.name })
    await expect(uploadCard.getByRole('heading', { name: 'keep-original.txt' })).toBeVisible()
    const kept = join(output, fixtures.upload.name, 'keep-original.txt')
    expect(await digest(kept)).toBe(await digest(join(fixtures.upload.seed, 'keep-original.txt')))
    await expect(access(join(output, fixtures.upload.name, 'skip-original.txt'))).rejects.toThrow()

    await page.getByRole('tab', { name: 'Magnet Link' }).click()
    await context.grantPermissions(['clipboard-read', 'clipboard-write'])
    await page.evaluate((value) => navigator.clipboard.writeText(value), fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Paste', exact: true }).click()
    await expect(magnetField).toHaveValue(fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Clear magnet link' }).click()
    await expect(magnetField).toHaveValue('')
    await magnetField.fill(fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Start download' }).click()
    await expect(selection.getByRole('checkbox', { name: /long-original/ })).toBeVisible({ timeout: 30_000 })
    await selection.getByRole('button', { name: 'Download selected' }).click()
    const magnet = active.getByRole('article').filter({ has: page.getByRole('heading', { name: fixtures.magnet.name }) })
    await expect.poll(() => snapshots.flat().some((job) => job.name === fixtures.magnet.name &&
      job.received > 0 && job.received < job.total && job.downloadRate > 0 && job.peers > 0 && job.eta !== null)).toBe(true)
    await magnet.getByRole('button', { name: 'Pause' }).click()
    await expect(magnet.getByRole('button', { name: 'Resume' })).toBeVisible()

    await magnetField.fill(fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Start download' }).click()
    await expect(page.getByRole('alert')).toHaveText('This torrent is already in the session.')
    await page.getByRole('button', { name: 'Clear magnet link' }).click()
    await magnet.getByRole('button', { name: 'Resume' }).click()
    await expect(magnet.getByRole('button', { name: 'Pause' })).toBeVisible()
    await magnet.getByRole('button', { name: 'Cancel' }).click()
    await expect(magnet.getByText('Cancelled', { exact: true })).toBeVisible()
    expect(snapshots.flat().some((job) => job.name === fixtures.magnet.name && job.status === 'paused')).toBe(true)
    expect(snapshots.flat().some((job) => job.name === fixtures.magnet.name && job.status === 'cancelled')).toBe(true)
    await expect.poll(async () => {
      const state = await request.post('/api/checkpoints', { headers: { 'X-Ftorrent-Client': 'web' } })
      return state.status()
    }).toBe(204)
    await magnet.getByRole('button', { name: 'Dismiss' }).click()
    await expect(magnet).toHaveCount(0)

    await magnetField.fill(fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Start download' }).click()
    await expect(selection.getByText('2 of 2 selected')).toBeVisible()
    await selection.getByRole('button', { name: 'Download selected' }).click()
    await expect(completed.getByRole('heading', { name: fixtures.magnet.name })).toBeVisible({ timeout: 40_000 })
    for (const filename of ['long-original.bin', 'extra-original.bin']) {
      expect(await digest(join(output, fixtures.magnet.name, filename)))
        .toBe(await digest(join(fixtures.magnet.seed, filename)))
    }

    const mobile = await browser.newPage({ viewport: { width: 375, height: 812 }, isMobile: true, hasTouch: true })
    try {
      await mobile.goto(page.url())
      await expect(mobile.getByRole('status')).toHaveText('Engine connected')
      await expect(mobile.getByRole('heading', { name: fixtures.magnet.name })).toBeVisible()
      expect(await mobile.evaluate(() => document.documentElement.scrollWidth)).toBe(375)
      await mobile.getByRole('button', { name: 'Browse', exact: true }).click()
      await expect(mobile.getByRole('dialog')).toBeVisible()
      await mobile.getByRole('button', { name: 'Close dialog' }).click()
      await mobile.screenshot({ path: testInfo.outputPath('mobile.png'), fullPage: true })
    } finally {
      await mobile.close()
    }
    expect(browserErrors).toEqual([])
    await uploadCard.getByRole('button', { name: 'Dismiss' }).click()
    const completedMagnet = completed.getByRole('article').filter({ hasText: fixtures.magnet.name })
    await completedMagnet.getByRole('button', { name: 'Dismiss' }).click()
    await expect(completedMagnet).toHaveCount(0)
  } finally {
    seed.stdin.end()
  }
})
