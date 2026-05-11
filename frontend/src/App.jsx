import { useState } from 'react'
import Chat from './Chat.jsx'
import Tools from './Tools.jsx'
import Experiments from './Experiments.jsx'

const TABS = [
  { id: 'chat',    label: 'Chat',         icon: '⚡' },
  { id: 'tools',   label: 'Tools',        icon: '⚙'  },
  { id: 'experiments', label: 'Experiments', icon: '∑' },
]

export default function App() {
  const [view, setView] = useState('chat')

  return (
    <div className="app">
      <header className="header">
        <div className="header-brand">
          <span className="brand-name">LLM Inference Engine</span>
          <span className="brand-sub">
            Adaptive routing and experiment tooling for multi-replica LLM serving
          </span>
        </div>
        <nav className="header-tabs">
          {TABS.map(t => (
            <button
              key={t.id}
              className={`tab-btn${view === t.id ? ' active' : ''}`}
              onClick={() => setView(t.id)}
            >
              {t.icon} {t.label}
            </button>
          ))}
        </nav>
      </header>

      <div id="view-chat"    className={`view${view === 'chat'    ? ' active' : ''}`}><Chat /></div>
      <div id="view-tools"   className={`view${view === 'tools'   ? ' active' : ''}`}><Tools /></div>
      <div id="view-experiments" className={`view${view === 'experiments' ? ' active' : ''}`}><Experiments /></div>
    </div>
  )
}
