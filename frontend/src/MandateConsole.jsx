import React, { useEffect, useState } from 'react'
import { AlertTriangle, Check, Clock3, RefreshCw, ShieldCheck, Ticket, UserRound, XCircle } from 'lucide-react'
import { api, explain } from './api'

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

/**
 * Trusted in-site mandate confirmation & revoke console.
 * Opening /#/mandates/{id} or /#/mandates/{id}?action=revoke is strictly read-only:
 * this component NEVER auto-confirms or auto-revokes on load.
 */
export default function MandateConsole({ session, selectedId, initialAction, onSelectId, openAuth, sessionFailure }) {
  const user = session?.user?.id
  const [items, setItems] = useState(null)
  const [detail, setDetail] = useState(null)
  const [loading, setLoading] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [feedback, setFeedback] = useState('')
  const [reload, setReload] = useState(0)

  useEffect(() => {
    if (!user) {
      setItems(null)
      setDetail(null)
      return
    }
    const controller = new AbortController()
    setLoading(true)
    setError('')
    api('/account/purchase-mandates', { signal: controller.signal })
      .then(res => {
        if (controller.signal.aborted) return
        const list = Array.isArray(res?.items) ? res.items : []
        setItems(list)
        if (!selectedId && list.length > 0) {
          onSelectId?.(list[0].id)
        }
      })
      .catch(e => {
        if (!controller.signal.aborted) setError(sessionFailure(e))
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })
    return () => controller.abort()
  }, [user, reload])

  useEffect(() => {
    if (!user || !selectedId) {
      setDetail(null)
      return
    }
    const controller = new AbortController()
    setError('')
    api(`/account/purchase-mandates/${encodeURIComponent(selectedId)}`, { signal: controller.signal })
      .then(res => {
        if (!controller.signal.aborted) setDetail(res)
      })
      .catch(e => {
        if (!controller.signal.aborted) {
          setDetail(null)
          setError(sessionFailure(e))
        }
      })
    return () => controller.abort()
  }, [user, selectedId, reload])

  async function runAction(action) {
    if (!detail || !session || busy) return
    setBusy(true)
    setError('')
    setFeedback('')
    try {
      const updated = await api(`/account/purchase-mandates/${encodeURIComponent(detail.id)}/${action}`, {
        method: 'POST',
        csrf: session.csrfToken,
        body: { version: detail.version },
      })
      setDetail(updated)
      setReload(n => n + 1)
      setFeedback(action === 'confirm'
        ? '已由本人确认并加入候补队列，系统将在预算上限与有效期内自动补位。'
        : updated.state === 'REVOKED'
          ? '授权已由本人撤销。'
          : '已登记撤销请求，若扣款已提交将以最终核实结果为准。')
    } catch (e) {
      setError(sessionFailure(e))
    } finally {
      setBusy(false)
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
          {error && <p className="error" role="alert">{error}</p>}
          {feedback && <p className="save-feedback" role="status">{feedback}</p>}

          {detail && (
            <article className="order stub-pending" style={{ marginBottom: 20 }}>
              <div className="order-top">
                <span>授权编号：{detail.id}</span>
                <span className={`status ${String(detail.state || '').toLowerCase()}`}>
                  {stateLabels[detail.state] || detail.state}
                </span>
              </div>
              <div className="order-body" style={{ display: 'block', padding: '16px 20px' }}>
                <h2 style={{ marginBottom: 6 }}>{detail.activityTitle || `活动 #${detail.activityId}`}</h2>
                <p className="muted small" style={{ marginBottom: 12 }}>
                  活动编号 #{detail.activityId} · 版本号 v{detail.version}
                </p>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(190px, 1fr))', gap: 12, marginBottom: 14 }}>
                  <div>
                    <small className="muted">购买数量与币种</small>
                    <div><strong>{detail.quantity} 张 · {detail.currency || 'CNY'}</strong></div>
                  </div>
                  <div>
                    <small className="muted">授权预算上限</small>
                    <div><strong>¥{money(detail.maxAmountCents)}</strong>（{detail.maxAmountCents} 分）</div>
                  </div>
                  <div>
                    <small className="muted">服务端当前票价</small>
                    <div><strong>{detail.currentPriceCents != null ? `¥${money(detail.currentPriceCents)}` : '以补位时为准'}</strong></div>
                  </div>
                  <div>
                    <small className="muted">授权有效期截止</small>
                    <div><strong>{shanghaiTime(detail.expiresAt)}</strong></div>
                    <div className="muted small">{utcTime(detail.expiresAt)}</div>
                  </div>
                </div>

                <div style={{ padding: '10px 12px', borderRadius: 10, background: 'rgba(15, 23, 42, 0.04)', marginBottom: 14 }}>
                  <p className="small" style={{ margin: 0 }}>
                    <AlertTriangle size={14} style={{ verticalAlign: 'text-bottom', marginRight: 6 }} />
                    <strong>授权须知：</strong>候补成功后自动模拟支付一次，不超过预算上限；撤销仅在扣款提交前生效（本地模拟支付，不涉及真实资金）。
                  </p>
                </div>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))', gap: 10, marginBottom: 14 }}>
                  <div><small className="muted">授权状态</small><div><strong>{stateLabels[detail.state] || detail.state}</strong></div></div>
                  <div><small className="muted">候补状态</small><div><strong>{detail.waitlistState ? (waitlistLabels[detail.waitlistState] || detail.waitlistState) : '未入队'}</strong></div></div>
                  <div><small className="muted">订单状态</small><div><strong>{detail.orderState ? (orderLabels[detail.orderState] || detail.orderState) : '尚未建单'}</strong></div></div>
                  <div><small className="muted">模拟支付状态</small><div><strong>{detail.paymentState ? (paymentLabels[detail.paymentState] || detail.paymentState) : '未发起'}</strong></div></div>
                  <div><small className="muted">模拟退款状态</small><div><strong>{detail.refundState ? (refundLabels[detail.refundState] || detail.refundState) : '无'}</strong></div></div>
                </div>

                {detail.notice && <p className="muted small" style={{ marginBottom: 10 }}>说明：{detail.notice}</p>}
                {initialAction === 'revoke' && ['PENDING_CONFIRM', 'ACTIVE', 'EXECUTING'].includes(detail.state) && !detail.cancelRequested && (
                  <p className="error" role="status" style={{ marginBottom: 10 }}>
                    你正通过撤销入口查看该委托。页面不会自动撤销，请核对信息后手动点击下方“本人确认撤销”按钮。
                  </p>
                )}

                <div className="actions" style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
                  {detail.state === 'PENDING_CONFIRM' && (
                    <button className="primary" disabled={busy} onClick={() => runAction('confirm')}>
                      <Check size={16} />{busy ? '处理中…' : '本人确认并加入候补'}
                    </button>
                  )}
                  {['PENDING_CONFIRM', 'ACTIVE', 'EXECUTING'].includes(detail.state) && !detail.cancelRequested && (
                    <button className={initialAction === 'revoke' ? 'danger' : 'outline'} disabled={busy} onClick={() => runAction('revoke')}>
                      <XCircle size={16} />{busy ? '处理中…' : '本人确认撤销'}
                    </button>
                  )}
                  {detail.cancelRequested && detail.state === 'EXECUTING' && (
                    <span className="muted small"><Clock3 size={14} /> 已提交撤销请求，等待当前执行核实收敛…</span>
                  )}
                </div>
              </div>
            </article>
          )}

          <div className="catalog-toolbar" style={{ marginTop: 12 }}>
            <div><h2>我的委托列表</h2><p className="muted small">点击任意委托查看详情或执行确认/撤销</p></div>
            <span className="muted small">{loading ? '读取中…' : `${items?.length || 0} 条记录`}</span>
          </div>

          {!items && loading ? (
            <p className="empty">正在读取委托记录…</p>
          ) : items?.length ? (
            <div className="order-list">
              {items.map(item => (
                <article
                  key={item.id}
                  className={`order ${detail?.id === item.id ? 'stub-pending' : ''}`}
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
          ) : (
            <div className="empty">
              <ShieldCheck size={30} />
              <h2>暂无委托候补记录</h2>
              <p className="muted">可在“智能票务助手”中创建待确认委托草稿，然后在此页面由本人核对确认。</p>
            </div>
          )}
        </>
      )}
    </section>
  )
}
