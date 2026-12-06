export interface TorrentFile {
  index: number
  path: string
  size: number
}

export type Phase = 'metadata' | 'selecting' | 'preparing' | 'checking' | 'waiting'
  | 'downloading' | 'paused' | 'completed' | 'cancelled' | 'error'

export interface Transfer {
  id: string
  name: string
  status: Phase
  error: string | null
  total: number
  received: number
  progress: number
  peers: number
  downloadRate: number
  uploadRate: number
  eta: number | null
  files: TorrentFile[]
}

export type Action = 'pause' | 'resume' | 'cancel'

const base = (import.meta.env.VITE_API_BASE || '').replace(/\/$/, '')
const sessionKey = 'ftorrent-session'
let pendingSession: Promise<string> | undefined

function endpoint(path: string) {
  return `${base}/api${path}`
}

async function send<T>(path: string, init: RequestInit, token?: string): Promise<T> {
  const headers = new Headers(init.headers)
  headers.set('X-Ftorrent-Client', 'web')
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const response = await fetch(endpoint(path), { ...init, headers })
  if (!response.ok) {
    if (response.status === 401 && token) forgetSession(token)
    const body = await response.json().catch(() => ({}))
    throw new Error(typeof body.detail === 'string' ? body.detail : `Request failed (${response.status}).`)
  }
  if (response.status === 204) return undefined as T
  return response.json()
}

function forgetSession(token: string) {
  if (sessionStorage.getItem(sessionKey) === token) sessionStorage.removeItem(sessionKey)
}

function getSession() {
  const previous = sessionStorage.getItem(sessionKey)
  if (previous) return Promise.resolve(previous)
  pendingSession ??= send<{ token: string }>('/session', { method: 'POST' })
    .then(({ token }) => {
      sessionStorage.setItem(sessionKey, token)
      return token
    })
    .finally(() => { pendingSession = undefined })
  return pendingSession
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  return send<T>(path, init, await getSession())
}

export const api = {
  add: (source: 'magnet' | 'url' | 'file', value: string | File) => request<Transfer>('/transfers', {
    method: 'POST',
    headers: { 'Content-Type': source === 'file' ? 'application/octet-stream' : 'application/json' },
    body: typeof value === 'string' ? JSON.stringify({ source, value }) : value,
  }),
  select: (id: string, indices: number[]) => request<Transfer>(`/transfers/${id}/selection`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ indices }),
  }),
  action: (id: string, action: Action) =>
    request<Transfer>(`/transfers/${id}/actions/${action}`, { method: 'POST' }),
  dismiss: (id: string) => request<void>(`/transfers/${id}`, { method: 'DELETE' }),
  inspect: (id: string, index: number) =>
    request<{ preview: string | null; coverage: number | null }>(`/transfers/${id}/files/${index}`),
  download: async (id: string, index: number) => {
    const { ticket } = await request<{ ticket: string }>(`/transfers/${id}/files/${index}/ticket`, { method: 'POST' })
    const url = new URL(endpoint(`/download/${id}/${index}`), window.location.href)
    url.searchParams.set('ticket', ticket)
    const link = document.createElement('a')
    link.href = url.href
    link.rel = 'noreferrer'
    document.body.append(link)
    link.click()
    link.remove()
  },
  connect: async () => {
    const token = await getSession()
    const url = new URL(endpoint('/live'), window.location.href)
    url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
    return { socket: new WebSocket(url), token }
  },
  forgetSession,
}
