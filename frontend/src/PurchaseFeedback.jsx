import React from 'react'
import { AlertTriangle, ArrowRight, CheckCircle2, Clock3, Loader2, RefreshCw, ShieldCheck, Ticket, Users, X } from 'lucide-react'

const money = cents => (cents / 100).toFixed(2).replace(/\.00$/, '')

export default function PurchaseFeedback({
  flow,
  orderItem,
  tick,
  skew,
  busy,
  sandboxPayments,
  onPay,
  onConfirm,
  onCheckByKey,
  onRetry,
  onJoinWaitlist,
  onDismiss,
}) {
  if (!flow) return null

  const liveState = orderItem ? (orderItem.orderState || orderItem.state) : flow.status
  const left = orderItem?.confirmUntil
    ? Math.max(0, Math.ceil((Date.parse(orderItem.confirmUntil) - tick - skew) / 1000))
    : 0
  const countdownText = `${String(Math.floor(left / 60)).padStart(2, '0')}:${String(left % 60).padStart(2, '0')}`

  const isSuccess = liveState === 'CONFIRMED'
  const isPayable = liveState === 'PENDING_CONFIRM'
  const isProcessing = liveState === 'SUBMITTING' || liveState === 'ACCEPTED'
  const isSoldOut = liveState === 'SOLD_OUT'
  const isRecoverable = liveState === 'RECOVERABLE_ERROR'
  const isTerminalFail = ['REJECTED', 'EXPIRED', 'CANCELLED', 'ERROR'].includes(liveState)

  const tone = isSuccess
    ? 'ok'
    : isPayable
      ? 'pay'
      : isProcessing
        ? 'pending'
        : isSoldOut
          ? 'sold'
          : 'warn'

  return (
    <section className={`purchase-feedback tone-${tone}`} aria-live="polite" aria-label="抢票实时状态反馈">
      <div className="pf-head">
        <div className="pf-badge">
          {isProcessing && <Loader2 size={18} className="spin" />}
          {isPayable && <Clock3 size={18} />}
          {isSuccess && <CheckCircle2 size={18} />}
          {isSoldOut && <Users size={18} />}
          {(isRecoverable || isTerminalFail) && <AlertTriangle size={18} />}
          <span>
            {liveState === 'SUBMITTING' && '正在提交抢票请求…'}
            {liveState === 'ACCEPTED' && '请求已受理 · Outbox / RocketMQ 异步建单确认中'}
            {isPayable && '抢票成功 · 订单已生成，请尽快支付'}
            {isSuccess && '出票成功 · 已存入我的票夹'}
            {isSoldOut && '本场票档刚刚售罄'}
            {isRecoverable && '请求受限或响应未确认 · 原幂等键已保留'}
            {isTerminalFail && (flow.headline || '本次抢票未生成有效订单')}
          </span>
        </div>
        <button className="icon" type="button" aria-label="收起状态卡片" onClick={onDismiss}>
          <X size={17} />
        </button>
      </div>

      <div className="pf-body">
        <div className="pf-summary">
          <strong>{flow.shopName} · {flow.offerTitle}</strong>
          <p className="muted small">
            幂等键 <code>{flow.requestKey.slice(0, 12)}</code>
            {flow.latencyMs != null && <> · 受理耗时 {flow.latencyMs}ms</>}
            {flow.httpStatus != null && <> · HTTP {flow.httpStatus}</>}
          </p>
          {flow.detail && <p className="pf-detail">{flow.detail}</p>}
        </div>

        <div className="pf-actions">
          {isPayable && orderItem && (
            <>
              <div className="pf-timer">
                <small>剩余支付时间</small>
                <b>{left > 0 ? countdownText : '核对中'}</b>
              </div>
              <button
                className="primary"
                type="button"
                disabled={busy || left === 0}
                onClick={() => (sandboxPayments ? onPay(orderItem) : onConfirm(orderItem))}
              >
                <Ticket size={16} />
                {sandboxPayments ? `立即支付 ¥${money(orderItem.priceCents || flow.priceCents || 0)}` : '确认出票'}
              </button>
            </>
          )}

          {isProcessing && (
            <button className="outline" type="button" disabled={busy} onClick={() => onCheckByKey(flow)}>
              <RefreshCw size={15} />
              按幂等键查询结果
            </button>
          )}

          {isSoldOut && flow.offer && (
            <button className="primary" type="button" disabled={busy} onClick={() => onJoinWaitlist(flow.offer)}>
              <Users size={16} />
              加入候补队列
              <ArrowRight size={15} />
            </button>
          )}

          {isRecoverable && (
            <>
              <button className="outline" type="button" disabled={busy} onClick={() => onCheckByKey(flow)}>
                <ShieldCheck size={15} />
                查原请求结果 (by-key)
              </button>
              <button className="primary" type="button" disabled={busy} onClick={() => onRetry(flow)}>
                <RefreshCw size={15} />
                使用原请求重试
              </button>
            </>
          )}
        </div>
      </div>
    </section>
  )
}
