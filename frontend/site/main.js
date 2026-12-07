import '@fontsource-variable/inter/wght.css'
import '@fontsource-variable/space-grotesk/wght.css'
import './styles.css'

const download = globalThis.document.querySelector('#download')
const details = globalThis.document.querySelector('#release-details')
const versionPattern = /^\d+\.\d+\.\d+$/

async function showRelease() {
  try {
    const response = await globalThis.fetch('/api/android-release', { signal: globalThis.AbortSignal.timeout(16_000) })
    if (!response.ok) throw new Error('Release unavailable')
    const { version, size, url } = await response.json()
    const expected = `https://github.com/IlhamDev007/ftorrent/releases/download/android-v${version}/Ftorrent-${version}.apk`
    if (!versionPattern.test(version) || !Number.isSafeInteger(size) || size <= 0 || url !== expected) {
      throw new Error('Invalid release')
    }
    const sizeLabel = new Intl.NumberFormat(undefined, { maximumFractionDigits: 1 }).format(size / 1024 ** 2)
    download.href = url
    download.removeAttribute('aria-disabled')
    details.textContent = `Version ${version} · ${sizeLabel} MiB`
  } catch {
    details.textContent = 'The APK is temporarily unavailable.'
  }
}

void showRelease()