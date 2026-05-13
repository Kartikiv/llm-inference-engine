import { useMemo, useRef } from 'react'

const PAPER_FONT = 'Times New Roman, Times, serif'
const BLUE = '#2b70b8'
const GREY = '#6b7280'
const RED = '#c0392b'
const GREEN = '#27864a'
const ORANGE = '#d68910'
const TEAL = '#1a8a7d'
const PURPLE = '#7b3fa0'
const PINK = '#c44569'
const SLATE = '#4a5568'
const NAVY = '#2c3e6b'

const STRATEGY_COLORS = {
  'round-robin': GREY,
  'random': SLATE,
  'power-of-two': NAVY,
  'least-queue': TEAL,
  'intelligent-no-cache': ORANGE,
  'intelligent': BLUE,
  'cache-affinity': GREEN,
  'mell': RED,
  'mell-bin-pack': PURPLE,
}
const STRATEGY_HATCHES = {
  'round-robin': null,
  'random': 'diag',
  'power-of-two': 'cross',
  'least-queue': null,
  'intelligent-no-cache': 'hline',
  'intelligent': null,
  'cache-affinity': null,
  'mell': null,
  'mell-bin-pack': 'diag',
}

function stratColor(name) { return STRATEGY_COLORS[name] || GREY }

function textBytes(text) {
  return new TextEncoder().encode(text)
}

function concatBytes(parts) {
  const total = parts.reduce((sum, p) => sum + p.length, 0)
  const out = new Uint8Array(total)
  let offset = 0
  parts.forEach(p => { out.set(p, offset); offset += p.length })
  return out
}

function downloadBlob(blob, fileName) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fileName
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

