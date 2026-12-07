import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import '@fontsource-variable/inter/wght.css'
import '@fontsource-variable/space-grotesk/wght.css'
import './styles.css'
import './android.css'
import App from './App'
import { android } from './androidBridge'

if (android) document.documentElement.classList.add('android-app')

createRoot(document.getElementById('root')!).render(
  <StrictMode><App /></StrictMode>,
)
