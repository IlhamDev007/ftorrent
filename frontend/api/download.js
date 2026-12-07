import { getAndroidRelease } from './android-release.js'

export default async function handler(request, response) {
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    response.setHeader('Allow', 'GET, HEAD')
    return response.status(405).end()
  }

  try {
    const { url } = await getAndroidRelease()
    response.setHeader('Location', url)
    response.setHeader('Cache-Control', 'public, max-age=0, must-revalidate')
    response.setHeader('Vercel-CDN-Cache-Control', 'public, s-maxage=60')
    return response.status(302).end()
  } catch {
    response.setHeader('Cache-Control', 'no-store')
    return response.status(503).end()
  }
}