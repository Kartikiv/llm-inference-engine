import { useState, useEffect, useRef } from 'react'
import { marked } from 'marked'

const PROMPTS = [
  'What is 2 + 2?', 'Name the capital of France.', 'Who wrote Romeo and Juliet?',
  'What colour is the sky?', 'How many days are in a week?',
  'What is the boiling point of water in Celsius?', 'Name one planet in our solar system.',
  'What language do they speak in Brazil?', 'How many sides does a triangle have?',
  'What animal says moo?', 'Who painted the Mona Lisa?', 'What is the fastest land animal?',
  'How many continents are there?', 'What is H2O?', 'What is the square root of 9?',
  'Name the tallest mountain on Earth.', 'What currency does Japan use?',
  'How many hours are in a day?', 'What gas do plants absorb from the air?',
  'Who was the first person on the moon?', 'What is the largest ocean?',
  'How many bones are in the adult human body?', 'What is the chemical symbol for gold?',
  'Name the author of Harry Potter.', 'What is the speed of light roughly?',
  'Which country has the most people?', 'What organ pumps blood in the human body?',
  'How many strings does a standard guitar have?', 'What is the powerhouse of the cell?',
  'Who invented the telephone?', 'What is the smallest prime number?',
  'Name the three primary colours.', 'What is photosynthesis in one sentence?',
  'How far is the Moon from Earth roughly?', 'What is the capital of Australia?',
  'What does DNA stand for?', 'How many teeth does an adult human have?',
  'What year did World War II end?', 'What is the longest river in the world?',
  'Name one programming language.', 'What is an algorithm?', 'What does CPU stand for?',
  'How many bits are in a byte?', 'What is binary code?', 'What is the internet?',
  'What does HTTP stand for?', 'What is a database?',
  'What is machine learning in one line?', 'What is the freezing point of water?',
  'How many planets are in our solar system?', 'What element does the symbol Fe represent?',
  'What is gravity?', 'Name the closest star to Earth.',
  'How long does light take to reach Earth from the Sun?', 'What is a black hole?',
  'What is the Pythagorean theorem?', 'What is pi approximately?',
  'Define the word ephemeral.', 'Who wrote 1984?', 'Name one Shakespeare play.',
  'What is the most spoken language in the world?', 'What is a synonym for happy?',
  'What is a palindrome? Give an example.', 'Name one type of renewable energy.',
  'What causes thunder?', 'What is the water cycle?',
  'How do vaccines work in one sentence?', 'What is inflation?',
  'Define supply and demand.', 'What is GDP?', 'Name one type of government.',
  'What is democracy?', 'What is the United Nations?', 'What is climate change?',
  'Name one greenhouse gas.', 'What is the ozone layer?', 'What is biodiversity?',
  'Define the word serendipity.', 'What is a metaphor?', 'What is an analogy?',
  'Name one ancient wonder of the world.', 'Who was Julius Caesar?',
  'What is the Renaissance?', 'Name one invention from the Industrial Revolution.',
  'What is blockchain in one sentence?', 'What is a neural network?',
  'Define latency in computing.', 'What is open source software?',
  'What does API stand for?', 'What is cloud computing?',
  'Name one programming paradigm.', 'What is recursion?',
  'Define concurrency in software.', 'What is a load balancer?',
  'What is caching in computing?', 'What is a KV cache?',
  'Explain what a container is in computing.', 'What is Kubernetes in one line?',
  'What is a microservice?', 'What is REST in web development?',
  'What is a hash function?', 'What is encryption?',
]

/* ── Helpers ───────────────────────────────────────────────── */
const fmtMs  = ms  => ms  >= 1000 ? (ms  / 1000).toFixed(1) + 's' : Math.round(ms)  + 'ms'
const fmtPct = v   => ((v || 0) * 100).toFixed(1) + '%'
const timeSince = ms => {
  if (!ms) return '—'
  const s = Math.round((Date.now() - ms) / 1000)
  return s < 5 ? 'just now' : s < 60 ? s + 's ago' : Math.round(s / 60) + 'm ago'
}

function MiniBar({ pct, color }) {
  return (
    <div style={{ height: 5, background: 'rgba(255,255,255,.07)', borderRadius: 3, overflow: 'hidden' }}>
      <div style={{ height: '100%', width: `${Math.min(100, (pct || 0) * 100).toFixed(1)}%`, background: color, borderRadius: 3, transition: 'width .4s' }} />
    </div>
  )
}

function Pill({ label, value, color }) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
      <span style={{ fontSize: '.62rem', color: 'var(--dim)', textTransform: 'uppercase', letterSpacing: '.04em' }}>{label}</span>
      <span style={{ fontSize: '.88rem', fontWeight: 700, fontFamily: 'JetBrains Mono, monospace', color: color || 'var(--fg)' }}>{value}</span>
    </div>
  )
}

/* ── Queue badge ───────────────────────────────────────────── */
function QueueBadge({ depth }) {
  const [color, label] =
    depth === 0  ? ['var(--green)',    'empty'] :
    depth <= 5   ? ['var(--yellow)',   'busy']  :
                   ['var(--red)',      'congested']
  return (
    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, fontSize: '.72rem', fontWeight: 600, color, background: color + '18', border: `1px solid ${color}40`, borderRadius: 5, padding: '1px 7px' }}>
      <span style={{ fontSize: '.6rem' }}>Q</span>{depth} {label}
    </span>
  )
}

/* ── Stat tile (top summary row) ───────────────────────────── */
function StatTile({ label, value, sub, color }) {
  return (
    <div style={{ flex: 1, background: 'var(--s1)', border: '1px solid var(--bd)', borderRadius: 10, padding: '14px 16px' }}>
      <div style={{ fontSize: '.65rem', color: 'var(--dim)', textTransform: 'uppercase', letterSpacing: '.05em', marginBottom: 6 }}>{label}</div>
      <div style={{ fontSize: '1.32rem', fontWeight: 800, fontFamily: 'JetBrains Mono, monospace', color: color || 'var(--fg)', lineHeight: 1 }}>{value}</div>
      {sub && <div style={{ fontSize: '.68rem', color: 'var(--dim)', marginTop: 4 }}>{sub}</div>}
    </div>
  )
}