async function svgToCanvas(svg, scale = 3) {
  const clone = svg.cloneNode(true)
  clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg')
  const vb = clone.getAttribute('viewBox')?.split(/\s+/).map(Number) || [0, 0, 360, 120]
  const width = vb[2]
  const height = vb[3]
  const source = new XMLSerializer().serializeToString(clone)
  const blob = new Blob([source], { type: 'image/svg+xml;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  try {
    const img = await new Promise((resolve, reject) => {
      const image = new Image()
      image.onload = () => resolve(image)
      image.onerror = reject
      image.src = url
    })
    const canvas = document.createElement('canvas')
    canvas.width = Math.ceil(width * scale)
    canvas.height = Math.ceil(height * scale)
    const ctx = canvas.getContext('2d')
    ctx.fillStyle = '#ffffff'
    ctx.fillRect(0, 0, canvas.width, canvas.height)
    ctx.drawImage(img, 0, 0, canvas.width, canvas.height)
    return { canvas, width, height }
  } finally {
    URL.revokeObjectURL(url)
  }
}

async function downloadPng(svg, fileName) {
  const { canvas } = await svgToCanvas(svg, 4)
  canvas.toBlob(blob => downloadBlob(blob, fileName), 'image/png')
}

async function downloadPdf(svg, fileName) {
  const { canvas, width, height } = await svgToCanvas(svg, 4)
  const dataUrl = canvas.toDataURL('image/jpeg', 0.96)
  const jpg = Uint8Array.from(atob(dataUrl.split(',')[1]), c => c.charCodeAt(0))
  const content = `q\n${width} 0 0 ${height} 0 0 cm\n/Im0 Do\nQ\n`
  const objects = [
    `1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n`,
    `2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n`,
    `3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${width} ${height}] /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n`,
    concatBytes([
      textBytes(`4 0 obj\n<< /Type /XObject /Subtype /Image /Width ${canvas.width} /Height ${canvas.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpg.length} >>\nstream\n`),
      jpg,
      textBytes('\nendstream\nendobj\n'),
    ]),
    `5 0 obj\n<< /Length ${content.length} >>\nstream\n${content}endstream\nendobj\n`,
  ].map(o => typeof o === 'string' ? textBytes(o) : o)

  const header = textBytes('%PDF-1.3\n')
  const offsets = []
  let cursor = header.length
  objects.forEach(o => { offsets.push(cursor); cursor += o.length })
  const xrefStart = cursor
  const xref = textBytes(`xref\n0 6\n0000000000 65535 f \n${offsets.map(n => String(n).padStart(10, '0') + ' 00000 n ').join('\n')}\ntrailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n${xrefStart}\n%%EOF\n`)
  downloadBlob(new Blob([concatBytes([header, ...objects, xref])], { type: 'application/pdf' }), fileName)
}

/* ── Shared figure chrome ────────────────────────────────────── */

function Figure({ id, title, width, height, children }) {
  const ref = useRef(null)
  return (
    <div style={{ background:'#f7f7f7', border:'1px solid #d7d7d7', borderRadius:8, padding:10 }}>
      <div style={{ display:'flex', justifyContent:'space-between', alignItems:'center', marginBottom:8, gap:10 }}>
        <div style={{ color:'#111', fontWeight:700, fontSize:13, fontFamily:PAPER_FONT }}>{title}</div>
        <div style={{ display:'flex', gap:6 }}>
          <button className="btn" style={{ fontSize:'.65rem', padding:'4px 8px', color:'#111', background:'#fff' }} onClick={() => downloadPng(ref.current, `${id}.png`)}>PNG</button>
          <button className="btn" style={{ fontSize:'.65rem', padding:'4px 8px', color:'#111', background:'#fff' }} onClick={() => downloadPdf(ref.current, `${id}.pdf`)}>PDF</button>
        </div>
      </div>
      <svg ref={ref} viewBox={`0 0 ${width} ${height}`} width="100%" height="auto" role="img" style={{ display:'block', background:'#fff', fontFamily:PAPER_FONT }}>
        <rect x="0" y="0" width={width} height={height} fill="#fff" />
        <defs>
          <pattern id={`${id}-diag`} patternUnits="userSpaceOnUse" width="6" height="6" patternTransform="rotate(45)">
            <line x1="0" y1="0" x2="0" y2="6" stroke="#6b7280" strokeWidth="1" />
          </pattern>
          <pattern id={`${id}-cross`} patternUnits="userSpaceOnUse" width="5" height="5">
            <path d="M0,0 L5,5 M5,0 L0,5" stroke="#888" strokeWidth=".7" />
          </pattern>
          <pattern id={`${id}-hline`} patternUnits="userSpaceOnUse" width="5" height="5">
            <line x1="0" y1="2.5" x2="5" y2="2.5" stroke="#888" strokeWidth=".7" />
          </pattern>
        </defs>
        {children(id)}
      </svg>
    </div>
  )
}

function Axis({ x, y, w, h, yMax, xLabel, yLabel, yTicks = 5, yUnit, rightLabel, rightMax }) {
  return (
    <g>
      <rect x={x} y={y - h} width={w} height={h} fill="none" stroke="#000" strokeWidth="1" />
      {Array.from({ length: yTicks }, (_, i) => {
        const value = yMax * i / (yTicks - 1)
        const yy = y - value / yMax * h
        const label = yUnit === 's' ? (value / 1000).toFixed(1) + 's'
          : yUnit === '%' ? Math.round(value) + '%'
          : value >= 1000 ? (value / 1000).toFixed(1) + 'k' : Math.round(value)
        return (
          <g key={i}>
            <line x1={x} x2={x + w} y1={yy} y2={yy} stroke="#7b7b7b" strokeDasharray={i ? '1.5 1.5' : ''} strokeWidth=".45" />
            <text x={x - 5} y={yy + 3} textAnchor="end" fontSize="9.5" fill="#000">{label}</text>
          </g>
        )
      })}
      {rightLabel && Array.from({ length: yTicks }, (_, i) => {
        const value = rightMax * i / (yTicks - 1)
        const yy = y - value / rightMax * h
        return <text key={i} x={x + w + 5} y={yy + 3} fontSize="9.5" fill="#000">{Math.round(value)}</text>
      })}
      <text x={x + w / 2} y={y + 28} textAnchor="middle" fontSize="11" fontWeight="700" fill="#000">{xLabel}</text>
      <text x={x - 42} y={y - h / 2} textAnchor="middle" fontSize="11" fontWeight="700" fill="#000" transform={`rotate(-90 ${x - 42} ${y - h / 2})`}>{yLabel}</text>
      {rightLabel && <text x={x + w + 42} y={y - h / 2} textAnchor="middle" fontSize="11" fontWeight="700" fill="#000" transform={`rotate(90 ${x + w + 42} ${y - h / 2})`}>{rightLabel}</text>}
    </g>
  )
}

function LegendBox({ items, x, y, columns = items.length }) {
  const itemW = 80
  const rows = Math.ceil(items.length / columns)
  return (
    <g>
      <rect x={x - 6} y={y - 13} width={columns * itemW + 10} height={rows * 16 + 9} fill="#fff" stroke="#aaa" strokeWidth=".7" rx="2" />
      {items.map((item, i) => {
        const cx = x + (i % columns) * itemW
        const cy = y + Math.floor(i / columns) * 16
        return (
          <g key={item.label} transform={`translate(${cx},${cy})`}>
            {item.type === 'line'
              ? <><line x1="1" y1="-3" x2="16" y2="-3" stroke={item.color} strokeWidth="2" /><circle cx="8" cy="-3" r="2" fill={item.color} /></>
              : <rect x="1" y="-8" width="14" height="9" fill={item.fill || item.color} stroke={item.stroke || item.color} strokeWidth=".6" />}
            <text x="20" y="0" fontSize="9.5" fill="#000">{item.label}</text>
          </g>
        )
      })}
    </g>
  )
}

function smoothPath(points) {
  return points.map((p, i) => `${i ? 'L' : 'M'}${p[0].toFixed(1)},${p[1].toFixed(1)}`).join(' ')
}

function percentile(vals, q) {
  if (!vals.length) return 0
  const sorted = [...vals].sort((a, b) => a - b)
  return sorted[Math.min(sorted.length - 1, Math.floor((sorted.length - 1) * q))]
}

function mean(vals) {
  return vals.length ? vals.reduce((a, b) => a + b, 0) / vals.length : 0
}

function shortName(s) {
  const map = {
    'round-robin': 'RR', 'random': 'Rand', 'power-of-two': 'Po2',
    'least-queue': 'LQ', 'intelligent-no-cache': 'Int-NC',
    'intelligent': 'Int', 'cache-affinity': 'CA', 'mell': 'MELL', 'mell-bin-pack': 'MELL-BP',
  }
  return map[s] || s
}

/* ── Figure 1: p95 Latency with 95% CI ──────────────────────── */

function LatencyComparisonFigure({ summaries }) {
  const x0 = 62, y0 = 128, w = 320, h = 96
  const maxLat = Math.max(1, ...summaries.map(s => s.p95CiHighMs || s.p95LatencyMs || 0)) * 1.12
  const n = summaries.length
  const barW = Math.min(32, (w - 20) / n)
  const gap = (w - n * barW) / (n + 1)
  return (
    <Figure id="fig-p95-latency" title="Fig. 1: p95 End-to-End Latency by Routing Strategy" width={420} height={172}>
      {id => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxLat} xLabel="Routing Strategy" yLabel="p95 Latency" yTicks={5} yUnit="s" />
        {summaries.map((s, i) => {
          const bx = x0 + gap + i * (barW + gap)
          const val = s.p95LatencyMs || 0
          const lo = s.p95CiLowMs || val
          const hi = s.p95CiHighMs || val
          const bh = val / maxLat * h
          const color = stratColor(s.strategy)
          const midX = bx + barW / 2
          return (
            <g key={s.strategy}>
              <rect x={bx} y={y0 - bh} width={barW} height={bh} fill={color} opacity=".85" />
              <line x1={midX} x2={midX} y1={y0 - hi / maxLat * h} y2={y0 - lo / maxLat * h} stroke="#000" strokeWidth="1.2" />
              <line x1={midX - 4} x2={midX + 4} y1={y0 - hi / maxLat * h} y2={y0 - hi / maxLat * h} stroke="#000" strokeWidth="1" />
              <line x1={midX - 4} x2={midX + 4} y1={y0 - lo / maxLat * h} y2={y0 - lo / maxLat * h} stroke="#000" strokeWidth="1" />
              <text x={midX} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
            </g>
          )
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 2: Latency ECDF ──────────────────────────────────── */

function LatencyEcdfFigure({ rows }) {
  const ok = rows.filter(r => r.status === 200 && !r.error)
  if (ok.length < 2) return null
  const x0 = 62, y0 = 136, w = 680, h = 104
  const byStrategy = {}
  ok.forEach(r => { (byStrategy[r.strategy] ||= []).push(r.latencyMs || 0) })
  const maxLat = Math.max(1, ...ok.map(r => r.latencyMs || 0))
  const entries = Object.entries(byStrategy)

  return (
    <Figure id="fig-latency-ecdf" title="Fig. 2: Latency CDF by Routing Strategy" width={800} height={176}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={100} xLabel="End-to-End Latency" yLabel="CDF (%)" yTicks={5} yUnit="%" />
        {/* p50, p90, p99 reference lines */}
        {[50, 90, 99].map(p => {
          const yy = y0 - p / 100 * h
          return (
            <g key={p}>
              <line x1={x0} x2={x0 + w} y1={yy} y2={yy} stroke="#bbb" strokeDasharray="3 3" strokeWidth=".5" />
              <text x={x0 + w + 4} y={yy + 3} fontSize="8.5" fill="#888">p{p}</text>
            </g>
          )
        })}
        {entries.map(([strategy, vals]) => {
          const sorted = [...vals].sort((a, b) => a - b)
          const points = sorted.map((v, i) => [
            x0 + v / maxLat * w,
            y0 - (i + 1) / sorted.length * h,
          ])
          return <path key={strategy} d={smoothPath(points)} fill="none" stroke={stratColor(strategy)} strokeWidth="1.8" />
        })}
        <LegendBox
          x={x0 + 12} y={y0 - h + 14}
          columns={Math.min(4, entries.length)}
          items={entries.map(([s]) => ({ label: shortName(s), type: 'line', color: stratColor(s) }))}
        />
        {/* X-axis tick labels */}
        {Array.from({ length: 6 }, (_, i) => {
          const v = maxLat * i / 5
          const xx = x0 + v / maxLat * w
          const label = v >= 1000 ? (v / 1000).toFixed(1) + 's' : Math.round(v) + 'ms'
          return <text key={i} x={xx} y={y0 + 14} textAnchor="middle" fontSize="9" fill="#000">{label}</text>
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 3: Throughput vs Tail Latency ────────────────────── */

function ThroughputLatencyFigure({ summaries }) {
  const x0 = 62, y0 = 128, w = 320, h = 96
  const maxRps = Math.max(1, ...summaries.map(s => s.throughputRps || 0)) * 1.15
  const maxLat = Math.max(1, ...summaries.map(s => s.p95LatencyMs || 0)) * 1.15

  return (
    <Figure id="fig-throughput-latency" title="Fig. 3: Throughput vs p95 Latency Tradeoff" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxLat} xLabel="Throughput (req/s)" yLabel="p95 Latency" yTicks={5} yUnit="s" />
        {/* X-axis ticks */}
        {Array.from({ length: 5 }, (_, i) => {
          const v = maxRps * i / 4
          const xx = x0 + v / maxRps * w
          return (
            <g key={i}>
              <line x1={xx} x2={xx} y1={y0} y2={y0 - h} stroke="#7b7b7b" strokeDasharray="1.5 1.5" strokeWidth=".35" />
              <text x={xx} y={y0 + 14} textAnchor="middle" fontSize="9" fill="#000">{v.toFixed(1)}</text>
            </g>
          )
        })}
        {/* Ideal region label */}
        <text x={x0 + w - 8} y={y0 - 6} textAnchor="end" fontSize="8.5" fill={GREEN} fontStyle="italic">high throughput, low latency</text>
        {summaries.map((s) => {
          const cx = x0 + (s.throughputRps || 0) / maxRps * w
          const cy = y0 - (s.p95LatencyMs || 0) / maxLat * h
          const color = stratColor(s.strategy)
          return (
            <g key={s.strategy}>
              <circle cx={cx} cy={cy} r="5" fill={color} stroke="#000" strokeWidth=".6" />
              <text x={cx + 7} y={cy + 3} fontSize="9" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
            </g>
          )
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 4: TTFT Comparison ───────────────────────────────── */

function TtftComparisonFigure({ summaries }) {
  const x0 = 62, y0 = 128, w = 320, h = 96
  const maxTtft = Math.max(1, ...summaries.map(s => s.p95TtftMs || 0)) * 1.12
  const n = summaries.length
  const barW = Math.min(32, (w - 20) / n)
  const gap = (w - n * barW) / (n + 1)
  return (
    <Figure id="fig-ttft" title="Fig. 4: p95 Time to First Token by Strategy" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxTtft} xLabel="Routing Strategy" yLabel="p95 TTFT" yTicks={5} yUnit="s" />
        {summaries.map((s, i) => {
          const bx = x0 + gap + i * (barW + gap)
          const val = s.p95TtftMs || 0
          const bh = val / maxTtft * h
          const color = stratColor(s.strategy)
          const midX = bx + barW / 2
          return (
            <g key={s.strategy}>
              <rect x={bx} y={y0 - bh} width={barW} height={bh} fill={color} opacity=".85" />
              <text x={midX} y={y0 - bh - 4} textAnchor="middle" fontSize="8" fill="#000">{(val / 1000).toFixed(2)}s</text>
              <text x={midX} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
            </g>
          )
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 5: Prefix Cache Effectiveness ────────────────────── */

function CacheEffectivenessFigure({ summaries }) {
  const x0 = 62, y0 = 128, w = 320, h = 96
  const maxCached = Math.max(1, ...summaries.map(s => s.avgCachedTokens || 0)) * 1.15
  const n = summaries.length
  const pairW = Math.min(52, (w - 20) / n)
  const gap = (w - n * pairW) / (n + 1)
  const halfBar = (pairW - 4) / 2

  return (
    <Figure id="fig-cache" title="Fig. 5: Prefix Cache Hit Rate and Token Reuse" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={100} xLabel="Routing Strategy" yLabel="Cache Hit Rate (%)" yTicks={5} yUnit="%" rightLabel="Avg Cached Tokens" rightMax={Math.round(maxCached)} />
        {summaries.map((s, i) => {
          const gx = x0 + gap + i * (pairW + gap)
          const hitPct = (s.cacheHitRate || 0) * 100
          const cached = s.avgCachedTokens || 0
          const color = stratColor(s.strategy)
          return (
            <g key={s.strategy}>
              <rect x={gx} y={y0 - hitPct / 100 * h} width={halfBar} height={hitPct / 100 * h} fill={color} opacity=".8" />
              <rect x={gx + halfBar + 2} y={y0 - cached / maxCached * h} width={halfBar} height={cached / maxCached * h} fill={color} opacity=".4" stroke={color} strokeWidth=".7" strokeDasharray="2 1" />
              <text x={gx + pairW / 2} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
            </g>
          )
        })}
        <LegendBox x={x0 + w - 164} y={y0 - h + 12} columns={2} items={[
          { label: 'Hit Rate', fill: BLUE, stroke: BLUE },
          { label: 'Cached Tok', fill: BLUE + '66', stroke: BLUE },
        ]} />
      </>}
    </Figure>
  )
}

/* ── Figure 6: Load Fairness Heatmap ─────────────────────────── */

function LoadFairnessFigure({ summaries }) {
  const replicas = [...new Set(summaries.flatMap(s => Object.keys(s.replicaCounts || {})))].sort()
  if (!replicas.length) return null
  const n = summaries.length
  const x0 = 100, y0 = 50, cellW = Math.min(72, 440 / Math.max(1, replicas.length)), cellH = 26
  const figW = x0 + replicas.length * cellW + 90
  const figH = y0 + n * cellH + 36

  return (
    <Figure id="fig-fairness" title="Fig. 6: Replica Load Distribution and Fairness Index" width={Math.max(420, figW)} height={Math.max(160, figH)}>
      {() => <>
        {/* Column headers */}
        {replicas.map((r, j) => (
          <text key={r} x={x0 + j * cellW + cellW / 2} y={y0 - 8} textAnchor="middle" fontSize="9.5" fill="#000" fontWeight="700">
            {r.replace('llm-replica-', 'R')}
          </text>
        ))}
        <text x={x0 + replicas.length * cellW + 20} y={y0 - 8} fontSize="9" fill="#000" fontWeight="700">Jain's FI</text>
        {summaries.map((s, i) => {
          const total = Object.values(s.replicaCounts || {}).reduce((a, b) => a + b, 0) || 1
          const fy = y0 + i * cellH
          return (
            <g key={s.strategy}>
              <text x={x0 - 6} y={fy + cellH / 2 + 3} textAnchor="end" fontSize="9.5" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
              {replicas.map((r, j) => {
                const pct = (s.replicaCounts?.[r] || 0) / total
                const intensity = Math.round(40 + pct * 180)
                return (
                  <g key={r}>
                    <rect x={x0 + j * cellW + 1} y={fy + 1} width={cellW - 2} height={cellH - 2} rx="2"
                      fill={`rgb(${220 - intensity}, ${220 - intensity * 0.3}, ${255 - intensity * 0.5})`} stroke="#ccc" strokeWidth=".5" />
                    <text x={x0 + j * cellW + cellW / 2} y={fy + cellH / 2 + 3} textAnchor="middle" fontSize="9" fill={pct > 0.4 ? '#fff' : '#000'} fontWeight="600">
                      {Math.round(pct * 100)}%
                    </text>
                  </g>
                )
              })}
              <text x={x0 + replicas.length * cellW + 20} y={fy + cellH / 2 + 3} fontSize="9.5" fill={s.fairnessScore >= 0.9 ? GREEN : s.fairnessScore >= 0.7 ? ORANGE : RED} fontWeight="700">
                {(s.fairnessScore || 0).toFixed(3)}
              </text>
            </g>
          )
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 7 (wide): Improvement vs Round-Robin Baseline ────── */

function ImprovementFigure({ summaries }) {
  const baseline = summaries.find(s => s.strategy === 'round-robin')
  const rest = summaries.filter(s => s.strategy !== 'round-robin')
  if (!rest.length) return null

  const x0 = 100, y0 = 118, w = 600, h = 86
  const maxImprove = Math.max(1, ...rest.map(s => Math.abs(s.p95ImprovementVsBaselinePct || 0))) * 1.2
  const n = rest.length
  const barW = Math.min(42, (w - 20) / n)
  const gap = (w - n * barW) / (n + 1)

  return (
    <Figure id="fig-improvement" title="Fig. 7: p95 Latency Improvement vs Round-Robin Baseline" width={760} height={162}>
      {() => <>
        <line x1={x0} x2={x0 + w} y1={y0} y2={y0} stroke="#000" strokeWidth="1" />
        <line x1={x0} x2={x0} y1={y0 - h} y2={y0 + h * 0.3} stroke="#000" strokeWidth="1" />
        {/* Y ticks */}
        {[-30, -20, -10, 0, 10, 20, 30, 40, 50].filter(v => Math.abs(v) <= maxImprove).map(v => {
          const yy = y0 - v / maxImprove * h
          return (
            <g key={v}>
              <line x1={x0} x2={x0 + w} y1={yy} y2={yy} stroke="#ddd" strokeWidth=".5" />
              <text x={x0 - 5} y={yy + 3} textAnchor="end" fontSize="9" fill="#000">{v > 0 ? '+' : ''}{v}%</text>
            </g>
          )
        })}
        <text x={x0 - 46} y={y0 - h / 2 + 10} textAnchor="middle" fontSize="10" fontWeight="700" fill="#000" transform={`rotate(-90 ${x0 - 46} ${y0 - h / 2 + 10})`}>Improvement (%)</text>
        <text x={x0 + w / 2} y={y0 + h * 0.3 + 28} textAnchor="middle" fontSize="11" fontWeight="700" fill="#000">Routing Strategy</text>
        {rest.map((s, i) => {
          const bx = x0 + gap + i * (barW + gap)
          const val = s.p95ImprovementVsBaselinePct || 0
          const bh = Math.abs(val) / maxImprove * h
          const isPositive = val >= 0
          const color = isPositive ? GREEN : RED
          return (
            <g key={s.strategy}>
              <rect x={bx} y={isPositive ? y0 - bh : y0} width={barW} height={bh} fill={color} opacity=".8" />
              <text x={bx + barW / 2} y={isPositive ? y0 - bh - 4 : y0 + bh + 11} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">
                {val > 0 ? '+' : ''}{val.toFixed(1)}%
              </text>
              <text x={bx + barW / 2} y={y0 + h * 0.3 + 14} textAnchor="middle" fontSize="9" fill="#000" fontWeight="600">{shortName(s.strategy)}</text>
            </g>
          )
        })}
        <text x={x0 + w - 4} y={y0 - h + 6} textAnchor="end" fontSize="8.5" fill={GREEN} fontStyle="italic">better than baseline</text>
        <text x={x0 + w - 4} y={y0 + h * 0.3 - 2} textAnchor="end" fontSize="8.5" fill={RED} fontStyle="italic">worse than baseline</text>
      </>}
    </Figure>
  )
}

/* ── Figure 8 (wide): Latency Timeline Trace ─────────────────── */

function LatencyTimelineFigure({ rows }) {
  const ok = rows.filter(r => !r.error && r.status === 200)
  if (ok.length < 4) return null
  const t0 = Math.min(...ok.map(r => r.timestampMs))
  const tMax = Math.max(...ok.map(r => r.timestampMs)) - t0
  const maxLat = Math.max(1, ...ok.map(r => r.latencyMs || 0))
  const x0 = 62, y0 = 128, w = 680, h = 96
  const byStrategy = {}
  ok.forEach(r => { (byStrategy[r.strategy] ||= []).push(r) })
  const entries = Object.entries(byStrategy)

  return (
    <Figure id="fig-timeline" title="Fig. 8: Per-Request Latency Over Experiment Duration" width={800} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxLat} xLabel="Experiment Time (s)" yLabel="Latency" yTicks={5} yUnit="s" />
        {/* X-axis time ticks */}
        {Array.from({ length: 6 }, (_, i) => {
          const v = tMax * i / 5
          const xx = x0 + v / tMax * w
          return <text key={i} x={xx} y={y0 + 14} textAnchor="middle" fontSize="9" fill="#000">{(v / 1000).toFixed(0)}s</text>
        })}
        {entries.map(([strategy, arr]) => {
          const sorted = [...arr].sort((a, b) => a.timestampMs - b.timestampMs)
          return sorted.map((r, j) => {
            const cx = x0 + (r.timestampMs - t0) / tMax * w
            const cy = y0 - (r.latencyMs || 0) / maxLat * h
            return <circle key={j} cx={cx} cy={cy} r="2.2" fill={stratColor(strategy)} opacity=".55" />
          })
        })}
        <LegendBox
          x={x0 + 12} y={y0 - h + 10}
          columns={Math.min(4, entries.length)}
          items={entries.map(([s]) => ({ label: shortName(s), fill: stratColor(s), color: stratColor(s) }))}
        />
      </>}
    </Figure>
  )
}

/* ── Figure 9: Migration / Hedging Rate ──────────────────────── */

function MigrationRateFigure({ rows }) {
  const byStrategy = {}
  rows.forEach(r => {
    const s = r.strategy
    if (!byStrategy[s]) byStrategy[s] = { total: 0, hedged: 0 }
    byStrategy[s].total++
    if (r.hedged) byStrategy[s].hedged++
  })
  const entries = Object.entries(byStrategy)
  if (!entries.length) return null

  const x0 = 62, y0 = 128, w = 320, h = 96
  const maxPct = Math.max(10, ...entries.map(([, d]) => d.total > 0 ? d.hedged / d.total * 100 : 0)) * 1.15
  const n = entries.length
  const barW = Math.min(32, (w - 20) / n)
  const gap = (w - n * barW) / (n + 1)

  return (
    <Figure id="fig-migration-rate" title="Fig. 9: Request Rerouting Rate by Strategy" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxPct} xLabel="Routing Strategy" yLabel="Rerouted Requests (%)" yTicks={5} yUnit="%" />
        {entries.map(([strategy, d], i) => {
          const bx = x0 + gap + i * (barW + gap)
          const pct = d.total > 0 ? d.hedged / d.total * 100 : 0
          const bh = pct / maxPct * h
          const color = stratColor(strategy)
          const midX = bx + barW / 2
          return (
            <g key={strategy}>
              <rect x={bx} y={y0 - bh} width={barW} height={Math.max(0, bh)} fill={color} opacity=".85" />
              <text x={midX} y={y0 - bh - 4} textAnchor="middle" fontSize="8" fill="#000">
                {pct.toFixed(1)}%
              </text>
              <text x={midX} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(strategy)}</text>
              <text x={midX} y={y0 + 23} textAnchor="middle" fontSize="7" fill="#888">{d.hedged}/{d.total}</text>
            </g>
          )
        })}
      </>}
    </Figure>
  )
}

/* ── Figure 10: Hedged vs Direct Latency ─────────────────────── */

function HedgedLatencyFigure({ rows }) {
  const byStrategy = {}
  rows.forEach(r => {
    const s = r.strategy
    if (!byStrategy[s]) byStrategy[s] = { direct: [], hedged: [] }
    ;(r.hedged ? byStrategy[s].hedged : byStrategy[s].direct).push(r.latencyMs || 0)
  })
  // Only show strategies that have both hedged and direct requests
  const entries = Object.entries(byStrategy).filter(([, d]) => d.hedged.length > 0 && d.direct.length > 0)
  if (!entries.length) return null

  const x0 = 62, y0 = 128, w = 320, h = 96
  const allP95 = entries.flatMap(([, d]) => [percentile(d.direct, 0.95), percentile(d.hedged, 0.95)])
  const maxLat = Math.max(1, ...allP95) * 1.15
  const n = entries.length
  const pairW = Math.min(52, (w - 20) / n)
  const gapW = (w - n * pairW) / (n + 1)
  const halfBar = (pairW - 4) / 2

  return (
    <Figure id="fig-hedged-latency" title="Fig. 10: p95 Latency — Direct vs Rerouted Requests" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxLat} xLabel="Routing Strategy" yLabel="p95 Latency" yTicks={5} yUnit="s" />
        {entries.map(([strategy, d], i) => {
          const gx = x0 + gapW + i * (pairW + gapW)
          const directP95 = percentile(d.direct, 0.95)
          const hedgedP95 = percentile(d.hedged, 0.95)
          const color = stratColor(strategy)
          return (
            <g key={strategy}>
              <rect x={gx} y={y0 - directP95 / maxLat * h} width={halfBar} height={directP95 / maxLat * h} fill={color} opacity=".85" />
              <rect x={gx + halfBar + 2} y={y0 - hedgedP95 / maxLat * h} width={halfBar} height={hedgedP95 / maxLat * h} fill={color} opacity=".4" stroke={color} strokeWidth=".7" strokeDasharray="2 1" />
              <text x={gx + pairW / 2} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(strategy)}</text>
            </g>
          )
        })}
        <LegendBox x={x0 + w - 150} y={y0 - h + 12} columns={2} items={[
          { label: 'Direct', fill: GREY, stroke: GREY },
          { label: 'Rerouted', fill: GREY + '66', stroke: GREY },
        ]} />
      </>}
    </Figure>
  )
}

/* ── Figure 11: Migration Cost-Benefit (MELL) ────────────────── */

function MigrationCostBenefitFigure({ rows }) {
  // For MELL strategies, compare queue wait (direct) vs rerouted latency
  const mellRows = rows.filter(r => r.strategy === 'mell' || r.strategy === 'mell-bin-pack')
  if (mellRows.length < 2) return null

  const byStrategy = {}
  mellRows.forEach(r => {
    const s = r.strategy
    if (!byStrategy[s]) byStrategy[s] = { direct: [], hedged: [], queueWaits: [] }
    if (r.hedged) {
      byStrategy[s].hedged.push(r.latencyMs || 0)
    } else {
      byStrategy[s].direct.push(r.latencyMs || 0)
    }
    if (r.queueWaitMs > 0) byStrategy[s].queueWaits.push(r.queueWaitMs)
  })

  const entries = Object.entries(byStrategy)
  const x0 = 62, y0 = 128, w = 320, h = 96
  const metrics = entries.flatMap(([, d]) => [
    mean(d.direct), mean(d.hedged), percentile(d.queueWaits, 0.95)
  ].filter(v => v > 0))
  const maxVal = Math.max(1, ...metrics) * 1.15
  const n = entries.length
  const groupW = Math.min(120, (w - 20) / n)
  const groupGap = (w - n * groupW) / (n + 1)
  const barW = (groupW - 8) / 3

  return (
    <Figure id="fig-migration-cost" title="Fig. 11: MELL Migration Cost-Benefit Analysis" width={420} height={172}>
      {() => <>
        <Axis x={x0} y={y0} w={w} h={h} yMax={maxVal} xLabel="MELL Strategy Variant" yLabel="Avg Latency" yTicks={5} yUnit="s" />
        {entries.map(([strategy, d], i) => {
          const gx = x0 + groupGap + i * (groupW + groupGap)
          const directAvg = mean(d.direct)
          const hedgedAvg = mean(d.hedged)
          const qwP95 = percentile(d.queueWaits, 0.95)
          const color = stratColor(strategy)
          return (
            <g key={strategy}>
              {directAvg > 0 && <rect x={gx} y={y0 - directAvg / maxVal * h} width={barW} height={directAvg / maxVal * h} fill={color} opacity=".85" />}
              {hedgedAvg > 0 && <rect x={gx + barW + 2} y={y0 - hedgedAvg / maxVal * h} width={barW} height={hedgedAvg / maxVal * h} fill={ORANGE} opacity=".75" />}
              {qwP95 > 0 && <rect x={gx + (barW + 2) * 2} y={y0 - qwP95 / maxVal * h} width={barW} height={qwP95 / maxVal * h} fill={RED} opacity=".5" stroke={RED} strokeWidth=".5" strokeDasharray="2 1" />}
              <text x={gx + groupW / 2} y={y0 + 14} textAnchor="middle" fontSize="8.5" fill="#000" fontWeight="600">{shortName(strategy)}</text>
            </g>
          )
        })}
        <LegendBox x={x0 + w - 210} y={y0 - h + 12} columns={3} items={[
          { label: 'Direct', fill: GREY },
          { label: 'Rerouted', fill: ORANGE },
          { label: 'Queue Wait', fill: RED + '80', stroke: RED },
        ]} />
      </>}
    </Figure>
  )
}

/* ── Main export ─────────────────────────────────────────────── */

export default function PaperMetrics({ job }) {
  const summaries = useMemo(() => job?.summaries || [], [job])
  const rows = useMemo(() => (job?.rows || []).filter(r => r.status === 200 && !r.error), [job])

  if (!summaries.length) return null

  const hasHedged = rows.some(r => r.hedged)
  const hasMell = rows.some(r => r.strategy === 'mell' || r.strategy === 'mell-bin-pack')

  return (
    <div className="tools-card" style={{ background:'#efefef', borderColor:'#d7d7d7', display:'flex', flexDirection:'column', gap:12 }}>
      <div style={{ color:'#111', fontFamily:PAPER_FONT, fontWeight:800, fontSize:18 }}>
        Publication Figures
        <span style={{ marginLeft:10, color:'#555', fontSize:12, fontWeight:400 }}>paper-ready with PNG / PDF export</span>
      </div>
      <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(400px,1fr))', gap:12 }}>
        <LatencyComparisonFigure summaries={summaries} />
        <TtftComparisonFigure summaries={summaries} />
        <ThroughputLatencyFigure summaries={summaries} />
        <CacheEffectivenessFigure summaries={summaries} />
      </div>
      {rows.length > 1 && (
        <LatencyEcdfFigure rows={rows} />
      )}
      <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(400px,1fr))', gap:12 }}>
        <LoadFairnessFigure summaries={summaries} />
        <ImprovementFigure summaries={summaries} />
      </div>
      {rows.length > 0 && (
        <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(400px,1fr))', gap:12 }}>
          <MigrationRateFigure rows={rows} />
          {hasHedged && <HedgedLatencyFigure rows={rows} />}
          {hasMell && <MigrationCostBenefitFigure rows={rows} />}
        </div>
      )}
      {rows.length > 3 && (
        <LatencyTimelineFigure rows={rows} />
      )}
    </div>
  )
}
