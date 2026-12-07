interface AndroidInterface {
  request(id: number, operation: string, body: string): void
  snapshot(): string
  updateSnapshot?(): string
}

type Reply = { value?: unknown; error?: string }

declare global {
  interface Window {
    FtorrentAndroid?: AndroidInterface
    ftorrentAndroidReply?: (id: number, reply: Reply) => void
  }
}

const bridge = window.FtorrentAndroid
let nextId = 0
const pending = new Map<number, (reply: Reply) => void>()

if (bridge) {
  window.ftorrentAndroidReply = (id, reply) => {
    const complete = pending.get(id)
    pending.delete(id)
    complete?.(reply)
  }
}

export const android = bridge ? {
  request<T>(operation: string, body: object = {}): Promise<T> {
    return new Promise((resolve, reject) => {
      const id = ++nextId
      pending.set(id, (reply) => {
        if (reply.error) reject(new Error(reply.error))
        else resolve(reply.value as T)
      })
      try {
        bridge.request(id, operation, JSON.stringify(body))
      } catch (error) {
        pending.delete(id)
        reject(error)
      }
    })
  },
  snapshot<T>() {
    return JSON.parse(bridge.snapshot()) as T
  },
  updateSnapshot<T>() {
    return bridge.updateSnapshot ? JSON.parse(bridge.updateSnapshot()) as T : undefined
  },
} : undefined

export async function torrentFileBase64(file: File) {
  if (file.size > 16 * 1024 * 1024) throw new Error('The .torrent file exceeds the 16 MiB limit.')
  const bytes = new Uint8Array(await file.arrayBuffer())
  const chunks = []
  for (let offset = 0; offset < bytes.length; offset += 16384) {
    chunks.push(String.fromCharCode(...bytes.subarray(offset, offset + 16384)))
  }
  return btoa(chunks.join(''))
}