/* ── Replica card ──────────────────────────────────────────── */
function ReplicaCard({ r, onDrain, onEnable }) {
  const hitRate     = r.cacheHits + r.cacheMisses > 0 ? r.cacheHits / (r.cacheHits + r.cacheMisses) : null
  const statusColor = !r.healthy ? 'var(--red)' : r.draining ? 'var(--yellow)' : 'var(--green)'
  const statusText  = !r.healthy ? 'down' : r.draining ? 'draining' : 'healthy'

  return (
    <div style={{ background: 'var(--s1)', border: '1px solid var(--bd)', borderRadius: 12, padding: '16px 18px', display: 'flex', flexDirection: 'column', gap: 12 }}>

      {/* Header */}
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
        <span style={{ fontWeight: 700, fontSize: '.86rem', color: 'var(--indigo-l)', fontFamily: 'JetBrains Mono, monospace' }}>{r.id}</span>
        <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
          <QueueBadge depth={r.queueDepth || 0} />
          <span style={{ fontSize: '.7rem', fontWeight: 600, color: statusColor }}>● {statusText}</span>
        </div>
      </div>

      {/* Stat grid */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(4, 1fr)', gap: '8px 4px' }}>
        <Pill label="Active"       value={r.activeRequests  ?? 0} />
        <Pill label="Queue"        value={r.queueDepth      ?? 0} color={r.queueDepth > 5 ? 'var(--red)' : r.queueDepth > 0 ? 'var(--yellow)' : undefined} />
        <Pill label="Forwarded"    value={(r.totalForwarded ?? 0).toLocaleString()} />
        <Pill label="Processed"    value={(r.totalProcessed ?? 0).toLocaleString()} />
        <Pill label="Prefill"      value={fmtMs(r.ewmPrefillMs || 0)} />
        <Pill label="Decode"       value={fmtMs(r.ewmDecodeMs  || 0)} />
        <Pill label="Cached tok"   value={Math.round(r.avgCachedTokens || 0)} color="var(--green)" />
        <Pill label="Slot util"    value={fmtPct((r.slotUtilization || 0))} color={r.slotUtilization > 0.75 ? 'var(--red)' : undefined} />
        <Pill label="TTFT"         value={fmtMs(r.ewmTimeToFirstTokenMs || 0)} color="var(--indigo-l)" />
        <Pill label="Prefix hit"   value={fmtPct(r.prefixCacheHitRate || 0)} color={r.prefixCacheHitRate > 0.5 ? 'var(--green)' : undefined} />
        <Pill label="CPU"          value={fmtPct(r.cpuUsagePercent || 0)} color={r.cpuUsagePercent > 0.8 ? 'var(--red)' : r.cpuUsagePercent > 0.5 ? 'var(--yellow)' : undefined} />
        <Pill label="Backend"      value={r.backend || 'llama-cpp'} color="var(--dim)" />
      </div>

      {/* Cache hit bar */}
      <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '.72rem' }}>
          <span style={{ color: 'var(--dim)' }}>Cache  <span style={{ color: 'var(--fg)' }}>{(r.cacheHits||0).toLocaleString()} hits</span> / {(r.cacheMisses||0).toLocaleString()} misses</span>
          <span style={{ fontWeight: 700, color: 'var(--green)' }}>{hitRate !== null ? fmtPct(hitRate) : '—'}</span>
        </div>
        <MiniBar pct={hitRate || 0} color="var(--green)" />
      </div>

      {/* KV + CPU + Compute mem bars */}
      <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: 10 }}>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '.7rem' }}>
            <span style={{ color: 'var(--dim)' }}>KV fill</span>
            <span style={{ fontWeight: 600 }}>{fmtPct(r.kvCacheUsedPercent)}</span>
          </div>
          <MiniBar pct={r.kvCacheUsedPercent || 0} color="var(--indigo-l)" />
        </div>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '.7rem' }}>
            <span style={{ color: 'var(--dim)' }}>CPU</span>
            <span style={{ fontWeight: 600, color: r.cpuUsagePercent > 0.8 ? 'var(--red)' : r.cpuUsagePercent > 0.5 ? 'var(--yellow)' : undefined }}>{fmtPct(r.cpuUsagePercent)}</span>
          </div>
          <MiniBar pct={r.cpuUsagePercent || 0} color={r.cpuUsagePercent > 0.8 ? 'var(--red)' : r.cpuUsagePercent > 0.5 ? 'var(--yellow)' : 'var(--green)'} />
        </div>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '.7rem' }}>
            <span style={{ color: 'var(--dim)' }}>Compute mem</span>
            <span style={{ fontWeight: 600, color: r.computeMemUsedPercent > 0.85 ? 'var(--red)' : undefined }}>{fmtPct(r.computeMemUsedPercent)}</span>
          </div>
          <MiniBar pct={r.computeMemUsedPercent || 0} color={r.computeMemUsedPercent > 0.85 ? 'var(--red)' : 'var(--yellow)'} />
        </div>
      </div>

      {/* Admin buttons */}
      <div style={{ display: 'flex', gap: 6, borderTop: '1px solid rgba(255,255,255,.05)', paddingTop: 10 }}>
        <button className="btn" style={{ flex: 1, padding: '4px 0', fontSize: '.72rem' }} onClick={() => onDrain(r.id)} disabled={r.draining || !r.healthy}>Drain</button>
        <button className="btn" style={{ flex: 1, padding: '4px 0', fontSize: '.72rem' }} onClick={() => onEnable(r.id)} disabled={!r.draining}>Enable</button>
      </div>
    </div>
  )
}

