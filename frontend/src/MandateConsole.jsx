import React, { useEffect, useRef, useState } from 'react'
import { AlertTriangle, Check, Clock3, RefreshCw, ShieldCheck, Ticket, UserRound, XCircle } from 'lucide-react'
import { api } from './api'

const money = cents => (cents == null ? '-' : (cents / 100).toFixed(2).replace(/\.00$/, ''))
const shanghaiTime = value => {
  if (!value) return '-'
  try {
    return new Date(value).toLocaleString('zh-CN', {
      timeZone: 'Asia/Shanghai',
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    }) + ' (Asia/Shanghai)'
  } catch {
    return String(value)
  }
}
const utcTime = value => (value ? `${new Date(value).toISOString()} (UTC)` : '-')

const stateLabels = {
  PENDING_CONFIRM: '待本人确认',
  ACTIVE: '已确认 · 候补等待中',
  EXECUTING: '正在补位/模拟支付',
  CONSUMED: '已完成模拟支付并出票',
  REVOKED: '已撤销',
  EXPIRED: '已过期',
  CONFLICT: '已有同场订单（冲突结束）',
  CLOSED: '订单已关闭（未扣款）',
  REFUNDED: '模拟退款已完成',
  REVIEW: '异常待人工核查',
}

const waitlistLabels = {
  WAITING: '候补排队中',
  PROMOTING: '正在补位锁票',
  PROMOTED: '已进入建单流程',
  CANCELLED: '已退出候补',
  EXPIRED: '候补已过期',
}

const orderLabels = {
  PENDING_CONFIRM: '待模拟支付',
  CONFIRMED: '已出票',
  CANCELLED: '已取消',
  EXPIRED: '已超时关闭',
}

const paymentLabels = {
  PENDING: '待支付',
  VERIFYING: '支付结果核实中',
  CONFIRMED: '模拟支付成功',
  PAID: '模拟支付成功',
  REFUNDED: '已模拟退款',
  FAILED: '支付未完成',
}

const refundLabels = {
  PENDING: '退款处理中',
  RETRYING: '退款重试中',
  SUCCEEDED: '模拟退款已完成',
  COMPLETED: '模拟退款已完成',
  FAILED: '退款待人工处理',
}

function describeActionOutcome(action, updated) {
  const state = updated?.state
  const wl = updated?.waitlistState
  if (action === 'confirm') {
    if (state === 'ACTIVE' && ['WAITING', 'PROMOTING', 'PROMOTED'].includes(wl)) {
      return '已由本人确认并加入候补队列，系统将在预算上限与有效期内自动补位。'
    }
    if (state === 'EXPIRED') {
      return '该委托已过期，未加入候补队列。'
    }
    if (state === 'REVOKED') {
      return '该委托已撤销，未加入候补队列。'
    }
    if (state === 'CONFLICT') {
      return '你已有同场有效订单，本次委托已冲突结束，未加入候补队列。'
    }
    if (state === 'CONSUMED') {
      return '该委托已完成模拟支付并出票，无需重复确认。'
    }
    if (state === 'ACTIVE') {
      return '授权当前为有效状态，请以页面展示的候补状态为准。'
    }
    return `当前授权状态为「${stateLabels[state] || state || '未知'}」，未新加入候补队列。`
  }

  // revoke action
  if (state === 'REVOKED') {
    return '授权已由本人撤销。'
  }
  if (state === 'EXECUTING' && updated?.cancelRequested) {
    return '已登记撤销请求，当前补位/扣款正在核实收敛，以最终状态为准。'
  }
  if (state === 'CONSUMED') {
    return '该委托已完成模拟支付并出票，无法撤销。'
  }
  if (state === 'EXPIRED') {
    return '该委托已过期，无需撤销。'
  }
  if (state === 'REFUNDED') {
    return '该委托已完成模拟退款，已进入终态。'
  }
  if (state === 'CONFLICT' || state === 'CLOSED') {
    return `该委托已处于终态「${stateLabels[state] || state}」，无需撤销。`
  }
  return `当前授权状态为「${stateLabels[state] || state || '未知'}」，未新增撤销登记。`
}

/**
 * Trusted in-site mandate confirmation & revoke console.
 * Opening /#/mandates/{id} or /#/mandates/{id}?action=revoke is strictly read-only:
 * this component NEVER auto-confirms or auto-revokes on load.
 */
