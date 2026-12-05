import { useEffect, useRef, useState } from 'react'
import { ArrowDownToLine, ArrowUp, ChevronRight, Folder, FolderOpen, HardDrive, Info, LoaderCircle } from 'lucide-react'
import { api } from './api'
import type { FolderListing, TorrentFile, Transfer } from './api'
import { ErrorMessage, FileIcon, Modal, errorText, formatBytes } from './ui'

export function FolderDialog({ initial, onClose, onChoose }: {
  initial: string; onClose: () => void; onChoose: (path: string) => void
}) {
  const [path, setPath] = useState(initial)
  const [listing, setListing] = useState<FolderListing>()
  const [error, setError] = useState('')
  useEffect(() => {
    const controller = new AbortController()
    api.folders(path, controller.signal).then(setListing).catch((failure) => {
      if (!controller.signal.aborted) setError(errorText(failure))
    })
    return () => controller.abort()
  }, [path])

  function navigate(next: string) {
    if (next === path) return
    setError('')
    setListing(undefined)
    setPath(next)
  }

  return <Modal title="Choose a destination" onClose={onClose}>
    <div className="modal-body">
      <p className="muted">Browse folders on this computer.</p>
      {error && <ErrorMessage message={error} />}
      {!listing && !error && <p className="inline-status"><LoaderCircle className="spin" size={16} />Loading folders</p>}
      {listing && <>
        <div className="drive-list">
          {listing.drives.map((drive) => <button className="button secondary compact" key={drive}
            onClick={() => navigate(drive)}><HardDrive size={15} />{drive}</button>)}
        </div>
        <div className="folder-location">
          <button className="icon-button" disabled={!listing.parent} aria-label="Go to parent folder"
            onClick={() => listing.parent && navigate(listing.parent)}><ArrowUp size={17} /></button>
          <span title={listing.path}>{listing.path}</span>
        </div>
        <div className="folder-list">
          {listing.folders.map((folder) => <button key={folder.path} onClick={() => navigate(folder.path)}>
            <Folder size={17} /><span>{folder.name}</span><ChevronRight size={15} />
          </button>)}
          {!listing.folders.length && <p className="muted folder-empty">No subfolders</p>}
        </div>
      </>}
    </div>
    <div className="modal-footer">
      <button className="button secondary" onClick={onClose}>Back</button>
      <button className="button primary" disabled={!listing}
        onClick={() => listing && onChoose(listing.path)}><FolderOpen size={17} />Use this folder</button>
    </div>
  </Modal>
}

interface FileTree {
  folders: Map<string, FileTree>
  files: TorrentFile[]
  indices: number[]
}

function createTree(files: TorrentFile[]) {
  const root: FileTree = { folders: new Map(), files: [], indices: [] }
  for (const file of files) {
    let node = root
    node.indices.push(file.index)
    for (const part of file.path.split('/').slice(0, -1)) {
      let child = node.folders.get(part)
      if (!child) {
        child = { folders: new Map(), files: [], indices: [] }
        node.folders.set(part, child)
      }
      child.indices.push(file.index)
      node = child
    }
    node.files.push(file)
  }
  return root
}

function FileCheckbox({ indices, selected, toggle, label }: {
  indices: number[]; selected: Set<number>; toggle: (indices: number[]) => void; label: string
}) {
  const input = useRef<HTMLInputElement>(null)
  const checked = indices.every((index) => selected.has(index))
  const mixed = !checked && indices.some((index) => selected.has(index))
  useEffect(() => { if (input.current) input.current.indeterminate = mixed }, [mixed])
  return <input ref={input} type="checkbox" checked={checked} aria-label={label} onChange={() => toggle(indices)} />
}

function TreeRows({ node, selected, toggle, inspect }: {
  node: FileTree; selected: Set<number>; toggle: (indices: number[]) => void; inspect: (file: TorrentFile) => void
}) {
  return <>
    {[...node.folders].map(([folder, child]) => <div key={folder}>
      <label className="file-row folder-row">
        <FileCheckbox indices={child.indices} selected={selected} toggle={toggle} label={`Select folder ${folder}`} />
        <Folder size={17} /><span>{folder}</span>
      </label>
      <div className="file-children"><TreeRows node={child} selected={selected} toggle={toggle} inspect={inspect} /></div>
    </div>)}
    {node.files.map((file) => <div className="file-row" key={file.index}>
      <label className="file-select">
        <FileCheckbox indices={[file.index]} selected={selected} toggle={toggle} label={`Select ${file.path}`} />
        <FileIcon name={file.path} size={16} />
        <span title={file.path}>{file.path.split('/').at(-1)}</span><small>{formatBytes(file.size)}</small>
      </label>
      <button className="icon-button" aria-label={`Inspect ${file.path}`} onClick={() => inspect(file)}><Info size={16} /></button>
    </div>)}
  </>
}

export function SelectionDialog({ job, onClose }: { job: Transfer; onClose: () => void }) {
  const [selected, setSelected] = useState(() => new Set(job.files.map((file) => file.index)))
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [inspection, setInspection] = useState<{ path: string; preview: string | null; coverage: number | null }>()
  const inspectionRequest = useRef(0)
  const tree = createTree(job.files)
  const size = job.files.reduce((sum, file) => sum + (selected.has(file.index) ? file.size : 0), 0)

  function toggle(indices: number[]) {
    setSelected((previous) => {
      const next = new Set(previous)
      const clear = indices.every((index) => previous.has(index))
      indices.forEach((index) => { if (clear) next.delete(index); else next.add(index) })
      return next
    })
  }

  async function start() {
    setBusy(true)
    setError('')
    try {
      await api.select(job.id, [...selected])
      onClose()
    } catch (failure) {
      setError(errorText(failure))
    } finally {
      setBusy(false)
    }
  }

  async function inspect(file: TorrentFile) {
    const request = ++inspectionRequest.current
    setError('')
    try {
      const info = await api.inspect(job.id, file.index)
      if (request === inspectionRequest.current) setInspection({ ...info, path: file.path })
    } catch (failure) {
      if (request === inspectionRequest.current) setError(errorText(failure))
    }
  }

  return <Modal title="Select torrent files" onClose={onClose}>
    <div className="modal-body">
      <p className="selection-name">{job.name}</p>
      {error && <ErrorMessage message={error} />}
      <div className="selection-controls">
        <label><FileCheckbox indices={tree.indices} selected={selected} toggle={toggle} label="Select all files" /> All files</label>
        <span>{selected.size} of {job.files.length} selected · {formatBytes(size)}</span>
      </div>
      <div className="file-tree"><TreeRows node={tree} selected={selected} toggle={toggle} inspect={inspect} /></div>
      {inspection && <div className="inspection">
        <strong>{inspection.path}</strong>
        <p>{inspection.coverage === null ? 'Peer coverage unavailable' : `${Math.round(inspection.coverage * 100)}% piece coverage from connected peers`}</p>
        {inspection.preview === null ? <p>No local file data.</p> :
          <><p>First 512 bytes of the local file (hex)</p><pre>{inspection.preview}</pre></>}
      </div>}
    </div>
    <div className="modal-footer">
      <button className="button secondary" onClick={onClose}>Back</button>
      <button className="button primary" disabled={busy || !selected.size} onClick={start}>
        {busy ? <LoaderCircle className="spin" size={17} /> : <ArrowDownToLine size={17} />}
        Download selected
      </button>
    </div>
  </Modal>
}
