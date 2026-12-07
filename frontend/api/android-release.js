const repository = 'IlhamDev007/ftorrent'
const latest = `https://api.github.com/repos/${repository}/releases/latest`
const metadataName = 'ftorrent-android-release.json'
const maxApk = 300 * 1024 ** 2
const maxMetadata = 64 * 1024
const hashPattern = /^[a-f\d]{64}$/i

async function readMetadata(response) {
  if (!response.ok || !response.body) throw new Error('Metadata unavailable')
  const reader = response.body.getReader()
  const decoder = new globalThis.TextDecoder()
  let bytes = 0
  let contents = ''
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) return JSON.parse(contents + decoder.decode())
      bytes += value.byteLength
      if (bytes > maxMetadata) throw new Error('Metadata exceeds the size limit')
      contents += decoder.decode(value, { stream: true })
    }
  } finally {
    await reader.cancel()
  }
}

export async function getAndroidRelease(fetcher = globalThis.fetch) {
  const signal = globalThis.AbortSignal.timeout(10_000)
  const releaseResponse = await fetcher(latest, {
    signal,
    headers: {
      Accept: 'application/vnd.github+json',
      'User-Agent': 'Ftorrent-Download',
    },
  })
  if (!releaseResponse.ok) throw new Error('Release unavailable')
  const release = await releaseResponse.json()
  const tag = release.tag_name
  if (release.draft !== false || release.prerelease !== false || typeof tag !== 'string' ||
      !/^android-v\d+\.\d+\.\d+$/.test(tag) || !Array.isArray(release.assets)) {
    throw new Error('No stable Android release')
  }

  const version = tag.slice('android-v'.length)
  const filename = `Ftorrent-${version}.apk`
  const base = `https://github.com/${repository}/releases/download/${tag}/`
  function asset(name) {
    const matches = release.assets.filter((entry) => entry.name === name && entry.state === 'uploaded')
    if (matches.length !== 1 || matches[0].browser_download_url !== base + name ||
        !Number.isSafeInteger(matches[0].size) || matches[0].size <= 0) throw new Error('Missing release asset')
    return matches[0]
  }

  const apk = asset(filename)
  const metadataAsset = asset(metadataName)
  asset(`${filename}.sha256`)
  if (apk.size > maxApk || metadataAsset.size > maxMetadata) throw new Error('Unsupported release size')
  const metadata = await readMetadata(await fetcher(metadataAsset.browser_download_url, { signal }))
  if (metadata.schema !== 1 || metadata.applicationId !== 'com.ftorrent.android' ||
      metadata.versionName !== version || metadata.apkFilename !== filename ||
      !Number.isSafeInteger(metadata.versionCode) || metadata.versionCode <= 0 ||
      typeof metadata.sha256 !== 'string' || !hashPattern.test(metadata.sha256) ||
      (apk.digest && apk.digest.toLowerCase() !== `sha256:${metadata.sha256.toLowerCase()}`)) {
    throw new Error('Invalid release metadata')
  }

  return { version, size: apk.size, url: apk.browser_download_url }
}

export default async function handler(request, response) {
  if (request.method !== 'GET') {
    response.setHeader('Allow', 'GET')
    return response.status(405).end()
  }
  try {
    const release = await getAndroidRelease()
    response.setHeader('Cache-Control', 'public, max-age=60')
    response.setHeader('Vercel-CDN-Cache-Control', 'public, s-maxage=300, stale-while-revalidate=900')
    return response.status(200).json(release)
  } catch {
    response.setHeader('Cache-Control', 'no-store')
    return response.status(503).json({ error: 'Release unavailable' })
  }
}