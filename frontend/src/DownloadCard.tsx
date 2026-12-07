import { motion } from 'motion/react'
import {
  ArrowDown, ArrowDownToLine, ArrowUp, Check, ChevronDown, Clock3, Folders, ListChecks, LoaderCircle, Pause, Play, Users, X,
} from 'lucide-react'
import type { Action, Phase, Transfer } from './api'
import { android } from './androidBridge'
import { ErrorMessage, FileIcon, formatBytes, formatEta } from './ui'

const statusLabels: Record<Phase, string> = {
  metadata: 'Finding metadata',
  selecting: 'Select files',
  preparing: 'Preparing',
  checking: 'Checking files',
  waiting: 'Waiting for peers',
  downloading: 'Downloading',
  paused: 'Paused',
  saving: 'Saving files',
  completed: 'Completed',
  cancelled: 'Cancelled',
  error: 'Failed',
}

export function DownloadCard({ job, busy, onAction, onSelect, onDismiss, onDownload }: {
  job: Transfer
  busy: boolean
  onAction: (action: Action) => void
  onSelect: () => void
  onDismiss: () => void
  onDownload: (index: number) => void
}) {
  const done = job.status === 'completed'
  const closed = job.status === 'cancelled' || job.status === 'error'
  const pauseable = ['waiting', 'checking', 'downloading'].includes(job.status)
  const showProgress = job.files.length > 0 && job.status !== 'selecting'
  const name = showProgress && job.files.length === 1 ? job.files[0].path.split('/').at(-1)! : job.name

  return <motion.article layout="position" initial={{ opacity: 0, y: 6 }} animate={{ opacity: 1, y: 0 }}
    transition={{ duration: 0.2 }} className={`download-card ${done ? 'download-completed' : ''}`}>
    <div className="download-heading">
      <div className={`file-badge ${done ? 'file-badge-done' : ''}`}>
        {job.files.length > 1 ? <Folders size={21} /> : <FileIcon name={name} size={21} />}
      </div>
      <div className="download-title">
        <h3>{name}</h3>
        {showProgress && <p>{formatBytes(job.total)}</p>}
        {job.status === 'selecting' && <p>{job.files.length} files</p>}
      </div>
      <span className={`transfer-status status-${job.status}`}>
        {job.status === 'metadata' ? <LoaderCircle size={13} className="spin" /> : done ? <Check size={13} /> : <span />}
        {statusLabels[job.status]}
      </span>
    </div>

    {job.error && <ErrorMessage message={job.error} />}
    {showProgress && <div className="transfer-progress">
      <div className="progress-caption"><span>{formatBytes(job.received)} / {formatBytes(job.total)}</span>
        <strong>{Number(job.progress.toFixed(1))}%</strong></div>
      <div className="progress-track" role="progressbar" aria-label={`Progress for ${name}`}
        aria-valuemin={0} aria-valuemax={100} aria-valuenow={Number(job.progress.toFixed(1))}>
        <div className="progress-fill" style={{ width: `${job.progress}%` }} />
      </div>
    </div>}

    {(!closed || job.files.length > 0) && <div className="download-bottom">
      {!closed && <div className="transfer-metrics">
        <span title="Download speed"><ArrowDown size={15} /><b>{formatBytes(job.downloadRate)}/s</b></span>
        <span title="Upload speed"><ArrowUp size={15} />{formatBytes(job.uploadRate)}/s</span>
        <span title="Connected peers"><Users size={15} />{job.peers} {job.peers === 1 ? 'peer' : 'peers'}</span>
        <span title="Estimated time remaining"><Clock3 size={15} />{formatEta(job.eta)}</span>
      </div>}
      {showProgress && <details className="download-details">
        <summary>Files <ChevronDown size={14} /></summary>
        <ul>{job.files.map((file) => <li key={file.index}>{file.path}</li>)}</ul>
      </details>}
    </div>}

    <div className="download-actions">
      {job.status === 'selecting' && <button className="button primary compact" onClick={onSelect}>
        <ListChecks size={16} />Select files</button>}
      {pauseable && <button className="button secondary compact" disabled={busy} onClick={() => onAction('pause')}>
        <Pause size={15} />Pause</button>}
      {job.status === 'paused' && <button className="button primary compact" disabled={busy} onClick={() => onAction('resume')}>
        <Play size={15} />Resume</button>}
      {android && job.status === 'error' && <button className="button primary compact" disabled={busy}
        onClick={() => onAction('retry')}><Play size={15} />Retry</button>}
      {!done && !closed && job.status !== 'saving' && <button className="button quiet compact" disabled={busy} onClick={() => onAction('cancel')}>
        <X size={16} />Cancel</button>}
      {done && job.files.length === 1 && <button className="button primary compact" disabled={busy}
        onClick={() => onDownload(job.files[0].index)}>
        <ArrowDownToLine size={16} />{android ? 'Open file' : 'Download file'}</button>}
      {(done || closed) && <button className="button quiet compact" disabled={busy} onClick={onDismiss}>
        <X size={16} />Dismiss</button>}
    </div>
    {done && job.files.length > 1 && <ul className="completed-files">
      {job.files.map((file) => <li key={file.index}>
        <span>{file.path}</span>
        <button type="button" className="button secondary compact" disabled={busy}
          aria-label={`${android ? 'Open' : 'Download'} ${file.path}`} onClick={() => onDownload(file.index)}>
          <ArrowDownToLine size={16} />{android ? 'Open' : 'Download'}
        </button>
      </li>)}
    </ul>}
  </motion.article>
}
