import { useEffect, useState } from 'react'

const STRATEGIES = [
  'round-robin', 'random', 'power-of-two', 'least-queue',
  'intelligent-no-cache', 'intelligent', 'cache-affinity', 'mell', 'mell-bin-pack',
]
const EXPERIMENTS = [
  ['E1_load_ramp', 'Load ramp'],
  ['E2_cache_reuse', 'Cache reuse'],
  ['E3_cold_vs_warm', 'Cold vs warm'],
  ['E4_burst', 'Burst spike'],
  ['E5_long_context', 'Long context'],
  ['E6_eviction_policy', 'Eviction policy'],
  ['E7_heterogeneous', 'Heterogeneous'],
  ['E8_fairness', 'Fairness'],
]
const POLICIES = ['knapsack', 'weighted', 'lru']

const fmtMs = v => v >= 1000 ? (v / 1000).toFixed(2) + 's' : Math.round(v) + 'ms'
const fmtPct = v => (v || 0).toFixed(1) + '%'
const fmtRate = v => (v || 0).toFixed(1) + '/s'
const COLORS = ['#818cf8', '#34d399', '#f59e0b', '#f87171', '#22d3ee', '#a78bfa', '#fb923c', '#4ade80', '#f472b6']

function Bar({ value, max, color = 'var(--indigo-l)' }) {
  const pct = max > 0 ? Math.max(2, Math.min(100, value / max * 100)) : 0
  return (
    <div style={{ height: 7, background: 'rgba(255,255,255,.07)', borderRadius: 4, overflow: 'hidden' }}>
      <div style={{ height: '100%', width: `${pct}%`, background: color, borderRadius: 4 }} />
    </div>
  )
}

