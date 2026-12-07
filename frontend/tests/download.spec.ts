import { expect, test } from '@playwright/test'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdir, mkdtemp, readFile, rm } from 'node:fs/promises'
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
  const python = process.env.FTORRENT_TEST_PYTHON
    || resolve(process.platform === 'win32' ? '../venv/Scripts/python.exe' : '../venv/bin/python')
  const seed = spawn(python, [resolve('../tests/fixtures/seed_torrents.py'), fixturePath], { stdio: 'pipe', windowsHide: true })
  const seedClosed = new Promise<void>((resolve) => seed.once('close', () => resolve()))
  const seedErrors: string[] = []
  seed.stderr.on('data', (chunk) => seedErrors.push(String(chunk)))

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
    const fixtures = await new Promise<{ upload: Fixture; magnet: Fixture }>((ready, fail) => {
      const lines = createInterface({ input: seed.stdout })
      seed.once('error', fail)
      seed.once('exit', (code) => fail(new Error(`Seeder exited ${code}: ${seedErrors.join('')}`)))
      lines.once('line', (line) => {
        try { ready(JSON.parse(line)) } catch (error) { fail(error) }
      })
    })
    await page.goto('/')
    await expect(page.getByRole('status')).toHaveText('Engine connected')
    await expect.poll(async () => (await request.post('/api/transfers')).status()).toBe(403)
    await page.screenshot({ path: testInfo.outputPath('desktop.png'), fullPage: true })

    await expect(page.getByLabel('Save to', { exact: true })).toHaveCount(0)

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
    const uploadJob = snapshots.flat().find((job) => job.name === fixtures.upload.name)!
    const browserToken = await page.evaluate(() => sessionStorage.getItem('ftorrent-session'))
    const visitorHeaders = { 'X-Ftorrent-Client': 'web', Authorization: `Bearer ${browserToken}` }
    const secondSession = await request.post('/api/session', { headers: { 'X-Ftorrent-Client': 'web' } })
    const otherHeaders = { 'X-Ftorrent-Client': 'web', Authorization: `Bearer ${(await secondSession.json()).token}` }
    expect(await (await request.get('/api/transfers', { headers: otherHeaders })).json()).toEqual([])
    expect((await request.post(`/api/transfers/${uploadJob.id}/actions/cancel`, { headers: otherHeaders })).status()).toBe(404)
    await selection.getByRole('checkbox', { name: /skip-original/ }).uncheck()
    await expect(selection.getByText('1 of 2 selected')).toBeVisible()
    await selection.getByRole('button', { name: 'Download selected' }).click()
    const uploadCard = completed.getByRole('article').filter({ hasText: fixtures.upload.name })
    await expect(uploadCard.getByRole('heading', { name: 'keep-original.txt' })).toBeVisible()
    const pendingFile = page.waitForEvent('download')
    await uploadCard.getByRole('button', { name: 'Download file' }).click()
    const file = await pendingFile
    expect(file.suggestedFilename()).toBe('keep-original.txt')
    const kept = join(fixturePath, file.suggestedFilename())
    await file.saveAs(kept)
    expect(await digest(kept)).toBe(await digest(join(fixtures.upload.seed, 'keep-original.txt')))
    const skipped = uploadJob.files.find((item) => item.path.endsWith('skip-original.txt'))!
    const selected = uploadJob.files.find((item) => item.path.endsWith('keep-original.txt'))!
    expect((await request.post(`/api/transfers/${uploadJob.id}/files/${skipped.index}/ticket`, { headers: visitorHeaders })).status()).toBe(404)
    const ticketPath = `/api/transfers/${uploadJob.id}/files/${selected.index}/ticket`
    expect((await request.post(ticketPath, { headers: otherHeaders })).status()).toBe(404)
    const { ticket } = await (await request.post(ticketPath, { headers: visitorHeaders })).json()
    const attachment = `/api/download/${uploadJob.id}/${selected.index}`
    expect((await request.get(`${attachment}?ticket=invalid`)).status()).toBe(404)
    const range = await request.get(`${attachment}?ticket=${ticket}`, { headers: { Range: 'bytes=0-63' } })
    expect(range.status()).toBe(206)
    expect(range.headers()['content-disposition']).toContain('attachment')
    expect(await range.body()).toEqual((await readFile(kept)).subarray(0, 64))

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
    await magnet.getByRole('button', { name: 'Dismiss' }).click()
    await expect(magnet).toHaveCount(0)

    await magnetField.fill(fixtures.magnet.magnet)
    await page.getByRole('button', { name: 'Start download' }).click()
    await expect(selection.getByText('2 of 2 selected')).toBeVisible()
    await selection.getByRole('button', { name: 'Download selected' }).click()
    await expect(completed.getByRole('heading', { name: fixtures.magnet.name })).toBeVisible({ timeout: 40_000 })
    for (const filename of ['long-original.bin', 'extra-original.bin']) {
      const pending = page.waitForEvent('download')
      await completed.getByRole('button', { name: new RegExp(`Download .*?${filename}`) }).click()
      const received = await pending
      expect(received.suggestedFilename()).toBe(filename)
      await received.saveAs(join(fixturePath, filename))
      expect(await digest(join(fixturePath, filename)))
        .toBe(await digest(join(fixtures.magnet.seed, filename)))
    }

    const mobile = await browser.newPage({ viewport: { width: 375, height: 812 }, isMobile: true, hasTouch: true })
    try {
      await mobile.goto(page.url())
      await expect(mobile.getByRole('status')).toHaveText('Engine connected')
      await expect(mobile.getByRole('heading', { name: fixtures.magnet.name })).toHaveCount(0)
      expect(await mobile.evaluate(() => document.documentElement.scrollWidth)).toBe(375)
      await mobile.getByRole('tab', { name: 'Torrent File' }).tap()
      await expect(mobile.getByRole('button', { name: /browse files/i })).toBeVisible()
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
    await seedClosed
    await rm(fixturePath, { recursive: true, force: true, maxRetries: 3 })
  }
})
