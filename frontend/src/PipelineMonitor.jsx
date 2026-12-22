import React, { useEffect, useState } from 'react'
import { Activity, AlertTriangle, CheckCircle2, Database, KeyRound, Pause, Play, RefreshCw, Server, ShieldCheck } from 'lucide-react'

const KEY_STAGES = [
  ['ADMISSION', '准入限流 (Admission)'],
  ['RESERVE', 'Redis Lua 预扣'],
  ['ACCEPT_TX', 'MySQL 异步受理事务'],
  ['SQL_EPOCH_CHECK', 'Epoch FOR SHARE 校验'],
  ['OUTBOX_CLAIM', 'Outbox 租约领取'],
  ['MQ_SEND', 'RocketMQ 发送'],
  ['ORDER_TX', '消费端建单事务'],
  ['ORDER_LOCK_QUERY', '消费端库存行锁等待'],
]

export default function PipelineMonitor({ catalog, traces }) {
  const [health, setHealth] = useState(null)
  const [healthError, setHealthError] = useState('')
  const [adminToken, setAdminToken] = useState(() => sessionStorage.getItem('qupiao.admin.token') || '')
  const [statusData, setStatusData] = useState(null)
  const [pipelineData, setPipelineData] = useState(null)
  const [adminError, setAdminError] = useState('')
  const [polling, setPolling] = useState(true)
  const [tick, setTick] = useState(0)

  useEffect(() => {
    let active = true
    async function load() {
      try {
        const res = await fetch('/actuator/health', { credentials: 'same-origin' })
        const data = await res.json()
        if (active) { setHealth(data); setHealthError('') }
      } catch {
        if (active) setHealthError('无法读取 /actuator/health')
      }

      if (!adminToken.trim()) {
        if (active) { setStatusData(null); setPipelineData(null); setAdminError('') }
        return
      }
      try {
        const headers = { Authorization: `Bearer ${adminToken.trim()}` }
        const [sRes, pRes] = await Promise.all([
          fetch('/v2/admin/status', { headers }),
          fetch('/v2/admin/pipeline', { headers }),
        ])
        if (!sRes.ok || !pRes.ok) {
          throw new Error(`HTTP ${sRes.status}/${pRes.status}（需开启 upgrade.benchmark=true 并传入有效 Admin Bearer Token）`)
        }
        const [sJson, pJson] = await Promise.all([sRes.json(), pRes.json()])
        if (active) {
          setStatusData(sJson)
          setPipelineData(pJson)
          setAdminError('')
        }
      } catch (e) {
        if (active) setAdminError(e.message)
      }
    }
    load()
    if (!polling) return () => { active = false }
    const timer = setInterval(load, 2500)
    return () => { active = false; clearInterval(timer) }
  }, [adminToken, polling, tick])

  function saveToken(value) {
    setAdminToken(value)
    if (value.trim()) sessionStorage.setItem('qupiao.admin.token', value.trim())
    else sessionStorage.removeItem('qupiao.admin.token')
  }

  const invariants = statusData?.invariants
  const cache = statusData?.cache
  const queues = pipelineData?.queues
  const stages = pipelineData?.timers?.stages || {}
  const heapUsedMb = pipelineData?.runtime ? (pipelineData.runtime.heapUsedBytes / 1048576).toFixed(1) : null
  const heapMaxMb = pipelineData?.runtime ? (pipelineData.runtime.heapMaxBytes / 1048576).toFixed(0) : null

  return (
    <section className="monitor-shell" aria-label="交易运行监控台">
      <div className="monitor-header">
        <div>
          <p className="monitor-kicker"><Activity size={14} /> QUPIAO TRANSACTION TELEMETRY</p>
          <h1>交易运行监控台</h1>
          <p className="monitor-sub">实时观测服务健康、库存一致性不变量、Outbox / RocketMQ 积压与客户端请求链路</p>
        </div>
        <div className="monitor-controls">
          <span className={`health-pill ${health?.status === 'UP' ? 'up' : 'down'}`}>
            <i />
            {health?.status === 'UP' ? '服务运行中 (UP)' : healthError || '检测中…'}
          </span>
          <button className="monitor-btn" type="button" onClick={() => setPolling(x => !x)}>
            {polling ? <Pause size={15} /> : <Play size={15} />}
            {polling ? '暂停刷新' : '恢复刷新'}
          </button>
          <button className="monitor-btn" type="button" onClick={() => setTick(x => x + 1)}>
            <RefreshCw size={15} />
            立即刷新
          </button>
        </div>
      </div>

      <div className="monitor-token-bar">
        <label>
          <KeyRound size={15} />
          <span>管理员观测令牌（可选，用于解锁 `/v2/admin/status` 与 `/v2/admin/pipeline` 深度指标）</span>
        </label>
        <input
          type="password"
          value={adminToken}
          onChange={e => saveToken(e.target.value)}
          placeholder="粘贴 HMAC Admin Bearer Token（仅保存在当前标签页 sessionStorage）"
        />
        {adminError && <p className="monitor-warn"><AlertTriangle size={14} /> {adminError}</p>}
      </div>

      {statusData && pipelineData ? (
        <>
          <div className="monitor-kpi-grid">
            <article className={`monitor-kpi ${invariants.stockViolations === 0 ? 'good' : 'bad'}`}>
              <span><ShieldCheck size={15} /> 库存不变量校验</span>
              <strong>{invariants.stockViolations} 异常</strong>
              <small>状态违背：{invariants.stateViolations} · 在途受理：{invariants.pending}</small>
            </article>
            <article className="monitor-kpi">
              <span><Database size={15} /> Outbox / 受理积压</span>
              <strong>{queues.outbox.size} / {queues.accepted.size}</strong>
              <small>Outbox 最老 {queues.outbox.oldestMs}ms · 补偿动作 {queues.reservationActions.size}</small>
            </article>
            <article className="monitor-kpi">
              <span><Activity size={15} /> 多级缓存命中</span>
              <strong>L1 {cache.localHits} · L2 {cache.hits}</strong>
              <small>DB 回源 {cache.databaseReads} · 逻辑过期命中 {cache.staleHits}</small>
            </article>
            <article className="monitor-kpi">
              <span><Server size={15} /> JVM 堆与投递窗口</span>
              <strong>{heapUsedMb} / {heapMaxMb} MB</strong>
              <small>Batch {pipelineData.delivery.batch} · Window {pipelineData.delivery.sendWindow} · GC {pipelineData.runtime.gcCount}</small>
            </article>
          </div>

          <div className="monitor-card">
            <h2>交易链路阶段耗时（PipelineMetrics）</h2>
            <div className="monitor-table-wrap">
              <table className="monitor-table">
                <thead>
                  <tr>
                    <th>阶段</th>
                    <th>调用次数</th>
                    <th>失败次数</th>
                    <th>平均耗时 (ms)</th>
                    <th>累计耗时 (ms)</th>
                  </tr>
                </thead>
                <tbody>
                  {KEY_STAGES.map(([key, label]) => {
                    const s = stages[key] || { count: 0, failures: 0, sumMs: 0 }
                    const mean = s.count > 0 ? (s.sumMs / s.count).toFixed(2) : '0.00'
                    return (
                      <tr key={key}>
                        <td><code>{key}</code> <span className="monitor-dim">{label}</span></td>
                        <td>{s.count}</td>
                        <td className={s.failures > 0 ? 'bad-num' : ''}>{s.failures}</td>
                        <td>{mean}</td>
                        <td>{Number(s.sumMs || 0).toFixed(1)}</td>
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
          </div>
        </>
      ) : (
        <div className="monitor-hint-card">
          <CheckCircle2 size={18} />
          <div>
            <strong>当前已连接基础健康与交易追踪模式</strong>
            <p>左侧用户端发起抢票、限流重试或模拟支付后，下方「实时请求追踪」会即时记录幂等键、HTTP 状态与端到端耗时；传入 Admin Bearer Token 后可解锁服务端内部 `PipelineMetrics` 与库存不变量巡检。</p>
          </div>
        </div>
      )}

      <div className="monitor-split">
        <div className="monitor-card">
          <h2>实时交易请求追踪（本会话）</h2>
          {traces.length === 0 ? (
            <p className="monitor-empty">暂无交易请求记录。前往「活动」发起一次抢票或模拟支付即可在此看到完整幂等键与状态流转。</p>
          ) : (
            <div className="monitor-table-wrap">
              <table className="monitor-table">
                <thead>
                  <tr>
                    <th>时间</th>
                    <th>动作</th>
                    <th>幂等键 / 单号</th>
                    <th>结果</th>
                    <th>耗时</th>
                  </tr>
                </thead>
                <tbody>
                  {traces.map(item => (
                    <tr key={item.id}>
                      <td>{item.time}</td>
                      <td>{item.action}</td>
                      <td><code>{item.key.slice(0, 12)}</code></td>
                      <td><span className={`trace-tag ${item.ok ? 'ok' : 'err'}`}>{item.outcome}</span></td>
                      <td>{item.latencyMs}ms</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>

        <div className="monitor-card">
          <h2>当前在售活动库存快照</h2>
          <div className="monitor-table-wrap">
            <table className="monitor-table">
              <thead>
                <tr>
                  <th>活动名称</th>
                  <th>分类</th>
                  <th>票档数</th>
                  <th>实时余票</th>
                </tr>
              </thead>
              <tbody>
                {(catalog?.items || []).slice(0, 8).map(ev => (
                  <tr key={ev.id}>
                    <td>{ev.name}</td>
                    <td>{ev.category}</td>
                    <td>{ev.offerCount}</td>
                    <td className={ev.totalAvailable === 0 ? 'bad-num' : 'good-num'}>{ev.totalAvailable} 张</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </section>
  )
}
