import { useState, useEffect, useRef, useCallback } from 'react'
import { marked } from 'marked'
const STRATS = [
  { id: 'intelligent',       label: 'Intelligent',       desc: 'Multi-factor EWM scoring' },
  { id: 'cache-affinity',    label: 'Cache Affinity',    desc: 'FNV-1a prefix hash routing' },
  { id: 'least-queue',       label: 'Least Queue',       desc: 'Shortest queue first' },
  { id: 'round-robin',       label: 'Round Robin',       desc: 'Cycle through replicas' },
  { id: 'random',            label: 'Random',            desc: 'Uniform random selection' },
  { id: 'power-of-two',      label: 'Power of Two',      desc: 'Best of two random picks' },
]

const SUGGS = [
  'Explain how KV caching works in transformer inference',
  'What is speculative decoding?',
  'Compare continuous batching vs static batching',
  'How does PagedAttention manage GPU memory?',
]

// Configure marked: no wrapping <p> for inline, safe defaults
marked.setOptions({ breaks: true, gfm: true })

/* ── Replica Health Panel ──────────────────────────────────── */
function ReplicaPanel({ replicas, loading }) {
  if (loading) return (
    <div style={{ padding: '16px 14px', fontSize: '.78rem', color: 'var(--dim)' }}>
      Connecting…
    </div>
  )
  if (!replicas.length) return (
    <div style={{ padding: '16px 14px', fontSize: '.78rem', color: 'var(--dim)' }}>
      No replicas found
    </div>
  )

  return replicas.map(r => {
    const dotCls = r.healthy
      ? (r.queueDepth > 5 ? 'status-dot dot-yellow' : 'status-dot dot-green')
      : 'status-dot dot-red'
    return (
      <div className="rep-card" key={r.id}>
        <div className="rep-name">
          <div className={dotCls} />
          {r.id}
        </div>
        <div className="rep-row">
          <span>EWM Prefill</span>
          <span className="rep-val">{r.ewmPrefillMs ? r.ewmPrefillMs.toFixed(0) + 'ms' : '—'}</span>
        </div>
        <div className="rep-row">
          <span>Active / Queue</span>
          <span className="rep-val">{r.activeRequests ?? 0} / {r.queueDepth ?? 0}</span>
        </div>
        <div className="rep-row">
          <span>Total served</span>
          <span className="rep-val">{r.totalForwarded ?? 0}</span>
        </div>
        <div className="rep-row">
          <span>Cache hits</span>
          <span className="rep-val">{r.cacheHits ?? '—'}</span>
        </div>
      </div>
    )
  })
}

/* ── Session Metrics Panel ─────────────────────────────────── */
function MetricsPanel({ history }) {
  const total  = history.length
  const ok     = history.filter(h => !h.error).length
  const lats   = history.filter(h => h.latencyMs).map(h => h.latencyMs)
  const sorted = [...lats].sort((a, b) => a - b)
  const ttfts  = history.filter(h => h.timeToFirstTokenMs).map(h => h.timeToFirstTokenMs).sort((a, b) => a - b)
  const avgLat = lats.length ? (lats.reduce((a, b) => a + b, 0) / lats.length / 1000).toFixed(1) : '—'
  const pct = (arr, p) => arr.length ? (arr[Math.max(0, Math.floor(arr.length * p) - 1)] / 1000).toFixed(1) + 's' : '—'
  const hits   = history.filter(h => h.cacheHit).length
  const evicts = history.filter(h => h.kvEvicted).length
  const rc     = {}
  history.forEach(h => { if (h.replicaId) rc[h.replicaId] = (rc[h.replicaId] || 0) + 1 })
  const top = Object.entries(rc).sort((a, b) => b[1] - a[1])[0]

  return (
    <>
      <div className="metric-section">
        <div className="metric-title">Session Stats</div>
        <div className="stat-block">
          <div className="stat-label">Success Rate</div>
          <div className="stat-value">{total ? Math.round(ok / total * 100) + '%' : '—'}</div>
          <div className="stat-sub">{total} requests</div>
        </div>
        <div className="stat-block">
          <div className="stat-label">Latency p95</div>
          <div className="stat-value">{pct(sorted, .95)}</div>
          <div className="stat-sub">avg {avgLat}{avgLat !== '—' ? 's' : ''}</div>
        </div>
        <div className="stat-block">
          <div className="stat-label">TTFT p90</div>
          <div className="stat-value">{pct(ttfts, .90)}</div>
          <div className="stat-sub">first token</div>
        </div>
        <div className="stat-block">
          <div className="stat-label">KV Cache Hits</div>
          <div className="stat-value">{hits}</div>
          <div className="stat-sub">{evicts} evictions</div>
        </div>
        {top && (
          <div className="stat-block">
            <div className="stat-label">Top Replica</div>
            <div className="stat-value" style={{ fontSize: '1rem' }}>{top[0]}</div>
            <div className="stat-sub">{top[1]} routed</div>
          </div>
        )}
      </div>
      {history.length > 0 && (
        <div className="metric-section">
          <div className="metric-title">Recent</div>
          <div className="hist-header">
            <span>Replica</span><span>Latency</span><span>Cache</span>
          </div>
          {[...history].reverse().slice(0, 10).map((h, i) => (
            <div className="hist-row" key={i}>
              <span style={{ color: 'var(--indigo-l)', fontFamily: 'JetBrains Mono, monospace', fontSize: '.67rem' }}>
                {h.replicaId || '—'}
              </span>
              <span style={{ color: h.error ? 'var(--red)' : 'var(--green)', fontFamily: 'JetBrains Mono, monospace' }}>
                {h.error ? 'ERR' : h.latencyMs ? (h.latencyMs / 1000).toFixed(1) + 's' : '—'}
              </span>
              <span style={{ color: h.cacheHit ? 'var(--green)' : 'var(--dim)' }}>
                {h.cacheHit !== undefined ? (h.cacheHit ? '✓' : '✗') : '—'}
              </span>
            </div>
          ))}
        </div>
      )}
    </>
  )
}

