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
  destination: string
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

export interface FolderListing {
  path: string
  parent: string | null
  folders: { name: string; path: string }[]
  drives: string[]
}

export type Action = 'pause' | 'resume' | 'cancel'

const base = (import.meta.env.VITE_API_BASE || '').replace(/\/$/, '')

function endpoint(path: string) {
  return `${base}/api${path}`
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  headers.set('X-Ftorrent-Client', 'web')
  const response = await fetch(endpoint(path), { ...init, headers })
  if (!response.ok) {
    const body = await response.json().catch(() => ({}))
    throw new Error(typeof body.detail === 'string' ? body.detail : `Request failed (${response.status}).`)
  }
  if (response.status === 204) return undefined as T
  return response.json()
}

export const api = {
  config: () => request<{ destination: string }>('/config'),
  folders: (path: string, signal: AbortSignal) =>
    request<FolderListing>(`/folders?${new URLSearchParams({ path })}`, { signal }),
  add: (data: FormData) => request<Transfer>('/transfers', { method: 'POST', body: data }),
  select: (id: string, indices: number[]) => request<Transfer>(`/transfers/${id}/selection`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ indices }),
  }),
  action: (id: string, action: Action) =>
    request<Transfer>(`/transfers/${id}/actions/${action}`, { method: 'POST' }),
  dismiss: (id: string) => request<void>(`/transfers/${id}`, { method: 'DELETE' }),
  openFolder: (id: string) => request<void>(`/transfers/${id}/open-folder`, { method: 'POST' }),
  inspect: (id: string, index: number) =>
    request<{ preview: string | null; coverage: number | null }>(`/transfers/${id}/files/${index}`),
  connect: () => {
    const url = new URL(endpoint('/live'), window.location.href)
    url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
    return new WebSocket(url)
  },
}
