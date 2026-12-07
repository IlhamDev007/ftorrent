import assert from 'node:assert/strict'
import { test } from 'node:test'
import { getAndroidRelease } from '../api/android-release.js'

function upstream(version, editRelease = () => {}, editMetadata = () => {}) {
  const tag = `android-v${version}`
  const filename = `Ftorrent-${version}.apk`
  const base = `https://github.com/IlhamDev007/ftorrent/releases/download/${tag}/`
  const sha256 = 'a'.repeat(64)
  const metadataName = 'ftorrent-android-release.json'
  const release = { tag_name: tag, draft: false, prerelease: false, assets: [
    { name: filename, size: 66000000, digest: `sha256:${sha256}` },
    { name: metadataName, size: 500 },
    { name: `${filename}.sha256`, size: 86 },
  ].map((asset) => ({ ...asset, state: 'uploaded', browser_download_url: base + asset.name })) }
  const metadata = { schema: 1, applicationId: 'com.ftorrent.android', versionName: version,
    versionCode: 3, apkFilename: filename, sha256 }
  editRelease(release)
  editMetadata(metadata)
  const fetcher = async (url) => {
    if (url === 'https://api.github.com/repos/IlhamDev007/ftorrent/releases/latest') return new globalThis.Response(JSON.stringify(release))
    assert.equal(url, base + metadataName)
    return new globalThis.Response(JSON.stringify(metadata))
  }
  return { fetcher, url: base + filename }
}

test('serves the current stable APK and automatically follows a new version', async () => {
  for (const version of ['1.1.1', '1.2.0']) {
    const { fetcher, url } = upstream(version)
    assert.deepEqual(await getAndroidRelease(fetcher), { version, url, size: 66000000 })
  }
})

test('rejects drafts, prereleases, and unsafe or incomplete assets', async () => {
  for (const edit of [
    (release) => { release.draft = true },
    (release) => { release.prerelease = true },
    (release) => { release.assets.pop() },
    (release) => { release.assets[0].browser_download_url = 'https://example.com/ftorrent.apk' },
  ]) await assert.rejects(getAndroidRelease(upstream('1.1.1', edit).fetcher))
})

test('rejects incorrect application metadata and GitHub digest mismatches', async () => {
  for (const edit of [
    (metadata) => { metadata.applicationId = 'com.example.android' },
    (metadata) => { metadata.sha256 = 'b'.repeat(64) },
  ]) await assert.rejects(getAndroidRelease(upstream('1.1.1', undefined, edit).fetcher), /Invalid release metadata/)
})