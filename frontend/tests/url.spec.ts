import { expect, test } from '@playwright/test'

test('phone layouts keep the source tabs and dialogs usable', async ({ browser }, testInfo) => {
  const mobile = await browser.newContext({ viewport: { width: 320, height: 568 }, isMobile: true, hasTouch: true })
  const page = await mobile.newPage()
  const official = process.env.FTORRENT_PUBLIC_TEST_URL
  try {
    await page.goto(test.info().project.use.baseURL!)
    await expect(page.getByRole('status')).toHaveText('Engine connected')
    const magnetTab = page.getByRole('tab', { name: 'Magnet Link' })
    const urlTab = page.getByRole('tab', { name: 'Torrent URL' })
    await magnetTab.focus()
    await page.keyboard.press('End')
    await expect(urlTab).toBeFocused()
    await expect(urlTab).toHaveAttribute('aria-selected', 'true')
    const input = page.getByRole('textbox', { name: 'Torrent URL', exact: true })
    await mobile.grantPermissions(['clipboard-read', 'clipboard-write'])
    const privateUrl = 'http://127.0.0.1/download?id=1'
    await page.evaluate((value) => navigator.clipboard.writeText(value), privateUrl)
    await page.getByRole('button', { name: 'Paste', exact: true }).click()
    await expect(input).toHaveValue(privateUrl)
    await page.getByRole('button', { name: 'Load Torrent' }).click()
    await expect(page.getByRole('alert')).toHaveText(/public Internet/)
    await page.getByRole('button', { name: 'Clear torrent URL' }).click()
    await expect(input).toHaveValue('')
    await expect(page.getByRole('alert')).toHaveCount(0)
    for (const viewport of [{ width: 320, height: 568 }, { width: 375, height: 812 }, { width: 430, height: 932 },
      { width: 844, height: 390 }]) {
      await page.setViewportSize(viewport)
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(viewport.width)
      for (const tab of await page.getByRole('tab').all()) {
        const box = (await tab.boundingBox())!
        expect(box.x).toBeGreaterThanOrEqual(0)
        expect(box.x + box.width).toBeLessThanOrEqual(viewport.width)
        if (viewport.width <= 430) expect(box.height).toBeGreaterThanOrEqual(44)
      }
      await page.getByRole('button', { name: 'Browse', exact: true }).tap()
      const folder = page.getByRole('dialog', { name: 'Choose a destination' })
      const choose = folder.getByRole('button', { name: 'Use this folder' })
      await expect(choose).toBeEnabled()
      await expect(choose).toBeInViewport({ ratio: 1 })
      await folder.getByRole('button', { name: 'Close dialog' }).tap()
    }

    await page.setViewportSize({ width: 320, height: 568 })
    await page.screenshot({ path: testInfo.outputPath('phone-320.png'), fullPage: true })

    if (official) {
      await input.fill(official)
      await page.getByRole('button', { name: 'Load Torrent' }).click()
      const selection = page.getByRole('dialog', { name: 'Select torrent files' })
      await expect(selection.getByRole('checkbox', { name: /ubuntu.*\.iso/i })).toBeVisible({ timeout: 25_000 })
      await expect(selection.getByRole('button', { name: 'Download selected' })).toBeInViewport({ ratio: 1 })
      await selection.getByRole('button', { name: 'Back' }).tap()
      const pending = page.getByRole('article').filter({ has: page.getByRole('heading', { name: /ubuntu.*\.iso/i }) })
      await pending.getByRole('button', { name: 'Cancel' }).click()
      await pending.getByRole('button', { name: 'Dismiss' }).click()
      await expect(pending).toHaveCount(0)
    }
  } finally {
    await mobile.close()
  }
})