/* ── System Overview ───────────────────────────────────────── */
function SystemOverview({ health, replicas, adminLog, onAddLog }) {
  const totalHits   = replicas.reduce((s, r) => s + (r.cacheHits   || 0), 0)
  const totalMisses = replicas.reduce((s, r) => s + (r.cacheMisses || 0), 0)
  const hitRate     = totalHits + totalMisses > 0 ? totalHits / (totalHits + totalMisses) : null
  const totalServed = replicas.reduce((s, r) => s + (r.totalForwarded || 0), 0)
  const totalQueue  = replicas.reduce((s, r) => s + (r.queueDepth || 0), 0)

  const drain  = async id => { try { const r = await fetch(`/api/v1/admin/replicas/${id}/drain`,  { method: 'PUT' }); onAddLog(`Drain ${id}: HTTP ${r.status}`,  r.ok ? 'ok' : 'err') } catch(e) { onAddLog(`Drain ${id}: ${e.message}`, 'err') } }
  const enable = async id => { try { const r = await fetch(`/api/v1/admin/replicas/${id}/enable`, { method: 'PUT' }); onAddLog(`Enable ${id}: HTTP ${r.status}`, r.ok ? 'ok' : 'err') } catch(e) { onAddLog(`Enable ${id}: ${e.message}`, 'err') } }

  return (
    <>
      {/* Summary tiles */}
      <div style={{ display: 'flex', gap: 10 }}>
        <StatTile label="Router" value={health?.status === 'UP' ? 'UP' : health?.status || '…'} color={health?.status === 'UP' ? 'var(--green)' : 'var(--yellow)'} sub={`${health?.healthyReplicas ?? '?'}/${health?.totalReplicas ?? '?'} replicas`} />
        <StatTile label="Total Queue" value={totalQueue} color={totalQueue > 10 ? 'var(--red)' : totalQueue > 0 ? 'var(--yellow)' : 'var(--green)'} sub={totalQueue === 0 ? 'all clear' : 'waiting'} />
        <StatTile label="Cache Hit Rate" value={hitRate !== null ? fmtPct(hitRate) : '—'} color="var(--green)" sub={`${totalHits.toLocaleString()} hits / ${totalMisses.toLocaleString()} misses`} />
        <StatTile label="Kafka" value={health?.kafkaEnabled ? 'ON' : 'OFF'} color={health?.kafkaEnabled ? 'var(--green)' : 'var(--dim)'} sub={health?.kafkaEnabled ? 'async path active' : 'HTTP path active'} />
        <StatTile label="Forwarded" value={totalServed.toLocaleString()} sub="all replicas" />
      </div>

      {/* Replica grid */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(280px, 1fr))', gap: 12 }}>
        {replicas.map(r => <ReplicaCard key={r.id} r={r} onDrain={drain} onEnable={enable} />)}
        {replicas.length === 0 && (
          <div style={{ gridColumn: '1/-1', color: 'var(--dim)', fontSize: '.82rem', padding: '24px', textAlign: 'center', background: 'var(--s1)', borderRadius: 12, border: '1px solid var(--bd)' }}>
            No replicas registered yet…
          </div>
        )}
      </div>

      {/* Admin log */}
      {adminLog.length > 0 && (
        <div className="log-box" style={{ maxHeight: 80 }}>
          {adminLog.map((l, i) => (
            <span key={i} style={{ display: 'block', fontSize: '.72rem', color: l.type === 'ok' ? 'var(--green)' : l.type === 'err' ? 'var(--red)' : 'var(--dim)' }}>{l.text}</span>
          ))}
        </div>
      )}
    </>
  )
}

/* ── Live Stream Demo ──────────────────────────────────────── */
function StreamDemo() {
  const [prompt,   setPrompt]   = useState(PROMPTS[0])
  const [strategy, setStrategy] = useState('intelligent')
  const [tokens,   setTokens]   = useState('')
  const [meta,     setMeta]     = useState(null)
  const [status,   setStatus]   = useState('idle')

  const run = async () => {
    setTokens(''); setMeta(null); setStatus('connecting')
    const t0 = Date.now()
    try {
      const res = await fetch('/api/v1/generate/stream', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ prompt, strategy, maxOutputTokens: 300 }) })
      if (!res.ok) throw new Error('HTTP ' + res.status)
      setStatus('streaming')
      const reader = res.body.getReader(); const dec = new TextDecoder(); let buf = ''
      while (true) {
        const { done, value } = await reader.read(); if (done) break
        buf += dec.decode(value, { stream: true })
        const lines = buf.split('\n'); buf = lines.pop()
        for (const ln of lines) {
          if (!ln.startsWith('data:')) continue
          try {
            const ev = JSON.parse(ln.slice(5).trim())
            if (ev.done) { setMeta({ replicaId: ev.replicaId, outputTokens: ev.outputTokens, totalLatencyMs: ev.totalLatencyMs || (Date.now()-t0), timeToFirstTokenMs: ev.timeToFirstTokenMs, cachedTokens: ev.cachedTokens, kvEvicted: ev.kvEvicted, cacheHit: ev.cacheHit }); setStatus('done') }
            else if (ev.token) setTokens(t => t + ev.token)
          } catch { /* skip */ }
        }
      }
    } catch (e) { setTokens('Error: ' + e.message); setStatus('error') }
  }

  const sc = { idle:'var(--dim)', connecting:'var(--yellow)', streaming:'var(--green)', done:'var(--indigo-l)', error:'var(--red)' }[status]
  const sl = { idle:'Ready', connecting:'Connecting…', streaming:'▶ Streaming', done:'✓ Done', error:'✗ Error' }[status]

  return (
    <div className="tools-card">
      <div className="tools-title">Live Stream Demo</div>
      <div style={{ display: 'flex', gap: 8, marginBottom: 8 }}>
        <select value={strategy} onChange={e => setStrategy(e.target.value)} style={{ background:'var(--s2)', border:'1px solid var(--bd)', borderRadius:7, color:'var(--tx)', padding:'5px 10px', fontSize:'.78rem', fontFamily:'inherit', outline:'none', cursor:'pointer', flex:1 }}>
          {['intelligent','cache-affinity','mell','mell-bin-pack','least-queue','round-robin'].map(s => <option key={s} value={s}>{s}</option>)}
        </select>
        <button className="btn" onClick={run} disabled={status==='connecting'||status==='streaming'} style={{ flexShrink:0 }}>
          {status==='streaming' ? 'Streaming…' : '▶ Run'}
        </button>
      </div>
      <select value={prompt} onChange={e => setPrompt(e.target.value)} style={{ background:'var(--s2)', border:'1px solid var(--bd)', borderRadius:7, color:'var(--tx)', padding:'5px 10px', fontSize:'.76rem', fontFamily:'inherit', outline:'none', cursor:'pointer', width:'100%', marginBottom:10 }}>
        {PROMPTS.map((p,i) => <option key={i} value={p}>{p}</option>)}
      </select>
      <div style={{ display:'flex', alignItems:'center', gap:6, marginBottom:8, fontSize:'.72rem' }}>
        <div style={{ width:7, height:7, borderRadius:'50%', background:sc, flexShrink:0, animation:status==='streaming'?'blink .9s ease-in-out infinite':'none' }}/>
        <span style={{ color:sc, fontWeight:600 }}>{sl}</span>
        {meta && <span style={{ color:'var(--dim)', marginLeft:4 }}>{meta.replicaId} · {meta.outputTokens} tok · {(meta.totalLatencyMs/1000).toFixed(1)}s · TTFT {((meta.timeToFirstTokenMs || 0)/1000).toFixed(1)}s · {meta.cachedTokens || 0} cached{meta.kvEvicted?' · KV evict':''}{meta.cacheHit!==undefined?(meta.cacheHit?' · ✓ cache':' · ✗ cache'):''}</span>}
      </div>
      <div className="log-box" style={{ minHeight:120 }}>
        {tokens
          ? <div className="md-content" dangerouslySetInnerHTML={{ __html: marked.parse(tokens) }} style={{ fontSize:'.78rem', lineHeight:1.72 }}/>
          : <span style={{ color:'var(--dim)', fontSize:'.78rem' }}>{status==='idle'?'Select a prompt and click ▶ Run…':''}</span>}
        {status==='streaming' && <span style={{ display:'inline-block', width:2, height:'1.1em', background:'var(--indigo-l)', marginLeft:1, verticalAlign:'text-bottom', borderRadius:1, animation:'blink .7s step-end infinite' }}/>}
      </div>
    </div>
  )
}

