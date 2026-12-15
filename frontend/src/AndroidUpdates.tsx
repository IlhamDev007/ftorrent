import { useEffect, useRef, useState } from 'react'
import { LoaderCircle, Settings } from 'lucide-react'
import { android } from './androidBridge'
import { ErrorMessage, Modal } from './ui'

interface UpdateState {
  version: string
  phase: 'idle' | 'current' | 'available' | 'downloading' | 'ready' | 'error'
  message: string | null
  received: number
  deferred: boolean
  release: { version: string; size: number } | null
}

export function AndroidUpdates({ selectingFiles }: { selectingFiles: boolean }) {
  const [state, setState] = useState<UpdateState>()
  const [settings, setSettings] = useState(false)
  const [actionError, setActionError] = useState('')
  const [pending, setPending] = useState(false)
  const autoInstall = useRef(false)
  const ready = state?.phase === 'ready'

  useEffect(() => {
    const bridge = android
    if (!bridge) return
    const sync = () => setState(bridge.updateSnapshot<UpdateState>())
    sync()
    const timer = window.setInterval(sync, 600)
    return () => window.clearInterval(timer)
  }, [])

  useEffect(() => {
    if (!ready || !autoInstall.current || selectingFiles) return
    autoInstall.current = false
    void android?.request('updateInstall').catch((error: unknown) => {
      setActionError(error instanceof Error ? error.message : 'Could not open the installer.')
    })
  }, [ready, selectingFiles])

  async function command(name: 'updateLater' | 'updateDownload' | 'updateInstall') {
    if (!android) return
    setActionError('')
    setPending(true)
    try {
      await android.request(name)
      setState(android.updateSnapshot<UpdateState>())
    } catch (error) {
      setActionError(error instanceof Error ? error.message : 'Could not complete the update.')
    } finally {
      setPending(false)
    }
  }

  function later() {
    autoInstall.current = false
    void command('updateLater')
  }

  const release = state?.release
  const downloading = state?.phase === 'downloading'
  const progress = state && release ? Math.min(100, Math.floor(state.received / release.size * 100)) : 0
  const error = actionError || state?.message
  const transfer = <>
    {(downloading || ready) && <div className="transfer-progress">
      <div className="progress-caption"><span>{ready ? 'Ready to install' : 'Downloading update'}</span><strong>{progress}%</strong></div>
      <div className="progress-track" role="progressbar" aria-label="Update download" aria-valuenow={progress}
        aria-valuemin={0} aria-valuemax={100}><div className="progress-fill" style={{ width: `${progress}%` }} /></div>
    </div>}
    {error && <ErrorMessage message={error} />}
  </>
  const updateButton = <button type="button" className="button primary" disabled={downloading || pending}
    onClick={() => {
      autoInstall.current = !ready
      void command(ready ? 'updateInstall' : 'updateDownload')
    }}>
    {downloading && <LoaderCircle className="spin" size={16} />}
    {ready ? 'Install update' : downloading ? 'Downloading' : 'Update Now'}
  </button>

  return <>
    <button type="button" className="icon-button android-settings-trigger"
      aria-label={release ? 'Settings, update available' : 'Settings'} onClick={() => setSettings(true)}>
      <Settings size={22} />
      {release && <span className="android-update-dot" aria-hidden="true" />}
    </button>
    {!selectingFiles && settings && <Modal title="Settings" className="android-settings" onClose={() => setSettings(false)}>
      <div className="modal-body version-row"><span>App Version</span><strong>{state?.version}</strong></div>
      {release && <section className="modal-body settings-update" aria-labelledby="settings-update-title">
        <div className="settings-update-heading">
          <h3 id="settings-update-title">Update Available</h3>
          <strong>{release.version}</strong>
        </div>
        {transfer}
        {updateButton}
      </section>}
    </Modal>}
    {!selectingFiles && !settings && release && !state.deferred && <Modal title="Update Available"
      className="android-update" showClose={false} onClose={later}
      artwork={<img src="/ftorrent.svg" alt="Ftorrent" className="update-logo" />}>
      <div className="modal-body">
        <p className="update-version">{release.version}</p>
        {transfer}
      </div>
      <div className="modal-footer">
        <button type="button" className="button secondary" disabled={pending} onClick={later}>Later</button>
        {updateButton}
      </div>
    </Modal>}
  </>
}
