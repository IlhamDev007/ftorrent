import { useEffect, useRef } from 'react'
import type { ReactNode } from 'react'
import { Archive, CircleAlert, File, FileAudio, FileCode, FileImage, FileText, FileVideo, X } from 'lucide-react'

export function formatBytes(bytes: number) {
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB']
  let exponent = 0
  while (bytes >= 1024 && exponent < units.length - 1) {
    bytes /= 1024
    exponent += 1
  }
  return `${bytes.toFixed(exponent && bytes < 100 ? 1 : 0)} ${units[exponent]}`
}

export function formatEta(seconds: number | null) {
  if (seconds === null) return '—'
  if (seconds < 60) return `${seconds}s`
  const minutes = Math.ceil(seconds / 60)
  if (minutes < 60) return `${minutes}m`
  const hours = Math.floor(minutes / 60)
  return hours < 24 ? `${hours}h ${minutes % 60}m` : `${Math.floor(hours / 24)}d ${hours % 24}h`
}

export function errorText(error: unknown) {
  return error instanceof Error ? error.message : 'The operation could not be completed.'
}

export function FileIcon({ name, size = 18 }: { name: string; size?: number }) {
  const extension = name.split('.').at(-1)?.toLowerCase() || ''
  const types = [
    [FileVideo, /^(mp4|mkv|avi|mov|webm)$/],
    [FileAudio, /^(mp3|flac|ogg|wav|m4a)$/],
    [FileImage, /^(png|jpg|jpeg|webp|gif|svg)$/],
    [Archive, /^(zip|rar|7z|gz|tar|iso|torrent)$/],
    [FileText, /^(txt|md|pdf|docx|epub|csv)$/],
    [FileCode, /^(ts|js|py|json|html|xml)$/],
  ] as const
  const Icon = types.find(([, pattern]) => pattern.test(extension))?.[0] ?? File
  return <Icon size={size} aria-hidden="true" />
}

export function ErrorMessage({ message }: { message: string }) {
  return <div className="error-message" role="alert"><CircleAlert size={16} />{message}</div>
}

export function Modal({ title, onClose, children, className = '', artwork, showClose = true }: {
  title: string; onClose: () => void; children: ReactNode; className?: string
  artwork?: ReactNode; showClose?: boolean
}) {
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const dialog = ref.current
    dialog?.showModal()
    return () => dialog?.close()
  }, [])
  return (
    <dialog ref={ref} className={`modal ${className}`} aria-label={title}
      onCancel={(event) => { event.preventDefault(); onClose() }}
      onClick={(event) => { if (event.target === event.currentTarget) onClose() }}>
      <div className="modal-content">
        <div className="modal-header">
          {artwork}
          <h2>{title}</h2>
          {showClose && <button type="button" className="icon-button" aria-label="Close dialog" onClick={onClose}><X size={20} /></button>}
        </div>
        {children}
      </div>
    </dialog>
  )
}
