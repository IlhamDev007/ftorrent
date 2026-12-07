import { useEffect, useRef, useState } from 'react'
import type { FormEvent, KeyboardEvent, PointerEvent } from 'react'
import { MotionConfig, motion, useMotionValue, useReducedMotion, useSpring } from 'motion/react'
import {
  Activity, ArrowDownToLine, CheckCircle2, Clipboard, CloudUpload, FileUp, FolderOpen, Globe2, Link2, LoaderCircle, X,
} from 'lucide-react'
import { api } from './api'
import type { Transfer } from './api'
import { android } from './androidBridge'
import { AndroidUpdates } from './AndroidUpdates'
import { DownloadCard } from './DownloadCard'
import { SelectionDialog } from './TorrentDialogs'
import { ErrorMessage, errorText } from './ui'

const sourceTabs = [
  { id: 'magnet', label: 'Magnet Link', icon: Link2 },
  { id: 'file', label: 'Torrent File', icon: FileUp },
  { id: 'url', label: 'Torrent URL', icon: Globe2 },
] as const
type Source = typeof sourceTabs[number]['id']
type DeviceDestination = { label: string; custom: boolean }

function Brand() {
  const reduced = useReducedMotion()
  const x = useMotionValue(0)
  const y = useMotionValue(0)
  const rotateX = useSpring(x, { stiffness: 180, damping: 22 })
  const rotateY = useSpring(y, { stiffness: 180, damping: 22 })
  function tilt(event: PointerEvent<HTMLDivElement>) {
    if (reduced || event.pointerType !== 'mouse') return
    const box = event.currentTarget.getBoundingClientRect()
    x.set((0.5 - (event.clientY - box.top) / box.height) * 18)
    y.set(((event.clientX - box.left) / box.width - 0.5) * 20)
  }
  return <div className="brand-panel" aria-hidden="true"
    onPointerMove={tilt} onPointerLeave={() => { x.set(0); y.set(0) }}>
    <div className="brand-grid" />
    <div className="logo-orbit orbit-outer" /><div className="logo-orbit orbit-inner" />
    <div className="orbit-point" />
    <motion.div className="logo-tilt" style={reduced ? undefined : { rotateX, rotateY }}>
      <img className="hero-logo" src="/ftorrent.svg" alt="" />
    </motion.div>
    <div className="logo-platform" />
  </div>
}