function SummaryTable({ summaries }) {
  const maxP95 = Math.max(1, ...summaries.map(s => s.p95LatencyMs || 0))
  const maxTtft = Math.max(1, ...summaries.map(s => s.p95TtftMs || 0))
  return (
    <div style={{ overflowX: 'auto', border: '1px solid var(--bd)', borderRadius: 8 }}>
      <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: '.72rem' }}>
        <thead style={{ background: 'rgba(15,15,25,.97)' }}>
          <tr>
            {['Strategy','Policy','OK','p95','95% CI','TTFT p95','Cache','Evict','Fair','RPS','vs RR','Meaning'].map(h => (
              <th key={h} style={{ padding: '7px 8px', color: 'var(--dim)', textAlign: 'left', borderBottom: '1px solid var(--bd)', whiteSpace: 'nowrap' }}>{h}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {summaries.map(s => (
            <tr key={`${s.strategy}-${s.evictionPolicy}`} style={{ borderBottom: '1px solid rgba(255,255,255,.04)' }}>
              <td style={{ padding: '7px 8px', fontWeight: 800, color: 'var(--indigo-l)', whiteSpace: 'nowrap' }}>{s.strategy}</td>
              <td style={{ padding: '7px 8px', color: 'var(--fg)' }}>{s.evictionPolicy}</td>
              <td style={{ padding: '7px 8px', color: s.errors ? 'var(--yellow)' : 'var(--green)', fontFamily: 'JetBrains Mono,monospace' }}>{s.successes}/{s.requests}</td>
              <td style={{ padding: '7px 8px', minWidth: 110 }}><Bar value={s.p95LatencyMs} max={maxP95} color="var(--yellow)" /><span style={{ fontFamily:'JetBrains Mono,monospace' }}>{fmtMs(s.p95LatencyMs)}</span></td>
              <td style={{ padding: '7px 8px', color: 'var(--dim)', whiteSpace: 'nowrap' }}>{fmtMs(s.p95CiLowMs)} - {fmtMs(s.p95CiHighMs)}</td>
              <td style={{ padding: '7px 8px', minWidth: 110 }}><Bar value={s.p95TtftMs} max={maxTtft} /><span style={{ fontFamily:'JetBrains Mono,monospace' }}>{fmtMs(s.p95TtftMs)}</span></td>
              <td style={{ padding: '7px 8px', color: 'var(--green)', fontFamily: 'JetBrains Mono,monospace' }}>{Math.round((s.cacheHitRate || 0) * 100)}%</td>
              <td style={{ padding: '7px 8px', color: s.evictionRate ? 'var(--yellow)' : 'var(--dim)', fontFamily: 'JetBrains Mono,monospace' }}>{Math.round((s.evictionRate || 0) * 100)}%</td>
              <td style={{ padding: '7px 8px', color: s.fairnessScore > .8 ? 'var(--green)' : 'var(--yellow)', fontFamily: 'JetBrains Mono,monospace' }}>{(s.fairnessScore || 0).toFixed(2)}</td>
              <td style={{ padding: '7px 8px', fontFamily: 'JetBrains Mono,monospace' }}>{fmtRate(s.throughputRps)}</td>
              <td style={{ padding: '7px 8px', color: s.p95ImprovementVsBaselinePct >= 0 ? 'var(--green)' : 'var(--red)', fontFamily: 'JetBrains Mono,monospace' }}>{fmtPct(s.p95ImprovementVsBaselinePct)}</td>
              <td style={{ padding: '7px 8px', color: 'var(--dim)', minWidth: 260 }}>{s.interpretation}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

function ReplicaBars({ summaries }) {
  return (
    <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(260px,1fr))', gap:10 }}>
      {summaries.map(s => {
        const total = Object.values(s.replicaCounts || {}).reduce((a,b)=>a+b,0)
        return (
          <div key={`${s.strategy}-${s.evictionPolicy}`} style={{ background:'rgba(0,0,0,.22)', border:'1px solid var(--bd)', borderRadius:8, padding:'10px 12px' }}>
            <div style={{ fontWeight:800, color:'var(--indigo-l)', fontSize:'.78rem', marginBottom:6 }}>{s.strategy}</div>
            {Object.entries(s.replicaCounts || {}).map(([rid,count], i) => (
              <div key={rid} style={{ display:'grid', gridTemplateColumns:'76px 1fr 34px', gap:6, alignItems:'center', marginBottom:4 }}>
                <span style={{ fontSize:'.66rem', color:'var(--dim)', fontFamily:'JetBrains Mono,monospace' }}>{rid.replace('llm-replica-','r')}</span>
                <Bar value={count} max={Math.max(1,total)} color={['#818cf8','#34d399','#f59e0b','#f87171'][i%4]} />
                <span style={{ fontSize:'.66rem', textAlign:'right', color:'var(--fg)' }}>{count}</span>
              </div>
            ))}
          </div>
        )
      })}
    </div>
  )
}

const metricValue = (s, key) => Number(s?.[key] || 0)
const labelFor = s => `${s.strategy}${s.evictionPolicy ? `:${s.evictionPolicy}` : ''}`
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v))

function quantile(values, q) {
  if (!values.length) return 0
  const sorted = [...values].sort((a,b)=>a-b)
  const idx = (sorted.length - 1) * q
  const lo = Math.floor(idx)
  const hi = Math.ceil(idx)
  if (lo === hi) return sorted[lo]
  return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo)
}

function niceTicks(max, n = 5) {
  const ceiling = Math.max(1, max)
  return Array.from({ length: n }, (_, i) => ceiling * i / (n - 1))
}

function fmtNum(v, unit = '') {
  if (unit === 'ms') return fmtMs(v)
  if (unit === '%') return Math.round(v) + '%'
  if (v >= 1000) return (v / 1000).toFixed(1) + 'k'
  if (v >= 10) return v.toFixed(0)
  return v.toFixed(2)
}

function FigureFrame({ title, subtitle, children, height = 330, wide = false }) {
  return (
    <div style={{ background:'linear-gradient(180deg,rgba(255,255,255,.035),rgba(0,0,0,.22))', border:'1px solid var(--bd)', borderRadius:8, padding:'13px 14px', gridColumn: wide ? '1 / -1' : 'auto' }}>
      <div style={{ display:'flex', justifyContent:'space-between', gap:12, alignItems:'baseline' }}>
        <div style={{ fontWeight:900, color:'var(--tx)', fontSize:'.84rem', letterSpacing:'.01em' }}>{title}</div>
        <div style={{ color:'var(--muted)', fontFamily:'JetBrains Mono,monospace', fontSize:'.58rem' }}>figure</div>
      </div>
      {subtitle && <div style={{ color:'var(--dim)', fontSize:'.68rem', marginTop:3, marginBottom:10, lineHeight:1.35 }}>{subtitle}</div>}
      <svg viewBox={`0 0 760 ${height}`} width="100%" height={height} role="img" style={{ display:'block', overflow:'visible' }}>
        {children}
      </svg>
    </div>
  )
}

function Legend({ items, x = 540, y = 18 }) {
  return (
    <g>
      {items.map(([label, color], i) => (
        <g key={label} transform={`translate(${x},${y + i * 15})`}>
          <line x1="0" y1="0" x2="18" y2="0" stroke={color} strokeWidth="3" />
          <text x="24" y="4" fill="rgba(255,255,255,.68)" fontSize="10">{label}</text>
        </g>
      ))}
    </g>
  )
}

function Axis({ x=64, y=248, w=640, h=190, yLabel='', xLabel='', max=1, unit='', ticks=5 }) {
  const vals = niceTicks(max, ticks)
  return (
    <>
      <line x1={x} y1={y} x2={x+w} y2={y} stroke="rgba(255,255,255,.28)" />
      <line x1={x} y1={y-h} x2={x} y2={y} stroke="rgba(255,255,255,.28)" />
      {vals.map(v => {
        const yy = y - (v / Math.max(1, max)) * h
        return (
          <g key={v}>
            <line x1={x} y1={yy} x2={x+w} y2={yy} stroke="rgba(255,255,255,.07)" strokeDasharray={v ? '3 5' : ''} />
            <text x={x-8} y={yy+4} fill="rgba(255,255,255,.48)" fontSize="10" textAnchor="end">{fmtNum(v, unit)}</text>
          </g>
        )
      })}
      {yLabel && <text x={x-48} y={y-h-18} fill="rgba(255,255,255,.62)" fontSize="11" fontWeight="700">{yLabel}</text>}
      {xLabel && <text x={x+w-8} y={y+34} fill="rgba(255,255,255,.55)" fontSize="11" textAnchor="end">{xLabel}</text>}
    </>
  )
}

function LatencyEcdf({ rows }) {
  const ok = (rows || []).filter(r => r.status === 200 && !r.error)
  if (ok.length < 2) return null
  const x0 = 64, y0 = 252, w = 640, h = 190
  const maxLat = Math.max(1, ...ok.map(r => r.latencyMs || 0))
  const byStrategy = {}
  ok.forEach(r => { (byStrategy[labelFor(r)] ||= []).push(r.latencyMs || 0) })
  const pathFor = vals => {
    const sorted = [...vals].sort((a,b)=>a-b)
    return sorted.map((v, i) => {
      const x = x0 + v / maxLat * w
      const y = y0 - (i + 1) / sorted.length * h
      return `${i ? 'L' : 'M'}${x.toFixed(1)},${y.toFixed(1)}`
    }).join(' ')
  }
  return (
    <FigureFrame title="Latency ECDF and Tail Separation" subtitle="Research papers usually show the full latency distribution, not only averages. Curves farther left and higher are better; late divergence exposes tail instability." height={330} wide>
      <Axis x={x0} y={y0} w={w} h={h} max={100} unit="%" yLabel="CDF" xLabel="latency" />
      {[.5,.9,.95,.99].map(q => (
        <line key={q} x1={x0} x2={x0+w} y1={y0-q*h} y2={y0-q*h} stroke="rgba(255,255,255,.15)" strokeDasharray="4 6" />
      ))}
      {[.5,.9,.95,.99].map(q => <text key={q} x={x0+w+8} y={y0-q*h+4} fill="rgba(255,255,255,.5)" fontSize="10">p{Math.round(q*100)}</text>)}
      {Object.entries(byStrategy).map(([strategy, vals], i) => (
        <path key={strategy} d={pathFor(vals)} fill="none" stroke={COLORS[i % COLORS.length]} strokeWidth="2.4" opacity=".95" />
      ))}
      <Legend items={Object.keys(byStrategy).slice(0, 8).map((s,i)=>[s, COLORS[i % COLORS.length]])} x={470} y={22} />
    </FigureFrame>
  )
}

function LatencyBoxPlot({ rows }) {
  const ok = (rows || []).filter(r => r.status === 200 && !r.error)
  if (!ok.length) return null
  const byStrategy = {}
  ok.forEach(r => { (byStrategy[labelFor(r)] ||= []).push(r.latencyMs || 0) })
  const entries = Object.entries(byStrategy)
  const maxLat = Math.max(1, ...ok.map(r => r.latencyMs || 0))
  const x0 = 64, y0 = 252, w = 640, h = 190
  const groupW = w / entries.length
  return (
    <FigureFrame title="Latency Distribution Box Plot" subtitle="Median, IQR, whiskers, and p95 marker per strategy/policy. This makes variability visible instead of hiding it behind a single bar." height={330}>
      <Axis x={x0} y={y0} w={w} h={h} max={maxLat} unit="ms" yLabel="latency" />
      {entries.map(([strategy, vals], i) => {
        const q1 = quantile(vals, .25), med = quantile(vals, .5), q3 = quantile(vals, .75)
        const lo = quantile(vals, .05), hi = quantile(vals, .95)
        const p95 = quantile(vals, .95)
        const cx = x0 + groupW * i + groupW / 2
        const bw = clamp(groupW * .42, 18, 46)
        const y = v => y0 - v / maxLat * h
        return (
          <g key={strategy}>
            <line x1={cx} x2={cx} y1={y(lo)} y2={y(hi)} stroke={COLORS[i % COLORS.length]} strokeWidth="2" />
            <line x1={cx-bw*.35} x2={cx+bw*.35} y1={y(lo)} y2={y(lo)} stroke={COLORS[i % COLORS.length]} strokeWidth="2" />
            <line x1={cx-bw*.35} x2={cx+bw*.35} y1={y(hi)} y2={y(hi)} stroke={COLORS[i % COLORS.length]} strokeWidth="2" />
            <rect x={cx-bw/2} y={y(q3)} width={bw} height={Math.max(2, y(q1)-y(q3))} fill={COLORS[i % COLORS.length]} opacity=".28" stroke={COLORS[i % COLORS.length]} />
            <line x1={cx-bw/2} x2={cx+bw/2} y1={y(med)} y2={y(med)} stroke="white" strokeWidth="2" />
            <circle cx={cx} cy={y(p95)} r="3.5" fill="var(--yellow)" />
            <text x={cx} y={y0+20} fill="rgba(255,255,255,.68)" fontSize="10" textAnchor="end" transform={`rotate(-35 ${cx} ${y0+20})`}>{strategy}</text>
          </g>
        )
      })}
    </FigureFrame>
  )
}

function ConfidenceForest({ summaries }) {
  if (!summaries.length) return null
  const max = Math.max(1, ...summaries.map(s => Math.max(s.p95CiHighMs || 0, s.p95LatencyMs || 0)))
  const x0 = 164, y0 = 72, w = 520, rowH = 28
  return (
    <FigureFrame title="p95 Latency with 95% Confidence Interval" subtitle="Forest plot for statistical comparison. A strategy is only convincing when the interval improves against baseline, not just the point estimate." height={Math.max(260, 105 + summaries.length * rowH)}>
      <line x1={x0} y1={52} x2={x0+w} y2={52} stroke="rgba(255,255,255,.24)" />
      {niceTicks(max, 6).map(v => {
        const x = x0 + v / max * w
        return (
          <g key={v}>
            <line x1={x} x2={x} y1={52} y2={80 + summaries.length * rowH} stroke="rgba(255,255,255,.07)" />
            <text x={x} y={44} fill="rgba(255,255,255,.5)" fontSize="10" textAnchor="middle">{fmtMs(v)}</text>
          </g>
        )
      })}
      {summaries.map((s, i) => {
        const y = y0 + i * rowH
        const lo = x0 + (s.p95CiLowMs || s.p95LatencyMs || 0) / max * w
        const hi = x0 + (s.p95CiHighMs || s.p95LatencyMs || 0) / max * w
        const mid = x0 + (s.p95LatencyMs || 0) / max * w
        return (
          <g key={labelFor(s)}>
            <text x={x0-10} y={y+4} fill="rgba(255,255,255,.68)" fontSize="10" textAnchor="end">{s.strategy}</text>
            <line x1={lo} x2={hi} y1={y} y2={y} stroke={COLORS[i % COLORS.length]} strokeWidth="3" />
            <line x1={lo} x2={lo} y1={y-6} y2={y+6} stroke={COLORS[i % COLORS.length]} />
            <line x1={hi} x2={hi} y1={y-6} y2={y+6} stroke={COLORS[i % COLORS.length]} />
            <circle cx={mid} cy={y} r="5" fill={COLORS[i % COLORS.length]} stroke="rgba(255,255,255,.65)" />
            <text x={hi+8} y={y+4} fill="rgba(255,255,255,.5)" fontSize="10">{fmtPct(s.p95ImprovementVsBaselinePct)}</text>
          </g>
        )
      })}
    </FigureFrame>
  )
}

function MetricHeatmap({ summaries }) {
  if (!summaries.length) return null
  const metrics = [
    { label:'p95 latency', fn:s => s.p95LatencyMs, higherBetter:false, unit:'ms', weight:2.0 },
    { label:'TTFT p95', fn:s => s.p95TtftMs, higherBetter:false, unit:'ms', weight:1.6 },
    { label:'cache hit', fn:s => (s.cacheHitRate || 0) * 100, higherBetter:true, unit:'%', weight:1.1 },
    { label:'eviction', fn:s => (s.evictionRate || 0) * 100, higherBetter:false, unit:'%', weight:.8 },
    { label:'fairness', fn:s => (s.fairnessScore || 0) * 100, higherBetter:true, unit:'%', weight:1.0 },
    { label:'throughput', fn:s => s.throughputRps, higherBetter:true, unit:'/s', weight:1.4 },
    { label:'tail amp', fn:s => s.tailAmplification, higherBetter:false, unit:'x', weight:1.2 },
  ]
  const domains = metrics.map(({ fn }) => {
    const vals = summaries.map(fn)
    return [Math.min(...vals), Math.max(...vals)]
  })
  const scoreFor = (s, metric, idx) => {
    const [min, max] = domains[idx]
    const raw = metric.fn(s) || 0
    const norm = max === min ? .5 : (raw - min) / (max - min)
    return metric.higherBetter ? norm : 1 - norm
  }
  const composite = s => {
    const totalWeight = metrics.reduce((acc, m) => acc + m.weight, 0)
    return metrics.reduce((acc, m, i) => acc + scoreFor(s, m, i) * m.weight, 0) / totalWeight
  }
  const ranked = [...summaries].sort((a,b) => composite(b) - composite(a))
  const colorFor = score => {
    const stops = [
      [0.0, [166, 63, 111]],
      [0.5, [123, 119, 124]],
      [1.0, [93, 160, 121]],
    ]
    const upper = stops.find(([p]) => score <= p) || stops[2]
    const lower = stops[Math.max(0, stops.indexOf(upper) - 1)]
    const t = upper[0] === lower[0] ? 0 : (score - lower[0]) / (upper[0] - lower[0])
    const rgb = lower[1].map((v, i) => Math.round(v + (upper[1][i] - v) * t))
    return `rgb(${rgb[0]},${rgb[1]},${rgb[2]})`
  }
  const valueText = (raw, unit) => {
    if (unit === 'ms') return Math.round(raw) + ' ms'
    if (unit === '%') return Math.round(raw) + '%'
    if (unit === 'x') return raw.toFixed(2) + 'x'
    if (unit === '/s') return raw.toFixed(1) + '/s'
    return raw.toFixed(1)
  }
  const x0 = 178, y0 = 72, cellW = 72, cellH = 32
  const scoreX = x0 + metrics.length * cellW + 18
  const height = Math.max(318, 128 + ranked.length * cellH)
  return (
    <FigureFrame title="Ranked Metric Matrix" subtitle="Rows are sorted by weighted composite score. Each color is normalized within the current experiment: green means better for that metric, magenta means worse. Cell text shows raw measured values." height={height} wide>
      <text x={26} y={42} fill="rgba(255,255,255,.45)" fontSize="10" fontWeight="800">rank</text>
      <text x={x0-10} y={42} fill="rgba(255,255,255,.45)" fontSize="10" fontWeight="800" textAnchor="end">strategy / policy</text>
      {metrics.map(({ label, higherBetter }, j) => (
        <g key={label}>
          <text x={x0 + j*cellW + cellW/2} y={38} fill="rgba(255,255,255,.72)" fontSize="10" textAnchor="middle">{label}</text>
          <text x={x0 + j*cellW + cellW/2} y={52} fill="rgba(255,255,255,.36)" fontSize="9" textAnchor="middle">{higherBetter ? 'higher better' : 'lower better'}</text>
        </g>
      ))}
      <text x={scoreX} y={42} fill="rgba(255,255,255,.55)" fontSize="10" fontWeight="800">score</text>
      {ranked.map((s, i) => {
        const rowScore = composite(s)
        return (
          <g key={labelFor(s)}>
            <rect x={18} y={y0+i*cellH-3} width="724" height={cellH-2} rx="4" fill={i % 2 ? 'rgba(255,255,255,.025)' : 'rgba(255,255,255,.045)'} />
            <text x={38} y={y0+i*cellH+17} fill={i === 0 ? 'var(--green)' : 'rgba(255,255,255,.58)'} fontSize="11" fontWeight="900" textAnchor="middle">#{i+1}</text>
            <text x={x0-10} y={y0+i*cellH+17} fill="rgba(255,255,255,.78)" fontSize="10.5" textAnchor="end">{labelFor(s)}</text>
            {metrics.map((metric, j) => {
              const { label, fn, unit } = metric
              const [min, max] = domains[j]
              const raw = fn(s) || 0
              const score = scoreFor(s, metric, j)
              const barW = Math.max(3, (cellW - 12) * score)
              const textFill = score > .62 ? '#06110c' : 'rgba(255,255,255,.88)'
              return (
                <g key={label}>
                  <rect x={x0+j*cellW+2} y={y0+i*cellH+2} width={cellW-6} height={cellH-8} rx="4" fill="rgba(255,255,255,.055)" />
                  <rect x={x0+j*cellW+2} y={y0+i*cellH+2} width={barW} height={cellH-8} rx="4" fill={colorFor(score)} opacity=".95" />
                  <text x={x0+j*cellW+cellW/2} y={y0+i*cellH+17} fill={textFill} fontSize="9.5" fontWeight="850" textAnchor="middle">{valueText(raw, unit)}</text>
                </g>
              )
            })}
            <rect x={scoreX} y={y0+i*cellH+3} width="78" height="10" rx="5" fill="rgba(255,255,255,.07)" />
            <rect x={scoreX} y={y0+i*cellH+3} width={78*rowScore} height="10" rx="5" fill={colorFor(rowScore)} />
            <text x={scoreX+88} y={y0+i*cellH+12} fill="rgba(255,255,255,.72)" fontSize="10" fontFamily="JetBrains Mono,monospace">{Math.round(rowScore * 100)}</text>
          </g>
        )
      })}
      <g transform={`translate(${x0},${y0 + ranked.length*cellH + 28})`}>
        <text x="0" y="5" fill="rgba(255,255,255,.48)" fontSize="10">worse</text>
        {[0,.1,.2,.3,.4,.5,.6,.7,.8,.9,1].map((v, i) => <rect key={v} x={48+i*19} y="-6" width="18" height="10" fill={colorFor(v)} />)}
        <text x="265" y="5" fill="rgba(255,255,255,.48)" fontSize="10">better</text>
        <text x="366" y="5" fill="rgba(255,255,255,.38)" fontSize="10">Composite weights emphasize p95, TTFT, throughput, and tail amplification.</text>
      </g>
    </FigureFrame>
  )
}

function TradeoffRadar({ summaries }) {
  if (!summaries.length) return null
  const metrics = [
    ['tail', s => 1 / Math.max(1, s.p95LatencyMs || 1)],
    ['TTFT', s => 1 / Math.max(1, s.p95TtftMs || 1)],
    ['cache', s => s.cacheHitRate || 0],
    ['fair', s => s.fairnessScore || 0],
    ['rps', s => s.throughputRps || 0],
  ]
  const maxes = metrics.map(([,fn]) => Math.max(.0001, ...summaries.map(fn)))
  const cx = 365, cy = 166, radius = 112
  const point = (idx, value) => {
    const angle = -Math.PI / 2 + idx * 2 * Math.PI / metrics.length
    return [cx + Math.cos(angle) * value * radius, cy + Math.sin(angle) * value * radius]
  }
  return (
    <FigureFrame title="Strategy Pareto Radar" subtitle="Higher is better on every axis after normalization. Broad, balanced polygons indicate fewer hidden trade-offs." height={330}>
      {[.25,.5,.75,1].map(r => (
        <polygon key={r} points={metrics.map((_,i)=>point(i,r).join(',')).join(' ')} fill="none" stroke="rgba(255,255,255,.08)" />
      ))}
      {metrics.map(([name], i) => {
        const [x, y] = point(i, 1.12)
        const [lx, ly] = point(i, 1)
        return (
          <g key={name}>
            <line x1={cx} y1={cy} x2={lx} y2={ly} stroke="rgba(255,255,255,.1)" />
            <text x={x} y={y+4} fill="rgba(255,255,255,.66)" fontSize="11" textAnchor="middle">{name}</text>
          </g>
        )
      })}
      {summaries.slice(0, 6).map((s, i) => {
        const points = metrics.map(([,fn], j) => point(j, (fn(s) || 0) / maxes[j]).join(',')).join(' ')
        return <polygon key={labelFor(s)} points={points} fill={COLORS[i % COLORS.length]} opacity=".12" stroke={COLORS[i % COLORS.length]} strokeWidth="2" />
      })}
      <Legend items={summaries.slice(0, 6).map((s,i)=>[s.strategy, COLORS[i % COLORS.length]])} x={520} y={48} />
    </FigureFrame>
  )
}

function TtftCacheScatter({ summaries }) {
  if (!summaries.length) return null
  const maxX = Math.max(1, ...summaries.map(s => s.avgCachedTokens || 0))
  const maxY = Math.max(1, ...summaries.map(s => s.p95TtftMs || 0))
  const x0 = 64, y0 = 252, w = 640, h = 190
  const medX = quantile(summaries.map(s => s.avgCachedTokens || 0), .5)
  const medY = quantile(summaries.map(s => s.p95TtftMs || 0), .5)
  return (
    <FigureFrame title="Cache Reuse vs First Token Latency" subtitle="Top-left is bad, bottom-right is ideal. Bubble size is cache hit rate; color identifies strategy/policy." height={330}>
      <Axis x={x0} y={y0} w={w} h={h} max={maxY} unit="ms" yLabel="TTFT p95" xLabel="avg cached tokens" />
      <line x1={x0 + medX/maxX*w} x2={x0 + medX/maxX*w} y1={y0-h} y2={y0} stroke="rgba(255,255,255,.12)" strokeDasharray="5 5" />
      <line x1={x0} x2={x0+w} y1={y0 - medY/maxY*h} y2={y0 - medY/maxY*h} stroke="rgba(255,255,255,.12)" strokeDasharray="5 5" />
      <text x={x0+w-126} y={y0-h+16} fill="rgba(34,197,94,.85)" fontSize="11" fontWeight="800">high reuse / low TTFT</text>
      {summaries.map((s, i) => {
        const cx = x0 + (s.avgCachedTokens || 0) / maxX * w
        const cy = y0 - (s.p95TtftMs || 0) / maxY * h
        const r = 5 + (s.cacheHitRate || 0) * 9
        return (
          <g key={labelFor(s)}>
            <circle cx={cx} cy={cy} r={r} fill={COLORS[i % COLORS.length]} opacity=".78" stroke="rgba(255,255,255,.65)" />
            <text x={cx + r + 4} y={cy + 4} fill="rgba(255,255,255,.78)" fontSize="10">{s.strategy}</text>
          </g>
        )
      })}
    </FigureFrame>
  )
}

function TimelineChart({ rows }) {
  const ok = (rows || []).filter(r => !r.error && r.status === 200)
  if (ok.length < 2) return null
  const t0 = Math.min(...ok.map(r => r.timestampMs))
  const t1 = Math.max(...ok.map(r => r.timestampMs))
  const maxLat = Math.max(1, ...ok.map(r => r.latencyMs || 0))
  const x0 = 64, y0 = 252, w = 640, h = 190
  const byStrategy = {}
  ok.forEach(r => { (byStrategy[labelFor(r)] ||= []).push(r) })
  const pathFor = arr => arr.sort((a,b)=>a.timestampMs-b.timestampMs).map((r,i) => {
    const x = x0 + (r.timestampMs - t0) / Math.max(1, t1 - t0) * w
    const y = y0 - (r.latencyMs || 0) / maxLat * h
    return `${i ? 'L' : 'M'}${x.toFixed(1)},${y.toFixed(1)}`
  }).join(' ')
  return (
    <FigureFrame title="Latency Trace Over Experiment Time" subtitle="A temporal trace catches burst collapse, recovery behavior, and scheduler instability that aggregate statistics miss." height={330} wide>
      <Axis x={x0} y={y0} w={w} h={h} max={maxLat} unit="ms" yLabel="latency" xLabel="experiment time" />
      {Object.entries(byStrategy).map(([strategy, arr], i) => (
        <g key={strategy}>
          <path d={pathFor(arr)} fill="none" stroke={COLORS[i % COLORS.length]} strokeWidth="2" opacity=".9" />
        </g>
      ))}
      <Legend items={Object.keys(byStrategy).slice(0, 8).map((s,i)=>[s, COLORS[i % COLORS.length]])} x={470} y={22} />
    </FigureFrame>
  )
}

function TokenDistribution({ rows }) {
  const ok = (rows || []).filter(r => r.status === 200)
  if (!ok.length) return null
  const buckets = [0, 16, 32, 64, 128, 256, 512, 1024]
  const countFor = (key, lo, hi) => ok.filter(r => (r[key] || 0) >= lo && (r[key] || 0) < hi).length
  const max = Math.max(1, ...buckets.slice(0,-1).flatMap((b,i) => [countFor('promptTokens', b, buckets[i+1]), countFor('outputTokens', b, buckets[i+1])]))
  const x0 = 64, y0 = 252, h = 190, groupW = 640 / (buckets.length - 1)
  return (
    <FigureFrame title="Workload Token-Length Characterization" subtitle="Scheduling and KV-eviction quality depends strongly on prompt/output length distribution; this mirrors paper workload characterization figures." height={330}>
      <Axis x={x0} y={y0} h={h} max={max} yLabel="count" xLabel="token bucket" />
      {buckets.slice(0,-1).map((b,i) => {
        const prompt = countFor('promptTokens', b, buckets[i+1])
        const output = countFor('outputTokens', b, buckets[i+1])
        const gx = x0 + i * groupW + 12
        return (
          <g key={b}>
            <rect x={gx} y={y0 - prompt/max*h} width="16" height={prompt/max*h} fill="#818cf8" rx="2" />
            <rect x={gx+19} y={y0 - output/max*h} width="16" height={output/max*h} fill="#34d399" rx="2" />
            <text x={gx-2} y={235} fill="rgba(255,255,255,.55)" fontSize="10">{b}-{buckets[i+1]}</text>
          </g>
        )
      })}
      <text x={520} y={22} fill="#818cf8" fontSize="11">prompt</text>
      <text x={580} y={22} fill="#34d399" fontSize="11">response</text>
    </FigureFrame>
  )
}

function ReplicaAllocationMatrix({ summaries }) {
  if (!summaries.length) return null
  const replicas = [...new Set(summaries.flatMap(s => Object.keys(s.replicaCounts || {})))].sort()
  if (!replicas.length) return null
  const x0 = 160, y0 = 62, cellW = Math.min(104, 520 / Math.max(1, replicas.length)), cellH = 30
  return (
    <FigureFrame title="Replica Allocation Matrix" subtitle="Shows whether a routing strategy is concentrating load or spreading requests. This is the operational counterpart to fairness score." height={Math.max(250, 96 + summaries.length * cellH)}>
      {replicas.map((r, j) => <text key={r} x={x0+j*cellW+cellW/2} y={38} fill="rgba(255,255,255,.62)" fontSize="10" textAnchor="middle">{r.replace('llm-replica-', 'r')}</text>)}
      {summaries.map((s, i) => {
        const total = Object.values(s.replicaCounts || {}).reduce((a,b)=>a+b,0) || 1
        return (
          <g key={labelFor(s)}>
            <text x={x0-10} y={y0+i*cellH+18} fill="rgba(255,255,255,.72)" fontSize="10" textAnchor="end">{s.strategy}</text>
            {replicas.map((r, j) => {
              const pct = (s.replicaCounts?.[r] || 0) / total
              return (
                <g key={r}>
                  <rect x={x0+j*cellW} y={y0+i*cellH} width={cellW-4} height={cellH-4} rx="3" fill="#818cf8" opacity={.12 + pct * .8} />
                  <text x={x0+j*cellW+cellW/2} y={y0+i*cellH+17} fill="rgba(255,255,255,.8)" fontSize="10" textAnchor="middle">{Math.round(pct*100)}%</text>
                </g>
              )
            })}
          </g>
        )
      })}
    </FigureFrame>
  )
}

function ResearchCharts({ job }) {
  const summaries = job?.summaries || []
  const rows = job?.rows || []
  if (!summaries.length) return null
  return (
    <div style={{ display:'grid', gridTemplateColumns:'repeat(auto-fit,minmax(520px,1fr))', gap:12 }}>
      <MetricHeatmap summaries={summaries} />
      <LatencyEcdf rows={rows} />
      <ConfidenceForest summaries={summaries} />
      <LatencyBoxPlot rows={rows} />
      <TimelineChart rows={rows} />
      <TtftCacheScatter summaries={summaries} />
      <TradeoffRadar summaries={summaries} />
      <TokenDistribution rows={rows} />
      <ReplicaAllocationMatrix summaries={summaries} />
    </div>
  )
}

export default function Experiments() {
  const [experiment, setExperiment] = useState('E2_cache_reuse')
  const [selected, setSelected] = useState(['round-robin','least-queue','intelligent','cache-affinity','mell','mell-bin-pack'])
  const [policies, setPolicies] = useState(['knapsack'])
  const [runs, setRuns] = useState(3)
  const [requests, setRequests] = useState(50)
  const [concurrency, setConcurrency] = useState(8)
  const [job, setJob] = useState(null)
  const [history, setHistory] = useState([])
  const [err, setErr] = useState('')

  const toggle = (arr, setArr, value) => setArr(arr.includes(value) ? arr.filter(x => x !== value) : [...arr, value])

  const run = async () => {
    setErr('')
    const body = { experiment, strategies: selected, evictionPolicies: policies, runsPerConfig: runs, requestsPerRun: requests, concurrency, maxOutputTokens: 48, clearCacheBetweenRuns: true, seed: 590 }
    try {
      const res = await fetch('/api/v1/experiments/run', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(body) })
      if (!res.ok) throw new Error('HTTP ' + res.status)
      setJob(await res.json())
    } catch (e) { setErr(e.message) }
  }

  useEffect(() => {
    fetch('/api/v1/experiments').then(r=>r.json()).then(setHistory).catch(()=>{})
  }, [])

  useEffect(() => {
    if (!job?.id || job.status?.startsWith('completed') || job.status?.startsWith('failed')) return
    const t = setInterval(() => {
      fetch(`/api/v1/experiments/${job.id}`).then(r=>r.json()).then(setJob).catch(e=>setErr(e.message))
    }, 1200)
    return () => clearInterval(t)
  }, [job?.id, job?.status])

  const progress = job ? job.completedRequests / Math.max(1, job.totalRequests) : 0
  const summaries = job?.summaries || []
  const winner = summaries.length ? [...summaries].sort((a,b)=>a.p95LatencyMs-b.p95LatencyMs)[0] : null

  return (
    <div className="tools-layout" style={{ maxWidth: 1240 }}>
      <div className="tools-card" style={{ display:'flex', flexDirection:'column', gap:12 }}>
        <div style={{ display:'flex', justifyContent:'space-between', alignItems:'center', gap:12 }}>
          <div>
            <div className="tools-title" style={{ margin:0 }}>Research Experiments</div>
            <div style={{ fontSize:'.72rem', color:'var(--dim)', marginTop:3 }}>Repeatable server-side workloads with raw CSV, confidence intervals, baseline effects, and interpretation.</div>
          </div>
          <button className="btn btn-danger" onClick={run} disabled={!selected.length || !policies.length || job?.status === 'running'}>Run Experiment</button>
        </div>

        {err && <div style={{ color:'var(--red)', fontSize:'.76rem' }}>{err}</div>}

        <div style={{ display:'grid', gridTemplateColumns:'1.2fr 1fr 1fr', gap:12 }}>
          <div>
            <div style={{ fontSize:'.68rem', color:'var(--dim)', marginBottom:5 }}>Experiment</div>
            <select value={experiment} onChange={e=>setExperiment(e.target.value)} style={{ width:'100%', background:'var(--s2)', color:'var(--fg)', border:'1px solid var(--bd)', borderRadius:7, padding:'7px 9px' }}>
              {EXPERIMENTS.map(([id,label]) => <option key={id} value={id}>{label}</option>)}
            </select>
          </div>
          <label style={{ fontSize:'.68rem', color:'var(--dim)' }}>Runs per config<input type="number" min="1" max="10" value={runs} onChange={e=>setRuns(+e.target.value)} style={{ display:'block', width:'100%', marginTop:5, background:'var(--s2)', color:'var(--fg)', border:'1px solid var(--bd)', borderRadius:7, padding:'7px 9px' }} /></label>
          <label style={{ fontSize:'.68rem', color:'var(--dim)' }}>Requests per run<input type="number" min="5" max="1000" value={requests} onChange={e=>setRequests(+e.target.value)} style={{ display:'block', width:'100%', marginTop:5, background:'var(--s2)', color:'var(--fg)', border:'1px solid var(--bd)', borderRadius:7, padding:'7px 9px' }} /></label>
        </div>

        <div style={{ display:'grid', gridTemplateColumns:'2fr 1fr 160px', gap:12, alignItems:'start' }}>
          <div>
            <div style={{ fontSize:'.68rem', color:'var(--dim)', marginBottom:5 }}>Strategies</div>
            <div style={{ display:'flex', gap:6, flexWrap:'wrap' }}>
              {STRATEGIES.map(s => <button key={s} onClick={()=>toggle(selected,setSelected,s)} className="btn" style={{ fontSize:'.68rem', padding:'5px 8px', color:selected.includes(s)?'var(--indigo-l)':'var(--dim)', borderColor:selected.includes(s)?'var(--indigo-l)':'var(--bd)' }}>{s}</button>)}
            </div>
          </div>
          <div>
            <div style={{ fontSize:'.68rem', color:'var(--dim)', marginBottom:5 }}>Eviction policies</div>
            <div style={{ display:'flex', gap:6, flexWrap:'wrap' }}>{POLICIES.map(p => <button key={p} onClick={()=>toggle(policies,setPolicies,p)} className="btn" style={{ fontSize:'.68rem', padding:'5px 8px', color:policies.includes(p)?'var(--green)':'var(--dim)', borderColor:policies.includes(p)?'var(--green)':'var(--bd)' }}>{p}</button>)}</div>
          </div>
          <label style={{ fontSize:'.68rem', color:'var(--dim)' }}>Concurrency<input type="number" min="1" max="128" value={concurrency} onChange={e=>setConcurrency(+e.target.value)} style={{ display:'block', width:'100%', marginTop:5, background:'var(--s2)', color:'var(--fg)', border:'1px solid var(--bd)', borderRadius:7, padding:'7px 9px' }} /></label>
        </div>
      </div>

      {job && (
        <div className="tools-card" style={{ display:'flex', flexDirection:'column', gap:10 }}>
          <div style={{ display:'flex', justifyContent:'space-between', fontSize:'.72rem', color:'var(--dim)' }}>
            <span>{job.id} · {job.status}</span>
            <span>{job.completedRequests}/{job.totalRequests}</span>
          </div>
          <div style={{ height:7, background:'rgba(255,255,255,.07)', borderRadius:4, overflow:'hidden' }}><div style={{ height:'100%', width:`${(progress*100).toFixed(1)}%`, background: job.status === 'completed' ? 'var(--green)' : 'var(--indigo-l)' }} /></div>
          {winner && <div style={{ color:'var(--green)', fontSize:'.76rem' }}>Best p95 latency: <b>{winner.strategy}</b> ({winner.evictionPolicy}) at {fmtMs(winner.p95LatencyMs)}.</div>}
          {job.status === 'completed' && <a className="btn" href={`/api/v1/experiments/${job.id}/csv`} style={{ width:120, textAlign:'center', textDecoration:'none' }}>Export CSV</a>}
        </div>
      )}

      {summaries.length > 0 && <SummaryTable summaries={summaries} />}
      {summaries.length > 0 && <ResearchCharts job={job} />}
      {summaries.length > 0 && <ReplicaBars summaries={summaries} />}

      {history.length > 0 && (
        <div className="tools-card">
          <div className="tools-title">Recent Runs</div>
          {history.slice(0, 6).map(h => (
            <button key={h.id} className="btn" onClick={() => setJob(h)} style={{ margin:'4px 6px 4px 0', fontSize:'.7rem' }}>{h.experiment} · {h.status} · {h.completedRequests}/{h.totalRequests}</button>
          ))}
        </div>
      )}
    </div>
  )
}