/* ── Load Test ─────────────────────────────────────────────── */
const REPLICA_COLORS = [
  '#818cf8', '#34d399', '#f59e0b', '#f87171', '#22d3ee', '#a78bfa', '#fb923c', '#4ade80',
]
function replicaColor(id) {
  const idx = parseInt((id || '').replace(/\D/g, '') || '0', 10)
  return REPLICA_COLORS[idx % REPLICA_COLORS.length]
}
function shortReplica(id) { return (id || '?').replace('llm-replica-', 'r') }

const STRATEGIES = [
  { id: 'intelligent',    label: 'Intelligent',    desc: 'Softmax score' },
  { id: 'cache-affinity', label: 'Cache-Affinity', desc: 'Prefix reuse' },
  { id: 'mell',           label: 'MELL Reroute',   desc: 'KV pressure' },
  { id: 'mell-bin-pack',  label: 'MELL Bin-Pack',  desc: 'VRAM/FLOPs' },
  { id: 'least-queue',    label: 'Least-Queue',    desc: 'Min queue' },
  { id: 'round-robin',    label: 'Round-Robin',    desc: 'Even spread' },
]

async function sendProbe(prompt, idx, strat, maxOutputTokens = 64) {
  const t0 = Date.now()
  try {
    const res = await fetch('/api/v1/generate/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ prompt, strategy: strat, maxOutputTokens }),
    })
    if (!res.ok) {
      return { seq: idx + 1, prompt, strategy: strat, replica: '—', lat: Date.now() - t0, toks: 0, cachedTokens: 0, kvEvicted: false, err: `HTTP ${res.status}` }
    }
    const reader = res.body.getReader()
    const dec = new TextDecoder()
    let buf = '', repId = '', toks = 0, respText = '', ttft = 0, cachedTokens = 0, kvEvicted = false
    let firstTokenSeen = false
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
            repId = ev.replicaId || '?'
            toks = ev.outputTokens || toks
            ttft = ev.timeToFirstTokenMs || ttft
            cachedTokens = ev.cachedTokens || 0
            kvEvicted = !!ev.kvEvicted
          } else if (ev.token) {
            if (!firstTokenSeen) { ttft = Date.now() - t0; firstTokenSeen = true }
            toks++
            respText += ev.token
          }
        } catch { /* skip malformed SSE */ }
      }
    }
    return { seq: idx + 1, prompt, strategy: strat, replica: repId, lat: Date.now() - t0, ttft, toks, cachedTokens, kvEvicted, response: respText.trim() }
  } catch (e) {
    return { seq: idx + 1, prompt, strategy: strat, replica: '—', lat: Date.now() - t0, toks: 0, cachedTokens: 0, kvEvicted: false, err: e.message }
  }
}

function summarizeRows(rows) {
  const okRows = rows.filter(r => !r.err)
  const lats = okRows.map(r => r.lat).sort((a,b)=>a-b)
  const ttfts = okRows.filter(r => r.ttft).map(r => r.ttft).sort((a,b)=>a-b)
  const pct = (arr, p) => arr[Math.max(0, Math.floor(arr.length * p) - 1)] || 0
  const byRep = {}
  okRows.forEach(r => {
    byRep[r.replica] = byRep[r.replica] || { count:0, totalLat:0 }
    byRep[r.replica].count++
    byRep[r.replica].totalLat += r.lat
  })
  return {
    ok: okRows.length,
    errs: rows.length - okRows.length,
    avg: lats.length ? lats.reduce((s,v)=>s+v,0)/lats.length : 0,
    p50: pct(lats, .5),
    p90: pct(lats, .90),
    p95: pct(lats, .95),
    ttftP50: pct(ttfts, .5),
    ttftP90: pct(ttfts, .90),
    ttftP95: pct(ttfts, .95),
    avgCached: okRows.reduce((s,r)=>s+(r.cachedTokens||0),0) / Math.max(1, okRows.length),
    evictions: okRows.filter(r => r.kvEvicted).length,
    byRep,
  }
}