/* ── Message Bubble ────────────────────────────────────────── */
function Message({ msg }) {
  const isUser = msg.role === 'user'
  const st = STRATS.find(s => s.id === msg.strategy)
  return (
    <div className={`msg${isUser ? ' user' : ''}`}>
      <div className={`avatar avatar-${isUser ? 'user' : 'ai'}`}>{isUser ? 'U' : 'AI'}</div>
      <div className={`bubble${isUser ? ' user-bubble' : ''}`} style={{ maxWidth: '86%' }}>
        {isUser
          ? <span>{msg.content}</span>
          : (
            <div className="md-body">
              <div
                className="md-content"
                dangerouslySetInnerHTML={{ __html: marked.parse(msg.content || '') }}
              />
              {msg.streaming && <span className="cursor" />}
            </div>
          )
        }
        {msg.error && <div className="err-msg">Error: {msg.error}</div>}
        {!isUser && !msg.streaming && msg.replicaId && (
          <div className="msg-meta">
            <span className={`chip ${st?.chip || 'chip-indigo'}`}>{st?.label || msg.strategy}</span>
            <span className="chip chip-green">{msg.replicaId}</span>
            {msg.latencyMs  && <span className="chip chip-yellow">{(msg.latencyMs / 1000).toFixed(1)}s</span>}
            {msg.timeToFirstTokenMs && <span className="chip chip-indigo">TTFT {(msg.timeToFirstTokenMs / 1000).toFixed(1)}s</span>}
            {msg.outputTokens && <span className="chip chip-purple">{msg.outputTokens} tok</span>}
            {msg.cachedTokens > 0 && <span className="chip chip-green">{msg.cachedTokens} cached</span>}
            {msg.kvEvicted && <span className="chip chip-yellow">KV evict</span>}
            {msg.cacheHit !== undefined && (
              <span className={`chip ${msg.cacheHit ? 'chip-green' : 'chip-red'}`}>
                {msg.cacheHit ? 'cache ✓' : 'cache ✗'}
              </span>
            )}
          </div>
        )}
      </div>
    </div>
  )
}