export default function MandateConsole({ session, selectedId, initialAction, onSelectId, openAuth, sessionFailure }) {
  const user = session?.user?.id || null
  const [items, setItems] = useState(null)
  const [detail, setDetail] = useState(null)
  const [listLoading, setListLoading] = useState(false)
  const [detailLoading, setDetailLoading] = useState(false)
  const [busy, setBusy] = useState(false)
  const [listError, setListError] = useState('')
  const [detailError, setDetailError] = useState('')
  const [feedback, setFeedback] = useState('')
  const [reload, setReload] = useState(0)

  const userRef = useRef(user)
  const selectedIdRef = useRef(selectedId)
  const listSeqRef = useRef(0)
  const detailSeqRef = useRef(0)
  const actionSeqRef = useRef(0)

  userRef.current = user
  selectedIdRef.current = selectedId

  // Fetch mandate list (backend returns JSON array List<MandateView>)
  useEffect(() => {
    if (!user) {
      setItems(null)
      setDetail(null)
      setListError('')
      setDetailError('')
      setFeedback('')
      setListLoading(false)
      setDetailLoading(false)
      return
    }
    const controller = new AbortController()
    const seq = ++listSeqRef.current
    const reqUser = user
    setListLoading(true)
    setListError('')
    api('/account/purchase-mandates', { signal: controller.signal })
      .then(res => {
        if (controller.signal.aborted || seq !== listSeqRef.current || reqUser !== userRef.current) return
        if (!Array.isArray(res)) {
          setItems(null)
          setListError('委托列表返回格式异常，请刷新重试。')
          return
        }
        setItems(res)
        if (!selectedIdRef.current && res.length > 0) {
          onSelectId?.(res[0].id)
        }
      })
      .catch(e => {
        if (controller.signal.aborted || seq !== listSeqRef.current || reqUser !== userRef.current) return
        setListError(sessionFailure(e))
      })
      .finally(() => {
        if (!controller.signal.aborted && seq === listSeqRef.current && reqUser === userRef.current) {
          setListLoading(false)
        }
      })
    return () => controller.abort()
  }, [user, reload])

  // Fetch selected mandate detail; clear stale detail & stale feedback immediately on switch
  useEffect(() => {
    if (!user || !selectedId) {
      setDetail(null)
      setDetailError('')
      setFeedback('')
      setDetailLoading(false)
      return
    }
    const controller = new AbortController()
    const seq = ++detailSeqRef.current
    const reqUser = user
    const reqId = selectedId
    setDetail(null)
    setDetailError('')
    setFeedback('')
    setDetailLoading(true)
    api(`/account/purchase-mandates/${encodeURIComponent(reqId)}`, { signal: controller.signal })
      .then(res => {
        if (controller.signal.aborted || seq !== detailSeqRef.current || reqUser !== userRef.current || reqId !== selectedIdRef.current) {
          return
        }
        if (!res || typeof res !== 'object' || Array.isArray(res) || res.id !== reqId) {
          setDetail(null)
          setDetailError('委托详情返回格式异常，请刷新重试。')
          return
        }
        setDetail(res)
      })
      .catch(e => {
        if (controller.signal.aborted || seq !== detailSeqRef.current || reqUser !== userRef.current || reqId !== selectedIdRef.current) {
          return
        }
        setDetail(null)
        setDetailError(sessionFailure(e))
      })
      .finally(() => {
        if (!controller.signal.aborted && seq === detailSeqRef.current && reqUser === userRef.current && reqId === selectedIdRef.current) {
          setDetailLoading(false)
        }
      })
    return () => controller.abort()
  }, [user, selectedId, reload])

  // Only allow displaying/acting on detail when it matches current user & selectedId and is loaded
  const activeDetail = user && !detailLoading && detail && detail.id === selectedId ? detail : null

  async function runAction(action) {
    if (!activeDetail || !session || busy) return
    const targetId = activeDetail.id
    const targetVersion = activeDetail.version
    const targetUser = user
    const seq = ++actionSeqRef.current
    setBusy(true)
    setDetailError('')
    setFeedback('')
    try {
      const updated = await api(`/account/purchase-mandates/${encodeURIComponent(targetId)}/${action}`, {
        method: 'POST',
        csrf: session.csrfToken,
        body: { version: targetVersion },
      })
      // Discard stale write response if user switched account or switched to another mandate
      if (targetUser !== userRef.current || targetId !== selectedIdRef.current) {
        if (targetUser === userRef.current && updated && typeof updated === 'object' && updated.id === targetId) {
          setItems(prev => Array.isArray(prev) ? prev.map(it => it.id === updated.id ? updated : it) : prev)
        }
        return
      }
      if (!updated || typeof updated !== 'object' || updated.id !== targetId) {
        setDetailError('操作响应格式异常，请刷新状态核实。')
        return
      }
      setDetail(updated)
      setItems(prev => Array.isArray(prev) ? prev.map(it => it.id === updated.id ? updated : it) : prev)
      setFeedback(describeActionOutcome(action, updated))
    } catch (e) {
      if (targetUser !== userRef.current || targetId !== selectedIdRef.current) return
      setDetailError(sessionFailure(e))
    } finally {
      if (seq === actionSeqRef.current) {
        setBusy(false)
      }
    }
  }

  return (
    <section className="mandate-console" aria-label="委托候补确认中心">
      <div className="heading">
        <div>
          <p className="eyebrow">TRUSTED MANDATE CONFIRMATION</p>
          <h1><ShieldCheck size={28} />委托候补授权中心</h1>
          <p className="muted">所有数据直接读取自服务端数据库。AI 助手或外部 MCP 仅可生成草稿，无权代为确认、撤销或扣款。</p>
        </div>
        {user && (
          <button className="outline" disabled={busy} onClick={() => setReload(n => n + 1)}>
            <RefreshCw size={16} />刷新状态
          </button>
        )}
      </div>

      {!user ? (
        <div className="empty">
          <UserRound size={32} />
          <h2>登录后核对并确认本人委托</h2>
          <p className="muted">为保障安全，委托确认与撤销仅支持在站内可信页面由本人登录后手动点击完成。</p>
          <button className="primary" onClick={openAuth}>登录 / 注册</button>
        </div>
      ) : (
        <>
          {listError && <p className="error" role="alert">{listError}</p>}
          {detailError && <p className="error" role="alert">{detailError}</p>}
          {feedback && <p className="save-feedback" role="status">{feedback}</p>}

          {selectedId && detailLoading && (
            <div className="empty" role="status" aria-live="polite">
              <Clock3 size={26} />
              <p className="muted">正在加载委托详情…</p>
            </div>
          )}

          {activeDetail && (
            <article className="order stub-pending" data-mandate-id={activeDetail.id} style={{ marginBottom: 20 }}>
              <div className="order-top">
                <span>授权编号：{activeDetail.id}</span>
                <span className={`status ${String(activeDetail.state || '').toLowerCase()}`}>
                  {stateLabels[activeDetail.state] || activeDetail.state}
                </span>
              </div>
              <div className="order-body" style={{ display: 'block', padding: '16px 20px' }}>
                <h2 style={{ marginBottom: 6 }}>{activeDetail.activityTitle || `活动 #${activeDetail.activityId}`}</h2>
                <p className="muted small" style={{ marginBottom: 12 }}>
                  活动编号 #{activeDetail.activityId} · 版本号 v{activeDetail.version}
                </p>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(190px, 1fr))', gap: 12, marginBottom: 14 }}>
                  <div>
                    <small className="muted">购买数量与币种</small>
                    <div><strong>{activeDetail.quantity} 张 · {activeDetail.currency || 'CNY'}</strong></div>
                  </div>
                  <div>
                    <small className="muted">授权预算上限</small>
                    <div><strong>¥{money(activeDetail.maxAmountCents)}</strong>（{activeDetail.maxAmountCents} 分）</div>
                  </div>
                  <div>
                    <small className="muted">服务端当前票价</small>
                    <div><strong>{activeDetail.currentPriceCents != null ? `¥${money(activeDetail.currentPriceCents)}` : '以补位时为准'}</strong></div>
                  </div>
                  <div>
                    <small className="muted">授权有效期截止</small>
                    <div><strong>{shanghaiTime(activeDetail.expiresAt)}</strong></div>
                    <div className="muted small">{utcTime(activeDetail.expiresAt)}</div>
                  </div>
                </div>

                <div style={{ padding: '10px 12px', borderRadius: 10, background: 'rgba(15, 23, 42, 0.04)', marginBottom: 14 }}>
                  <p className="small" style={{ margin: 0 }}>
                    <AlertTriangle size={14} style={{ verticalAlign: 'text-bottom', marginRight: 6 }} />
                    <strong>授权须知：</strong>候补成功后自动模拟支付一次，不超过预算上限；撤销仅在扣款提交前生效（本地模拟支付，不涉及真实资金）。
                  </p>
                </div>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))', gap: 10, marginBottom: 14 }}>
                  <div><small className="muted">授权状态</small><div><strong>{stateLabels[activeDetail.state] || activeDetail.state}</strong></div></div>
                  <div><small className="muted">候补状态</small><div><strong>{activeDetail.waitlistState ? (waitlistLabels[activeDetail.waitlistState] || activeDetail.waitlistState) : '未入队'}</strong></div></div>
                  <div><small className="muted">订单状态</small><div><strong>{activeDetail.orderState ? (orderLabels[activeDetail.orderState] || activeDetail.orderState) : '尚未建单'}</strong></div></div>
                  <div><small className="muted">模拟支付状态</small><div><strong>{activeDetail.paymentState ? (paymentLabels[activeDetail.paymentState] || activeDetail.paymentState) : '未发起'}</strong></div></div>
                  <div><small className="muted">模拟退款状态</small><div><strong>{activeDetail.refundState ? (refundLabels[activeDetail.refundState] || activeDetail.refundState) : '无'}</strong></div></div>
                </div>

                {activeDetail.notice && <p className="muted small" style={{ marginBottom: 10 }}>说明：{activeDetail.notice}</p>}
                {initialAction === 'revoke' && ['PENDING_CONFIRM', 'ACTIVE', 'EXECUTING'].includes(activeDetail.state) && !activeDetail.cancelRequested && (
                  <p className="error" role="status" style={{ marginBottom: 10 }}>
                    你正通过撤销入口查看该委托。页面不会自动撤销，请核对信息后手动点击下方“本人确认撤销”按钮。
                  </p>
                )}

                <div className="actions" style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
                  {activeDetail.state === 'PENDING_CONFIRM' && (
                    <button className="primary" disabled={busy || detailLoading} onClick={() => runAction('confirm')}>
                      <Check size={16} />{busy ? '处理中…' : '本人确认并加入候补'}
                    </button>
                  )}
                  {['PENDING_CONFIRM', 'ACTIVE', 'EXECUTING'].includes(activeDetail.state) && !activeDetail.cancelRequested && (
                    <button className={initialAction === 'revoke' ? 'danger' : 'outline'} disabled={busy || detailLoading} onClick={() => runAction('revoke')}>
                      <XCircle size={16} />{busy ? '处理中…' : '本人确认撤销'}
                    </button>
                  )}
                  {activeDetail.cancelRequested && activeDetail.state === 'EXECUTING' && (
                    <span className="muted small"><Clock3 size={14} /> 已提交撤销请求，等待当前执行核实收敛…</span>
                  )}
                </div>
              </div>
            </article>
          )}

          <div className="catalog-toolbar" style={{ marginTop: 12 }}>
            <div><h2>我的委托列表</h2><p className="muted small">点击任意委托查看详情或执行确认/撤销</p></div>
            <span className="muted small">{listLoading ? '读取中…' : `${items?.length || 0} 条记录`}</span>
          </div>

          {!items && listLoading ? (
            <p className="empty">正在读取委托记录…</p>
          ) : items?.length ? (
            <div className="order-list" data-testid="mandate-list">
              {items.map(item => (
                <article
                  key={item.id}
                  data-mandate-row={item.id}
                  className={`order ${selectedId === item.id ? 'stub-pending' : ''}`}
                  style={{ cursor: 'pointer' }}
                  onClick={() => onSelectId?.(item.id)}
                >
                  <div className="order-top">
                    <span>{item.activityTitle || `活动 #${item.activityId}`} · 上限 ¥{money(item.maxAmountCents)}</span>
                    <span className={`status ${String(item.state || '').toLowerCase()}`}>{stateLabels[item.state] || item.state}</span>
                  </div>
                  <div className="order-footer">
                    <span className="muted small">截止：{shanghaiTime(item.expiresAt)}</span>
                    <button className="outline compact" onClick={e => { e.stopPropagation(); onSelectId?.(item.id) }}>
                      <Ticket size={14} />查看详情
                    </button>
                  </div>
                </article>
              ))}
            </div>
          ) : !listError ? (
            <div className="empty">
              <ShieldCheck size={30} />
              <h2>暂无委托候补记录</h2>
              <p className="muted">可在“智能票务助手”中创建待确认委托草稿，然后在此页面由本人核对确认。</p>
            </div>
          ) : null}
        </>
      )}
    </section>
  )
}