function LoadTest() {
  const WORKERS = 10
  const TOTAL   = 100
  const PER_WORKER = TOTAL / WORKERS

  const [strategy, setStrategy] = useState('intelligent')
  const [running,  setRunning]  = useState(false)
  const [done,     setDone]     = useState(0)
  const [rows,     setRows]     = useState([])
  const [stats,    setStats]    = useState(null)
  const rowsRef    = useRef([])
  const tableRef   = useRef(null)

  const addRow = row => {
    rowsRef.current = [...rowsRef.current, row]
    setRows([...rowsRef.current])
    setDone(rowsRef.current.length)
    if (tableRef.current) tableRef.current.scrollTop = tableRef.current.scrollHeight
  }

  const clearCache = async () => {
    try {
      await fetch('/api/v1/admin/replicas/cache/clear', { method: 'POST' })
    } catch { /* ignore */ }
  }

  const sendOne = async (prompt, idx, strat) => {
    return { ...(await sendProbe(prompt, idx, strat, 80)), worker: idx % WORKERS }
  }

  const run = async () => {
    rowsRef.current = []
    setRows([]); setDone(0); setStats(null); setRunning(true)
    const strat = strategy

    // Concurrency-window approach: keep exactly WORKERS requests in-flight at all
    // times. As soon as one finishes the next fires immediately — no worker sits
    // idle and no request waits behind 90 others in a sudden burst.
    let ptr = 0
    const runSlot = async () => {
      while (ptr < TOTAL) {
        const i = ptr++
        const row = await sendOne(PROMPTS[i % PROMPTS.length], i, strat)
        addRow(row)
      }
    }
    await Promise.all(Array.from({ length: WORKERS }, runSlot))

    const finished = rowsRef.current
    setStats(summarizeRows(finished))
    setRunning(false)
  }

  const pctDone = TOTAL > 0 ? done / TOTAL : 0
  const activeStrat = STRATEGIES.find(s => s.id === strategy)

  return (
    <div className="tools-card" style={{ display:'flex', flexDirection:'column', gap:10 }}>
      {/* Header */}
      <div style={{ display:'flex', alignItems:'center', justifyContent:'space-between' }}>
        <div className="tools-title" style={{ margin:0 }}>
          Load Test — {TOTAL} req · {WORKERS} workers · <span style={{ color:'var(--indigo-l)' }}>{activeStrat?.label}</span>
        </div>
        <div style={{ display:'flex', gap:6 }}>
          <button className="btn" onClick={clearCache} disabled={running}
            style={{ fontSize:'.72rem', padding:'5px 12px', color:'var(--yellow)', borderColor:'var(--yellow)' }}
            title="Reset llama.cpp slot cache on all replicas; next run starts cold">
            Clear Cache
          </button>
          <button className="btn btn-danger" onClick={run} disabled={running} style={{ minWidth:80 }}>
            {running ? `${done}/${TOTAL}` : 'Run 100'}
          </button>
        </div>
      </div>

      {/* Strategy selector */}
      <div style={{ display:'flex', gap:6, flexWrap:'wrap' }}>
        {STRATEGIES.map(s => (
          <button
            key={s.id}
            onClick={() => { if (!running) { setStrategy(s.id); setStats(null); setRows([]); setDone(0) } }}
            disabled={running}
            style={{
              display:'flex', flexDirection:'column', alignItems:'flex-start',
              padding:'5px 12px', borderRadius:8, border:'1px solid',
              borderColor: strategy === s.id ? 'var(--indigo-l)' : 'var(--bd)',
              background: strategy === s.id ? 'rgba(99,102,241,.15)' : 'var(--s1)',
              color: strategy === s.id ? 'var(--indigo-l)' : 'var(--dim)',
              cursor: running ? 'not-allowed' : 'pointer', gap:1,
            }}
          >
            <span style={{ fontSize:'.76rem', fontWeight:700 }}>{s.label}</span>
            <span style={{ fontSize:'.62rem', opacity:.7 }}>{s.desc}</span>
          </button>
        ))}
      </div>

      {/* Progress bar */}
      {(running || done > 0) && (
        <div style={{ display:'flex', flexDirection:'column', gap:3 }}>
          <div style={{ display:'flex', justifyContent:'space-between', fontSize:'.68rem', color:'var(--dim)' }}>
            <span>{running ? 'Running…' : 'Complete'}</span>
            <span>{done} / {TOTAL}</span>
          </div>
          <div style={{ height:5, background:'rgba(255,255,255,.07)', borderRadius:3, overflow:'hidden' }}>
            <div style={{ height:'100%', width:`${(pctDone*100).toFixed(1)}%`,
              background: running ? 'var(--indigo-l)' : 'var(--green)',
              borderRadius:3, transition:'width .15s' }} />
          </div>
        </div>
      )}

      {/* Summary stats */}
      {stats && (
        <div style={{ display:'flex', flexDirection:'column', gap:8, background:'rgba(0,0,0,.25)', borderRadius:8, padding:'10px 12px', border:'1px solid var(--bd)' }}>
          <div style={{ display:'grid', gridTemplateColumns:'repeat(8,1fr)', gap:6 }}>
            {[
              { l:'avg', v:(stats.avg/1000).toFixed(1)+'s', c:'var(--fg)' },
              { l:'p50', v:(stats.p50/1000).toFixed(1)+'s', c:'var(--green)' },
              { l:'p90', v:(stats.p90/1000).toFixed(1)+'s', c:'var(--yellow)' },
              { l:'p95', v:(stats.p95/1000).toFixed(1)+'s', c:stats.p95>30000?'var(--red)':'var(--yellow)' },
              { l:'ttft p90', v:(stats.ttftP90/1000).toFixed(1)+'s', c:'var(--indigo-l)' },
              { l:'ttft p95', v:(stats.ttftP95/1000).toFixed(1)+'s', c:'var(--indigo-l)' },
              { l:'cached', v:Math.round(stats.avgCached), c:'var(--green)' },
              { l:'evict', v:stats.evictions, c:stats.evictions?'var(--yellow)':'var(--dim)' },
            ].map(p=>(
              <div key={p.l} style={{ textAlign:'center' }}>
                <div style={{ fontSize:'.58rem', color:'var(--dim)', textTransform:'uppercase', letterSpacing:'.04em' }}>{p.l}</div>
                <div style={{ fontSize:'.88rem', fontWeight:700, fontFamily:'JetBrains Mono,monospace', color:p.c }}>{p.v}</div>
              </div>
            ))}
          </div>
          <div style={{ width:'100%', height:1, background:'var(--bd)' }} />
          <div style={{ fontSize:'.65rem', color:'var(--dim)', marginBottom:2 }}>Distribution across replicas</div>
          {Object.entries(stats.byRep).sort(([,a],[,b])=>b.count-a.count).map(([rid,d])=>{
            const frac = stats.ok > 0 ? d.count/stats.ok : 0
            return (
              <div key={rid} style={{ display:'flex', flexDirection:'column', gap:2 }}>
                <div style={{ display:'flex', justifyContent:'space-between', fontSize:'.68rem' }}>
                  <span style={{ color:replicaColor(rid), fontFamily:'JetBrains Mono,monospace', fontWeight:700 }}>{shortReplica(rid)}</span>
                  <span style={{ color:'var(--fg)' }}>{d.count} req · {(frac*100).toFixed(0)}% · avg {(d.totalLat/d.count/1000).toFixed(1)}s</span>
                </div>
                <div style={{ height:5, background:'rgba(255,255,255,.07)', borderRadius:3, overflow:'hidden' }}>
                  <div style={{ height:'100%', width:`${(frac*100).toFixed(1)}%`, background:replicaColor(rid), borderRadius:3 }} />
                </div>
              </div>
            )
          })}
          <div style={{ fontSize:'.68rem', color: stats.errs > 0 ? 'var(--red)' : 'var(--green)' }}>
            {stats.ok}/{TOTAL} OK · {stats.errs} errors
          </div>
        </div>
      )}

      {/* Per-request detail table */}
      {rows.length > 0 && (
        <div ref={tableRef} style={{ overflowY:'auto', maxHeight:360, borderRadius:8, border:'1px solid var(--bd)', background:'rgba(0,0,0,.2)' }}>
          <table style={{ width:'100%', borderCollapse:'collapse', fontSize:'.68rem' }}>
            <thead style={{ position:'sticky', top:0, background:'rgba(15,15,25,.97)', zIndex:1 }}>
              <tr>
                {['#','W','Replica','Lat','TTFT','Tok','Cached','Evict','Prompt','Response'].map(h=>(
                  <th key={h} style={{ padding:'5px 8px', color:'var(--dim)', fontWeight:600, textAlign:'left', borderBottom:'1px solid var(--bd)', whiteSpace:'nowrap' }}>{h}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map(r=>(
                <tr key={r.seq} style={{ borderBottom:'1px solid rgba(255,255,255,.04)' }}>
                  <td style={{ padding:'4px 8px', color:'var(--dim)', fontFamily:'JetBrains Mono,monospace' }}>{r.seq}</td>
                  <td style={{ padding:'4px 8px', color:'var(--dim)', fontFamily:'JetBrains Mono,monospace' }}>w{r.worker}</td>
                  <td style={{ padding:'4px 8px', fontFamily:'JetBrains Mono,monospace', fontWeight:700, color: r.err ? 'var(--red)' : replicaColor(r.replica), whiteSpace:'nowrap' }}>
                    {r.err ? 'ERR' : shortReplica(r.replica)}
                  </td>
                  <td style={{ padding:'4px 8px', fontFamily:'JetBrains Mono,monospace', color: r.lat > 10000 ? 'var(--red)' : r.lat > 6000 ? 'var(--yellow)' : 'var(--green)', whiteSpace:'nowrap' }}>
                    {(r.lat/1000).toFixed(1)}s
                  </td>
                  <td style={{ padding:'4px 8px', fontFamily:'JetBrains Mono,monospace', color:'var(--indigo-l)', whiteSpace:'nowrap' }}>
                    {r.ttft ? (r.ttft/1000).toFixed(1)+'s' : '—'}
                  </td>
                  <td style={{ padding:'4px 8px', color:'var(--fg)', fontFamily:'JetBrains Mono,monospace' }}>{r.toks}</td>
                  <td style={{ padding:'4px 8px', color:'var(--green)', fontFamily:'JetBrains Mono,monospace' }}>{r.cachedTokens || 0}</td>
                  <td style={{ padding:'4px 8px', color:r.kvEvicted?'var(--yellow)':'var(--dim)', fontFamily:'JetBrains Mono,monospace' }}>{r.kvEvicted ? 'Y' : 'N'}</td>
                  <td style={{ padding:'4px 8px', color:'var(--dim)', maxWidth:160, overflow:'hidden', textOverflow:'ellipsis', whiteSpace:'nowrap' }} title={r.prompt}>{r.prompt}</td>
                  <td style={{ padding:'4px 8px', color: r.err ? 'var(--red)' : 'var(--fg)', maxWidth:220, overflow:'hidden', textOverflow:'ellipsis', whiteSpace:'nowrap' }} title={r.err || r.response}>
                    {r.err || r.response || '—'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  )
}

function MellControls() {
  const [stats, setStats] = useState(null)
  const [flow, setFlow] = useState(null)
  const [err, setErr] = useState(null)

  const refresh = async () => {
    try {
      const [s, f] = await Promise.all([
        fetch('/api/v1/admin/replicas/mell/stats').then(r => r.json()),
        fetch('/api/v1/admin/replicas/mell/max-flow').then(r => r.json()),
      ])
      setStats(s); setFlow(f); setErr(null)
    } catch (e) {
      setErr(e.message)
    }
  }

  useEffect(() => {
    refresh()
    const t = setInterval(refresh, 3000)
    return () => clearInterval(t)
  }, [])

  return (
    <div className="tools-card" style={{ display:'flex', flexDirection:'column', gap:10 }}>
      <div style={{ display:'flex', alignItems:'center', justifyContent:'space-between' }}>
        <div className="tools-title" style={{ margin:0 }}>MELL Strategy Metrics</div>
        <button className="btn" onClick={refresh} style={{ fontSize:'.72rem', padding:'5px 12px' }}>Refresh</button>
      </div>
      {err && <span style={{ color:'var(--red)', fontSize:'.72rem' }}>{err}</span>}
      <div style={{ display:'grid', gridTemplateColumns:'repeat(4,1fr)', gap:8 }}>
        <StatTile label="Migrations" value={stats ? `${stats.migrationsExecuted}/${stats.migrationsEvaluated}` : '—'} sub="executed / evaluated" />
        <StatTile label="Saved Est." value={stats ? `${stats.estimatedSavedMs}ms` : '—'} color="var(--green)" />
        <StatTile label="Packing" value={stats?.avgPackingEfficiency || '—'} sub={`${stats?.binPackDecisions ?? 0} decisions`} color="var(--indigo-l)" />
        <StatTile label="Max Flow" value={flow ? `${flow.estimatedMaxFlowGbps} Gbps` : '—'} sub={flow?.bottleneck || 'topology'} color="var(--yellow)" />
      </div>
      {flow?.edges && (
        <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(180px,1fr))', gap:8 }}>
          {flow.edges.map(e => (
            <div key={e.replica} style={{ background:'rgba(0,0,0,.22)', border:'1px solid var(--bd)', borderRadius:8, padding:'8px 10px' }}>
              <div style={{ fontFamily:'JetBrains Mono,monospace', fontWeight:700, color:'var(--indigo-l)', fontSize:'.76rem' }}>{e.replica}</div>
              <div style={{ fontSize:'.68rem', color:'var(--dim)', marginTop:4 }}>NIC {e.routerToReplicaGbps} Gbps · service {e.replicaServiceGbps} Gbps</div>
              <div style={{ fontSize:'.68rem', color:'var(--dim)' }}>queue {e.queueDepth} · KV {fmtPct(e.slotUtilization)}</div>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

function MetricBar({ label, value, max, color, suffix='' }) {
  const pct = max > 0 ? Math.max(2, Math.min(100, value / max * 100)) : 0
  return (
    <div style={{ display:'grid', gridTemplateColumns:'92px 1fr 72px', alignItems:'center', gap:8, fontSize:'.68rem' }}>
      <span style={{ color:'var(--dim)' }}>{label}</span>
      <div style={{ height:7, background:'rgba(255,255,255,.07)', borderRadius:4, overflow:'hidden' }}>
        <div style={{ width:`${pct}%`, height:'100%', background:color, borderRadius:4 }} />
      </div>
      <span style={{ textAlign:'right', fontFamily:'JetBrains Mono,monospace', color:'var(--fg)' }}>{value ? value.toFixed(value >= 10 ? 0 : 1) : '0'}{suffix}</span>
    </div>
  )
}

function StrategyComparison() {
  const TOTAL = 30
  const WORKERS = 6
  const [running, setRunning] = useState(false)
  const [current, setCurrent] = useState('')
  const [done, setDone] = useState(0)
  const [results, setResults] = useState([])
  const [clearBetween, setClearBetween] = useState(true)

  const clearCache = async () => {
    try { await fetch('/api/v1/admin/replicas/cache/clear', { method:'POST' }) } catch { /* ignore */ }
  }

  const runOneStrategy = async strat => {
    if (clearBetween) await clearCache()
    const rows = []
    let ptr = 0
    const runSlot = async () => {
      while (ptr < TOTAL) {
        const i = ptr++
        const prompt = i % 5 === 0
          ? `Unique comparison prompt ${i} about LLM serving and cache pressure`
          : PROMPTS[i % Math.min(20, PROMPTS.length)]
        const row = await sendProbe(prompt, i, strat.id, 48)
        rows.push(row)
        setDone(d => d + 1)
      }
    }
    await Promise.all(Array.from({ length: WORKERS }, runSlot))
    return { strategy: strat.id, label: strat.label, ...summarizeRows(rows), rows }
  }

  const runAll = async () => {
    setRunning(true); setDone(0); setResults([])
    const next = []
    for (const strat of STRATEGIES) {
      setCurrent(strat.label)
      const result = await runOneStrategy(strat)
      next.push(result)
      setResults([...next])
      await new Promise(resolve => setTimeout(resolve, 500))
    }
    setCurrent('')
    setRunning(false)
  }

  const maxP95 = Math.max(1, ...results.map(r => r.p95 / 1000))
  const maxTtft = Math.max(1, ...results.map(r => r.ttftP95 / 1000))
  const maxCached = Math.max(1, ...results.map(r => r.avgCached))
  const maxEvict = Math.max(1, ...results.map(r => r.evictions))
  const best = results.length ? [...results].sort((a,b)=>a.p95-b.p95)[0] : null

  return (
    <div className="tools-card" style={{ display:'flex', flexDirection:'column', gap:10 }}>
      <div style={{ display:'flex', alignItems:'center', justifyContent:'space-between', gap:12 }}>
        <div>
          <div className="tools-title" style={{ margin:0 }}>Strategy Comparison</div>
          <div style={{ fontSize:'.68rem', color:'var(--dim)', marginTop:2 }}>
            {STRATEGIES.length} strategies · {TOTAL} requests each · {WORKERS} workers
          </div>
        </div>
        <div style={{ display:'flex', alignItems:'center', gap:10 }}>
          <label style={{ display:'flex', alignItems:'center', gap:5, fontSize:'.7rem', color:'var(--dim)' }}>
            <input type="checkbox" checked={clearBetween} onChange={e => setClearBetween(e.target.checked)} disabled={running} />
            cold runs
          </label>
          <button className="btn btn-danger" onClick={runAll} disabled={running} style={{ minWidth:110 }}>
            {running ? `${done}/${TOTAL * STRATEGIES.length}` : 'Run All'}
          </button>
        </div>
      </div>

      {running && (
        <div style={{ display:'flex', flexDirection:'column', gap:4 }}>
          <div style={{ display:'flex', justifyContent:'space-between', fontSize:'.68rem', color:'var(--dim)' }}>
            <span>{current ? `Running ${current}` : 'Preparing'}</span>
            <span>{done} / {TOTAL * STRATEGIES.length}</span>
          </div>
          <div style={{ height:5, background:'rgba(255,255,255,.07)', borderRadius:3, overflow:'hidden' }}>
            <div style={{ height:'100%', width:`${(done/(TOTAL*STRATEGIES.length)*100).toFixed(1)}%`, background:'var(--indigo-l)' }} />
          </div>
        </div>
      )}

      {best && (
        <div style={{ fontSize:'.72rem', color:'var(--green)', background:'rgba(52,211,153,.08)', border:'1px solid rgba(52,211,153,.25)', borderRadius:8, padding:'7px 9px' }}>
          Best p95 latency: <b>{best.label}</b> at {(best.p95/1000).toFixed(2)}s
        </div>
      )}

      {results.length > 0 && (
        <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(270px,1fr))', gap:10 }}>
          {results.map(r => (
            <div key={r.strategy} style={{ background:'rgba(0,0,0,.22)', border:'1px solid var(--bd)', borderRadius:8, padding:'10px 12px', display:'flex', flexDirection:'column', gap:7 }}>
              <div style={{ display:'flex', justifyContent:'space-between', alignItems:'center' }}>
                <span style={{ fontWeight:800, color:'var(--indigo-l)', fontSize:'.82rem' }}>{r.label}</span>
                <span style={{ fontSize:'.66rem', color:r.errs ? 'var(--red)' : 'var(--green)' }}>{r.ok}/{TOTAL} OK</span>
              </div>
              <MetricBar label="p95 latency" value={r.p95/1000} max={maxP95} color="var(--yellow)" suffix="s" />
              <MetricBar label="p90 latency" value={r.p90/1000} max={maxP95} color="var(--green)" suffix="s" />
              <MetricBar label="TTFT p95" value={r.ttftP95/1000} max={maxTtft} color="var(--indigo-l)" suffix="s" />
              <MetricBar label="cached tok" value={r.avgCached} max={maxCached} color="var(--green)" />
              <MetricBar label="evictions" value={r.evictions} max={maxEvict} color="var(--red)" />
              <div style={{ borderTop:'1px solid var(--bd)', paddingTop:6 }}>
                <div style={{ fontSize:'.62rem', color:'var(--dim)', marginBottom:4 }}>Replica distribution</div>
                {Object.entries(r.byRep).sort(([,a],[,b])=>b.count-a.count).map(([rid,d]) => {
                  const frac = r.ok ? d.count / r.ok : 0
                  return (
                    <div key={rid} style={{ display:'flex', alignItems:'center', gap:6, marginBottom:3 }}>
                      <span style={{ width:28, fontSize:'.62rem', color:replicaColor(rid), fontFamily:'JetBrains Mono,monospace' }}>{shortReplica(rid)}</span>
                      <div style={{ flex:1, height:5, background:'rgba(255,255,255,.07)', borderRadius:3, overflow:'hidden' }}>
                        <div style={{ width:`${(frac*100).toFixed(1)}%`, height:'100%', background:replicaColor(rid) }} />
                      </div>
                      <span style={{ width:28, textAlign:'right', fontSize:'.62rem', color:'var(--dim)' }}>{d.count}</span>
                    </div>
                  )
                })}
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

/* ── Tools View ─────────────────────────────────────────────── */
export default function Tools() {
  const [health,   setHealth]   = useState(null)
  const [replicas, setReplicas] = useState([])
  const [error,    setError]    = useState(null)
  const [adminLog, setAdminLog] = useState([])
  const [updated,  setUpdated]  = useState(null)

  const addLog = (text, type='default') => setAdminLog(p => [...p.slice(-19), { text, type }])

  useEffect(() => {
    const poll = () =>
      Promise.all([
        fetch('/api/v1/health').then(r => r.json()),
        fetch('/api/v1/replicas').then(r => r.json()),
      ])
        .then(([h, r]) => { setHealth(h); setReplicas(Array.isArray(r) ? r : []); setError(null); setUpdated(new Date()) })
        .catch(e => setError(e.message))
    poll()
    const t = setInterval(poll, 1000)
    return () => clearInterval(t)
  }, [])

  return (
    <div className="tools-layout" style={{ maxWidth: 1100 }}>
      {/* Header */}
      <div style={{ display:'flex', justifyContent:'space-between', alignItems:'center' }}>
        <span style={{ fontSize:'.72rem', color: error ? 'var(--red)' : 'var(--dim)' }}>
          {error ? `Connection error: ${error}` : updated ? `updated ${updated.toLocaleTimeString()}` : 'loading…'}
        </span>
      </div>

      {/* System overview: tiles + replica grid */}
      <SystemOverview health={health} replicas={replicas} adminLog={adminLog} onAddLog={addLog} />

      <MellControls />
      <StrategyComparison />

      {/* Demo + Load Test side by side */}
      <div style={{ display:'grid', gridTemplateColumns:'1fr 1fr', gap:14 }}>
        <StreamDemo />
        <LoadTest />
      </div>
    </div>
  )
}