/* ── Chat View ─────────────────────────────────────────────── */
export default function Chat() {
  const [strategy,   setStrategy]   = useState('intelligent')
  const [messages,   setMessages]   = useState([])
  const [input,      setInput]      = useState('')
  const [loading,    setLoading]    = useState(false)
  const [replicas,   setReplicas]   = useState([])
  const [repLoading, setRepLoading] = useState(true)
  const [history,    setHistory]    = useState([])
  const [maxTokens,  setMaxTokens]  = useState(512)

  const endRef = useRef(null)
  const taRef  = useRef(null)

  // Auto-scroll to bottom when messages update
  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: 'smooth' })
  }, [messages])

  // Poll replica health every 5 s
  useEffect(() => {
    const go = () =>
      fetch('/api/v1/replicas')
        .then(r => r.json())
        .then(d => { setReplicas(Array.isArray(d) ? d : []); setRepLoading(false) })
        .catch(() => setRepLoading(false))
    go()
    const t = setInterval(go, 5000)
    return () => clearInterval(t)
  }, [])

  const handleInput = e => {
    setInput(e.target.value)
    const ta = taRef.current
    ta.style.height = 'auto'
    ta.style.height = Math.min(ta.scrollHeight, 120) + 'px'
  }

  // Always use SSE streaming — no toggle
  const send = useCallback(async (txt, currentMessages) => {
    const prompt = txt || input.trim()
    if (!prompt || loading) return
    setInput('')
    if (taRef.current) taRef.current.style.height = 'auto'

    // Build the full Qwen chat-template prompt from conversation history so
    // follow-up messages like "continue" have context. The full prefix is sent
    // with cache_prompt:true — llama.cpp reuses the KV cache for prior turns
    // and only prefills the new user turn.
    const history = currentMessages || messages
    const fullPrompt = '<|im_start|>system\nYou are a helpful assistant.<|im_end|>\n'
      + history
          .filter(m => (m.role === 'user' || m.role === 'assistant') && m.content && !m.streaming)
          .map(m => m.role === 'user'
            ? `<|im_start|>user\n${m.content}<|im_end|>\n`
            : `<|im_start|>assistant\n${m.content}<|im_end|>\n`)
          .join('')
      + `<|im_start|>user\n${prompt}<|im_end|>\n<|im_start|>assistant\n`

    const aid = Date.now()
    setMessages(p => [
      ...p,
      { role: 'user',      content: prompt, strategy },
      { id: aid, role: 'assistant', content: '', streaming: true, strategy },
    ])
    setLoading(true)
    const t0 = Date.now()

    try {
      const res = await fetch('/api/v1/generate/stream', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ prompt: fullPrompt, strategy, maxOutputTokens: maxTokens }),
      })
      if (!res.ok) throw new Error('HTTP ' + res.status)

      const reader = res.body.getReader()
      const dec = new TextDecoder()
      let buf = '', toks = 0, repId = '', cHit, ttft = 0, cachedTokens = 0, kvEvicted = false

      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        buf += dec.decode(value, { stream: true })
        const lines = buf.split('\n')
        buf = lines.pop()
        for (const ln of lines) {
          if (!ln.startsWith('data:')) continue
          try {
            const ev = JSON.parse(ln.slice(5).trim())
            if (ev.done) {
              repId = ev.replicaId || ''
              cHit  = ev.cacheHit
              toks  = ev.outputTokens || toks
              ttft = ev.timeToFirstTokenMs || ttft
              cachedTokens = ev.cachedTokens || 0
              kvEvicted = !!ev.kvEvicted
            } else if (ev.token) {
              if (!ttft) ttft = Date.now() - t0
              toks++
              setMessages(p => p.map(m =>
                m.id === aid ? { ...m, content: m.content + ev.token } : m
              ))
            }
          } catch { /* skip malformed */ }
        }
      }

      const lat = Date.now() - t0
      setMessages(p => p.map(m =>
        m.id === aid
          ? { ...m, streaming: false, replicaId: repId, latencyMs: lat, timeToFirstTokenMs: ttft, outputTokens: toks, cacheHit: cHit, cachedTokens, kvEvicted }
          : m
      ))
      setHistory(p => [...p, { replicaId: repId, latencyMs: lat, timeToFirstTokenMs: ttft, cacheHit: cHit, cachedTokens, kvEvicted, strategy }])
    } catch (e) {
      setMessages(p => p.map(m => m.id === aid ? { ...m, streaming: false, error: e.message } : m))
      setHistory(p => [...p, { error: true, strategy }])
    }

    setLoading(false)
  }, [input, strategy, maxTokens, loading, messages])

  return (
    <div className="chat-wrapper">
      {/* Strategy bar */}
      <div className="strat-bar">
        {STRATS.map(s => (
          <button
            key={s.id}
            className={`strat-btn${strategy === s.id ? ' active' : ''}`}
            onClick={() => setStrategy(s.id)}
          >
            <span className="strat-name">{s.label}</span>
            <span className="strat-desc">{s.desc}</span>
          </button>
        ))}
        <div className="token-ctrl">
          <span className="token-label">Max tokens</span>
          <input
            className="token-input"
            type="number"
            value={maxTokens}
            min={32}
            max={4096}
            step={32}
            onChange={e => setMaxTokens(+e.target.value)}
          />
        </div>
      </div>

      {/* Body: replicas | messages | metrics */}
      <div className="chat-body">

        {/* Left: replica health */}
        <div className="side-panel">
          <div className="panel-header">
            Replica Health
            <span className="panel-count">
              {replicas.filter(r => r.healthy).length}/{replicas.length} healthy
            </span>
          </div>
          <ReplicaPanel replicas={replicas} loading={repLoading} />
        </div>

        {/* Center: messages + input */}
        <div className="messages-area">
          <div className="messages">
            {messages.length === 0 ? (
              <div className="empty-state">
                <div className="empty-icon">⚡</div>
                <div className="empty-title">LLM Inference Engine</div>
                <div className="empty-sub">
                  Intelligent routing · Kafka async · HPA auto-scaling
                  <br />Select a strategy and ask anything
                </div>
              </div>
            ) : (
              messages.map((m, i) => <Message key={i} msg={m} />)
            )}
            <div ref={endRef} />
          </div>

          {messages.length === 0 && (
            <div className="suggestions">
              {SUGGS.map((s, i) => (
                <button key={i} className="sugg-btn" onClick={() => send(s)}>{s}</button>
              ))}
            </div>
          )}

          <div className="input-row">
            <div className="input-box">
              <textarea
                ref={taRef}
                className="chat-input"
                rows={1}
                value={input}
                onChange={handleInput}
                onKeyDown={e => {
                  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send() }
                }}
                placeholder="Ask anything… (Enter to send, Shift+Enter for newline)"
                disabled={loading}
              />
            </div>
            <button
              className="send-btn"
              onClick={() => send()}
              disabled={loading || !input.trim()}
              title="Send"
            >
              {loading ? '…' : '↑'}
            </button>
          </div>
        </div>

        {/* Right: metrics */}
        <div className="side-panel right">
          <div className="panel-header">Session Metrics</div>
          <MetricsPanel history={history} />
        </div>
      </div>
    </div>
  )
}