export default function App() {
  const [transfers, setTransfers] = useState<Transfer[]>([])
  const [connection, setConnection] = useState<'connecting' | 'online' | 'offline'>('connecting')
  const [source, setSource] = useState<Source>('magnet')
  const [magnet, setMagnet] = useState('')
  const [torrentUrl, setTorrentUrl] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [destination, setDestination] = useState<DeviceDestination>()
  const [dragging, setDragging] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState('')
  const [actionError, setActionError] = useState('')
  const [busy, setBusy] = useState<Set<string>>(new Set())
  const [selectionId, setSelectionId] = useState<string>()
  const fileInput = useRef<HTMLInputElement>(null)
  const linkInput = useRef<HTMLInputElement>(null)
  const tabRefs = useRef<Partial<Record<Source, HTMLButtonElement>>>({})
  const dragDepth = useRef(0)
  const linkValue = source === 'url' ? torrentUrl : magnet
  const setLinkValue = source === 'url' ? setTorrentUrl : setMagnet
  const hasSource = source === 'file' ? file !== null : Boolean(linkValue.trim())

  useEffect(() => {
    const bridge = android
    if (bridge) {
      const update = () => {
        const snapshot = bridge.snapshot<{ ready: boolean; error?: string; transfers: Transfer[]; destination: DeviceDestination }>()
        setTransfers(snapshot.transfers)
        setDestination(snapshot.destination)
        setConnection(snapshot.ready ? 'online' : snapshot.error ? 'offline' : 'connecting')
        if (snapshot.error) setError(snapshot.error)
      }
      update()
      const timer = window.setInterval(update, 650)
      return () => window.clearInterval(timer)
    }
    let disposed = false
    let socket: WebSocket | undefined
    let retry: number
    let delay = 500
    function reconnect() {
      if (disposed) return
      setConnection('offline')
      retry = window.setTimeout(connect, delay)
      delay = Math.min(delay * 2, 5000)
    }
    async function connect() {
      try {
        const { socket: client, token } = await api.connect()
        if (disposed) {
          client.close()
          return
        }
        socket = client
        client.onopen = () => client.send(token)
        client.onmessage = (event) => {
          if (disposed) return
          setTransfers(JSON.parse(event.data) as Transfer[])
          setConnection('online')
          delay = 500
        }
        client.onerror = () => client.close()
        client.onclose = (event) => {
          if (event.code === 4401) api.forgetSession(token)
          reconnect()
        }
      } catch {
        reconnect()
      }
    }
    retry = window.setTimeout(connect, 0)
    return () => {
      disposed = true
      window.clearTimeout(retry)
      if (socket) {
        socket.onclose = null
        socket.onerror = null
        socket.close()
      }
    }
  }, [])

  function acceptFile(candidate?: File) {
    if (!candidate) return
    if (!candidate.name.toLowerCase().endsWith('.torrent')) {
      setError('Choose a .torrent file.')
      return
    }
    setError('')
    setFile(candidate)
  }

  function changeSource(next: Source) {
    setSource(next)
    setError('')
    setDragging(false)
    dragDepth.current = 0
  }

  function navigateTabs(event: KeyboardEvent<HTMLButtonElement>, index: number) {
    const last = sourceTabs.length - 1
    let next: number
    switch (event.key) {
      case 'ArrowLeft': next = index === 0 ? last : index - 1; break
      case 'ArrowRight': next = index === last ? 0 : index + 1; break
      case 'Home': next = 0; break
      case 'End': next = last; break
      default: return
    }
    event.preventDefault()
    const id = sourceTabs[next].id
    changeSource(id)
    tabRefs.current[id]?.focus()
  }

  async function paste() {
    try {
      const value = (android ? await android.request<string>('clipboard') : await navigator.clipboard.readText()).trim()
      if (value) {
        setLinkValue(value)
        setError('')
      }
    } catch {
      linkInput.current?.focus()
      setError('Clipboard access is unavailable. Paste the link into the field.')
    }
  }

  async function chooseDeviceFolder(reset = false) {
    if (!android) return
    try {
      setError('')
      const selected = await android.request<DeviceDestination | null>(reset ? 'resetFolder' : 'chooseFolder')
      if (selected) setDestination(selected)
    } catch (failure) {
      setError(errorText(failure))
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (submitting || connection !== 'online' || !hasSource) return
    setError('')
    setSubmitting(true)
    try {
      const job = await api.add(source, source === 'file' ? file! : linkValue.trim())
      setSelectionId(job.id)
      if (source === 'file') setFile(null)
      else setLinkValue('')
    } catch (failure) {
      setError(errorText(failure))
    } finally {
      setSubmitting(false)
    }
  }

  async function runAction(id: string, action: () => Promise<unknown>) {
    setBusy((current) => new Set(current).add(id))
    setActionError('')
    try {
      await action()
    } catch (failure) {
      setActionError(errorText(failure))
    } finally {
      setBusy((current) => {
        const remaining = new Set(current)
        remaining.delete(id)
        return remaining
      })
    }
  }

  const current = transfers.filter((job) => job.status !== 'completed')
  const completed = transfers.filter((job) => job.status === 'completed')
  const selection = transfers.find((job) => job.id === selectionId && job.status === 'selecting')
  const renderCard = (job: Transfer) => <DownloadCard key={job.id} job={job}
    busy={busy.has(job.id) || connection !== 'online'}
    onAction={(action) => void runAction(job.id, () => api.action(job.id, action))}
    onSelect={() => setSelectionId(job.id)}
    onDismiss={() => void runAction(job.id, () => api.dismiss(job.id))}
    onDownload={(index) => void runAction(job.id, () => api.download(job.id, index))} />

  return <MotionConfig reducedMotion="user">
    <header className="topbar">
      <nav className="site-width flex items-center justify-between" aria-label="Main navigation">
        <a href="#" className="wordmark" aria-label="Ftorrent home"><img src="/ftorrent.svg" alt="" />Ftorrent</a>
        {android ? <AndroidUpdates selectingFiles={Boolean(selection)} /> :
          <div className={`connection ${connection}`} role="status"><span />
            {connection === 'online' ? 'Engine connected' : connection === 'connecting' ? 'Connecting' : 'Server unavailable'}
          </div>}
      </nav>
    </header>

    <motion.main className="site-width page" initial={{ opacity: 0, y: 6 }} animate={{ opacity: 1, y: 0 }}
      transition={{ duration: 0.25 }}>
      {!android && <div className="page-title">
        <h1>Download manager</h1>
        <p>Add a magnet link, torrent file, or direct torrent URL.</p>
      </div>}
      <section className="new-download" aria-labelledby="new-download-title">
        {!android && <Brand />}
        <form className="download-form" onSubmit={submit}>
          <div className="form-title">
            <div><ArrowDownToLine size={22} /></div><h2 id="new-download-title">New download</h2>
          </div>
          <div className="source-tabs" role="tablist" aria-label="Download source">
            {sourceTabs.map(({ id, label, icon: Icon }, index) => <button key={id} type="button" role="tab"
              ref={(node) => { if (node) tabRefs.current[id] = node }}
              id={`source-tab-${id}`} aria-controls={`source-panel-${id}`}
              aria-selected={source === id} tabIndex={source === id ? 0 : -1} disabled={submitting}
              onClick={() => changeSource(id)} onKeyDown={(event) => navigateTabs(event, index)}>
              <Icon size={16} aria-hidden="true" />{label}
            </button>)}
          </div>
          {sourceTabs.filter(({ id }) => id !== source).map(({ id }) =>
            <div key={id} id={`source-panel-${id}`} role="tabpanel" aria-labelledby={`source-tab-${id}`} hidden />)}
          <div className="source-panel" id={`source-panel-${source}`} role="tabpanel"
            aria-labelledby={`source-tab-${source}`}>
            {source === 'file' ? <div className={`drop-target ${dragging ? 'dragging' : ''} ${file ? 'has-file' : ''}`}
              onDragEnter={(event) => { event.preventDefault(); dragDepth.current += 1; setDragging(true) }}
              onDragOver={(event) => { event.preventDefault(); event.dataTransfer.dropEffect = 'copy' }}
              onDragLeave={(event) => { event.preventDefault(); if (--dragDepth.current <= 0) setDragging(false) }}
              onDrop={(event) => {
                event.preventDefault()
                dragDepth.current = 0
                setDragging(false)
                if (submitting) return
                if (event.dataTransfer.files.length > 1) setError('Add one torrent file at a time.')
                else acceptFile(event.dataTransfer.files[0])
              }}>
              <input ref={fileInput} type="file" accept=".torrent" hidden
                onChange={(event) => { acceptFile(event.target.files?.[0]); event.target.value = '' }} />
              <button type="button" className="upload-button" disabled={submitting} onClick={() => fileInput.current?.click()}>
                <CloudUpload size={24} />
                <span>{file ? file.name : android ? 'Choose a .torrent file' : <>Drop a .torrent file here or <b>browse files</b></>}</span>
              </button>
              {file && <button type="button" className="icon-button clear-file" aria-label="Clear torrent file"
                disabled={submitting} onClick={() => { setFile(null); setError('') }}><X size={17} /></button>}
            </div> : <>
              <label className="field-label" htmlFor={source}>{source === 'url' ? 'Torrent URL' : 'Magnet link'}</label>
              <div className="field-shell">
                {source === 'url' ? <Globe2 size={18} /> : <Link2 size={18} />}
                <input key={source} id={source} ref={linkInput} type="text" inputMode={source === 'url' ? 'url' : 'text'}
                  value={linkValue} disabled={submitting} autoCapitalize="none"
                  placeholder={source === 'url' ? 'https://example.com/download?id=…' : 'magnet:?xt=urn:btih:…'}
                  spellCheck={false} onChange={(event) => { setLinkValue(event.target.value); setError('') }} />
                {linkValue && <button type="button" className="icon-button" disabled={submitting}
                  aria-label={source === 'url' ? 'Clear torrent URL' : 'Clear magnet link'}
                  onClick={() => { setLinkValue(''); setError(''); linkInput.current?.focus() }}><X size={16} /></button>}
                <button type="button" className="button paste-button compact" disabled={submitting} onClick={() => void paste()}>
                  <Clipboard size={15} />Paste
                </button>
              </div>
            </>}
          </div>

          {android && destination && <div className="device-destination">
            <FolderOpen size={18} />
            <span>Save to <strong>{destination.label}</strong></span>
            <button type="button" className="button secondary compact" disabled={submitting}
              onClick={() => void chooseDeviceFolder()}>Choose folder</button>
            {destination.custom && <button type="button" className="button quiet compact" disabled={submitting}
              onClick={() => void chooseDeviceFolder(true)}>Use Downloads</button>}
          </div>}
          {error && <ErrorMessage message={error} />}
          <button type="submit" className="button primary start-button" aria-busy={submitting}
            disabled={submitting || connection !== 'online' || !hasSource}>
            {submitting ? <LoaderCircle size={19} className="spin" /> : <ArrowDownToLine size={19} />}
            {source === 'url' ? (submitting ? 'Loading torrent…' : 'Load Torrent') : 'Start download'}
          </button>
        </form>
      </section>

      {actionError && <ErrorMessage message={actionError} />}
      <section className="queue-section" aria-labelledby="active-title">
        <div className="section-heading"><Activity size={20} /><h2 id="active-title">Active downloads</h2>
          <span className="queue-count">{current.filter((job) => !['cancelled', 'error'].includes(job.status)).length}</span></div>
        <div className="queue">
          {current.length ? current.map(renderCard) : <div className="empty-state">
            <span><ArrowDownToLine size={24} /></span><p>No active downloads</p>
          </div>}
        </div>
      </section>
      <section className="queue-section completed-section" aria-labelledby="completed-title">
        <div className="section-heading"><CheckCircle2 size={20} /><h2 id="completed-title">{android ? 'Completed downloads' : 'Completed this session'}</h2>
          <span className="queue-count">{completed.length}</span></div>
        <div className="queue">
          {completed.length ? completed.map(renderCard) : <div className="empty-state completed-empty">
            <p>No completed downloads yet</p>
          </div>}
        </div>
      </section>
    </motion.main>

    {selection && <SelectionDialog key={selection.id} job={selection} onClose={() => setSelectionId(undefined)} />}
  </MotionConfig>
}
