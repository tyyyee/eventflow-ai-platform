import React, { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Activity, ArrowRight, BrainCircuit, CalendarDays, Camera, Check, ChevronLeft, ChevronRight, Clock3, Dumbbell, Eye, EyeOff, Film, Grid2X2, Heart, Info, ListOrdered, LogOut, MapPin, Mic2, Palette, RefreshCw, Search, ShieldCheck, Sparkles, Ticket, Timer, Trophy, UserRound, Users, X } from 'lucide-react'
import { api, bindAccount, explain, readPending, remember, forget } from './api'
import Planner from './Planner'
import Payment from './Payment'
import TicketAssistant from './TicketAssistant'
import PurchaseFeedback from './PurchaseFeedback'
import PipelineMonitor from './PipelineMonitor'
import MandateConsole from './MandateConsole'
import { resolveEventPoster } from './eventPosters'
import './styles.css'
import './ticket.css'
import './experience.css'
import './ticket-refresh.css'

const sandboxPayments = import.meta.env.VITE_SANDBOX_PAYMENTS === 'true'

const money = cents => (cents / 100).toFixed(2).replace(/\.00$/, '')
const when = value => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })
const sessionWhen = value => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', weekday: 'short', hour: '2-digit', minute: '2-digit', hour12: false })
const clockNow = () => new Date().toLocaleTimeString('zh-CN', { hour12: false })

function cardDate(value) {
  if (!value || !Number.isFinite(Date.parse(value))) return null
  const parts = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: 'numeric', day: '2-digit' }).formatToParts(new Date(value))
  return { month: parts.find(x => x.type === 'month').value, day: parts.find(x => x.type === 'day').value }
}

function formatCountdown(ms) {
  const sec = Math.max(0, Math.floor(ms / 1000))
  const h = Math.floor(sec / 3600)
  const m = Math.floor((sec % 3600) / 60)
  const s = sec % 60
  return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

const savedKey = 'fun-ticket.saved.v1'
function readSaved() {
  try {
    const value = JSON.parse(localStorage.getItem(savedKey) || '[]')
    return Array.isArray(value) ? value.filter(x => Number.isSafeInteger(x?.id) && x.id > 0 && typeof x.name === 'string' && typeof x.category === 'string' && typeof x.area === 'string' && typeof x.imagePath === 'string' && Number.isFinite(x.rating)).slice(0, 50) : []
  } catch { return [] }
}

const labels = { ACCEPTED: '排队处理中', SUCCEEDED: '已生成订单', REJECTED: '未抢到', EXPIRED: '已过期', PENDING_CONFIRM: '待支付', CONFIRMED: '出票成功', CANCELLED: '已取消' }
const waitlistLabels = { WAITING: '候补中', PROMOTING: '正在补位', PROMOTED: '已补位', CANCELLED: '已退出', EXPIRED: '已结束' }
const phase = item => item.orderState || item.state
const categoryIcons = { '音乐演出': Mic2, '戏剧舞台': Ticket, '校园赛事': Trophy, '讲座论坛': BrainCircuit, '社团活动': Users, '展览市集': Camera, '运动体验': Dumbbell, '电影放映': Film, '创意工坊': Palette }
const categoryOrder = ['音乐演出', '戏剧舞台', '校园赛事', '讲座论坛', '社团活动', '展览市集', '运动体验', '电影放映', '创意工坊']

function EventCard({ shop, saved, open, toggle }) {
  const date = cardDate(shop.nextSessionAt)
  const poster = resolveEventPoster(shop)
  const stockBadgeClass = shop.totalAvailable === 0 ? 'sold-out' : shop.totalAvailable <= 20 ? 'low-stock' : 'on-sale'
  const stockBadgeText = shop.totalAvailable === 0 ? '查看候补' : shop.totalAvailable <= 20 ? `仅剩 ${shop.totalAvailable} 张` : `余 ${shop.totalAvailable} 张`

  return (
    <article className="shop-card">
      <button className="card-main" onClick={() => open(shop.id)} aria-label={`查看${shop.name}`}>
        <div className="shop-image">
          <img src={poster} decoding="async" alt={shop.name} />
          {date && <span className="event-date"><b>{date.day}</b><small>{date.month}月</small></span>}
          <em className={stockBadgeClass}>{stockBadgeText}</em>
        </div>
        <div className="shop-content">
          <p className="event-kicker">
            <span className="tag">{shop.category}</span>
            <span className="muted small"><MapPin size={12} />{shop.area}</span>
          </p>
          <h2>{shop.name}</h2>
          <div className="card-meta-lines">
            {shop.nextSessionAt && <span><CalendarDays size={13} />{sessionWhen(shop.nextSessionAt)}</span>}
            <span><Ticket size={13} />{shop.offerCount} 个可选票档</span>
          </div>
          <div className="shop-bottom">
            <span>
              {shop.fromPrice != null
                ? <><b className="price"><small>¥</small>{money(shop.fromPrice)}</b><span className="muted small"> 起</span></>
                : <span className="muted">暂无在售</span>}
            </span>
            <span className="shop-action">{shop.totalAvailable > 0 ? '立即购票' : '候补'} <ArrowRight size={15} /></span>
          </div>
        </div>
      </button>
      <button
        className={`save-event ${saved ? 'saved' : ''}`}
        aria-label={saved ? `取消收藏${shop.name}` : `收藏${shop.name}`}
        aria-pressed={saved}
        onClick={() => toggle(shop)}
      >
        <Heart size={18} fill={saved ? 'currentColor' : 'none'} />
      </button>
    </article>
  )
}

function Modal({ title, children, close, wide = false }) {
  const ref = useRef(null)
  useEffect(() => {
    const previous = document.activeElement
    ref.current.showModal()
    const overflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => { document.body.style.overflow = overflow; previous?.focus() }
  }, [])
  return (
    <dialog ref={ref} aria-label={title} className={wide ? 'modal wide' : 'modal'} onCancel={e => { e.preventDefault(); close() }} onClick={e => { if (e.target === ref.current) close() }}>
      <div className="modal-head"><h2>{title}</h2><button className="icon" autoFocus aria-label="关闭" title="关闭" onClick={close}><X size={21} /></button></div>
      {children}
    </dialog>
  )
}

function AuthForm({ close, done }) {
  const [register, setRegister] = useState(false), [visible, setVisible] = useState(false)
  const [busy, setBusy] = useState(false), [error, setError] = useState('')
  async function submit(event) {
    event.preventDefault(); if (busy) return
    setBusy(true); setError('')
    const fields = Object.fromEntries(new FormData(event.currentTarget))
    try { done(await api(`/auth/${register ? 'register' : 'login'}`, { method: 'POST', body: fields })) }
    catch (e) { setError(explain(e)) } finally { setBusy(false) }
  }
  return (
    <Modal title={register ? '创建趣票账号' : '欢迎回来'} close={close}>
      <form onSubmit={submit} className="auth-form">
        <label>用户名<input name="username" autoComplete="username" required minLength={4} maxLength={24} pattern="[a-zA-Z][a-zA-Z0-9_]{3,23}" placeholder="4–24 位字母、数字或下划线" /></label>
        {register && <label>昵称<input name="displayName" autoComplete="nickname" required maxLength={24} placeholder="怎么称呼你" /></label>}
        <label>密码<div className="password"><input name="password" type={visible ? 'text' : 'password'} autoComplete={register ? 'new-password' : 'current-password'} required minLength={12} maxLength={72} placeholder="至少 12 个字符" /><button type="button" className="icon" aria-label={visible ? '隐藏密码' : '显示密码'} onClick={() => setVisible(!visible)}>{visible ? <EyeOff size={18} /> : <Eye size={18} />}</button></div></label>
        {error && <p className="error" role="alert">{error}</p>}
        <button className="primary" disabled={busy}>{busy ? '正在处理…' : register ? '注册并登录' : '登录'}</button>
        <button className="text-button" type="button" disabled={busy} onClick={() => { setRegister(!register); setError('') }}>{register ? '已有账号？去登录' : '还没有账号？创建账号'}</button>
        <p className="muted small">请使用专门的演示账号，不要填写其他网站正在使用的密码。</p>
      </form>
    </Modal>
  )
}

function parseMandateHash() {
  const hash = window.location.hash || ''
  const match = hash.match(/^#\/mandates(?:\/([0-9a-fA-F-]{36}))?(?:\?(.*))?$/)
  if (!match) return null
  const params = new URLSearchParams(match[2] || '')
  return { id: match[1] || null, action: params.get('action') || '' }
}

export default function LegacyTickets({ localLife = false }) {
  const initialMandate = parseMandateHash()
  const [session, setSession] = useState(null), [ready, setReady] = useState(false), [auth, setAuth] = useState(false)
  const [view, setViewState] = useState(initialMandate ? 'mandates' : (location.pathname.includes('/orders') ? 'orders' : 'discover')), [notice, setNotice] = useState(''), [authError, setAuthError] = useState('')
  const [mandateId, setMandateId] = useState(initialMandate?.id || null)
  const [mandateAction, setMandateAction] = useState(initialMandate?.action || '')
  const [savedItems, setSavedItems] = useState(() => localLife ? [] : readSaved())
  const [savedFeedback, setSavedFeedback] = useState('')
  const [query, setQuery] = useState(''), [category, setCategory] = useState(''), [area, setArea] = useState(''), [sort, setSort] = useState('recommended'), [page, setPage] = useState(1), [showAllCategories, setShowAllCategories] = useState(false)
  const [catalog, setCatalog] = useState(null), [catalogError, setCatalogError] = useState(''), [loading, setLoading] = useState(true)
  const [selected, setSelected] = useState(null), [detail, setDetail] = useState(null), [detailError, setDetailError] = useState('')
  const [assistantTarget, setAssistantTarget] = useState(null)
  const [orders, setOrders] = useState(null), [ordersError, setOrdersError] = useState(''), [filter, setFilter] = useState(''), [orderPage, setOrderPage] = useState(1)
  const [paymentOrder, setPaymentOrder] = useState(null), [historyPage, setHistoryPage] = useState(1)
  const [history, setHistory] = useState(null), [historyError, setHistoryError] = useState(''), [showHistory, setShowHistory] = useState(false)
  const [waitlists, setWaitlists] = useState(null), [waitlistsError, setWaitlistsError] = useState('')
  const [pending, setPending] = useState([]), [busy, setBusy] = useState(false), [cancel, setCancel] = useState(null), [tick, setTick] = useState(Date.now()), [refresh, setRefresh] = useState(0)
  const [purchaseFlow, setPurchaseFlow] = useState(null)
  const [traces, setTraces] = useState([])
  const currentUser = useRef(null), lock = useRef(false), skew = useRef(0), generation = useRef(0), offersHeading = useRef(null), viewScroll = useRef({})
  const user = session?.user.id

  function recordTrace(action, key, outcome, ok, latencyMs) {
    setTraces(prev => [{ id: `${Date.now()}-${Math.random()}`, time: clockNow(), action, key: String(key || '-'), outcome, ok, latencyMs }, ...prev].slice(0, 30))
  }

  function setView(next) {
    viewScroll.current[view] = window.scrollY
    setViewState(next)
    if (localLife && next !== 'mandates') window.history.replaceState({}, '', next === 'orders' ? '/events/orders' : '/events')
  }

  function acceptSession(value) {
    currentUser.current = value?.user.id || null
    bindAccount(value?.user.id)
    setSession(value)
    setPaymentOrder(null)
    setPurchaseFlow(null)
    setHistoryPage(1)
    setOrders(null)
    setHistory(null)
    setShowHistory(false)
    setWaitlists(null)
    setPending(readPending(value?.user.id))
    setAuthError('')
  }

  useEffect(() => {
    let active = true
    api('/auth/me').then(x => { if (active) acceptSession(x) }).catch(e => { if (active && e.status !== 401) setAuthError('登录状态暂时无法读取，请刷新重试。') }).finally(() => { if (active) setReady(true) })
    return () => { active = false }
  }, [])

  useEffect(() => {
    if (!localLife) return
    setSavedItems([])
    if (!user) return
    const c = new AbortController()
    api('/account/favorites', { signal: c.signal }).then(d => setSavedItems(d.items.filter(f => f.targetType === 'EVENT' && !f.target.unavailable).map(f => f.target))).catch(e => { if (!c.signal.aborted) setNotice(explain(e)) })
    return () => c.abort()
  }, [user, localLife])

  useEffect(() => { const sync = e => acceptSession(e.detail); window.addEventListener('life-session', sync); return () => window.removeEventListener('life-session', sync) }, [])
  useEffect(() => {
    const onHash = () => {
      const parsed = parseMandateHash()
      if (parsed) {
        setMandateId(parsed.id)
        setMandateAction(parsed.action)
        setSelected(null)
        setViewState('mandates')
      }
    }
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])
  useEffect(() => { const timer = setInterval(() => setTick(Date.now()), 1000); return () => clearInterval(timer) }, [])
  useLayoutEffect(() => { window.scrollTo({ top: viewScroll.current[view] || 0, behavior: 'instant' }) }, [view])
  useEffect(() => { if (!notice) return; const timer = setTimeout(() => setNotice(''), 8000); return () => clearTimeout(timer) }, [notice])
  useEffect(() => {
    const sync = event => { if (!localLife && event.key === savedKey) setSavedItems(readSaved()) }
    window.addEventListener('storage', sync)
    return () => window.removeEventListener('storage', sync)
  }, [])

  useEffect(() => {
    const controller = new AbortController(); setLoading(true); setCatalogError('')
    const timer = setTimeout(() => api(`/catalog/shops?${new URLSearchParams({ q: query, category, area, sort, page })}`, { signal: controller.signal }).then(setCatalog).catch(e => { if (!controller.signal.aborted) setCatalogError(explain(e)) }).finally(() => { if (!controller.signal.aborted) setLoading(false) }), 200)
    return () => { clearTimeout(timer); controller.abort() }
  }, [query, category, area, sort, page, refresh])

  useEffect(() => {
    if (!selected) return
    setSavedFeedback('')
    const controller = new AbortController(); setDetail(null); setDetailError('')
    api(`/catalog/shops/${selected}`, { signal: controller.signal }).then(x => { setDetail(x); skew.current = Date.parse(x.serverTime) - Date.now() }).catch(e => { if (!controller.signal.aborted) setDetailError(explain(e)) })
    return () => controller.abort()
  }, [selected, refresh])

  function sessionFailure(error) {
    if (error.status === 401 || error.code === 'SESSION_CHANGED') { acceptSession(null); setAuth(true) }
    return explain(error)
  }

  useEffect(() => {
    if (!assistantTarget || !detail || String(detail.shop.id) !== String(selected)) return
    const target = document.getElementById(`ticket-offer-${assistantTarget}`)
    if (target) { target.scrollIntoView({ block: 'center', behavior: 'smooth' }); target.focus({ preventScroll: true }) }
  }, [assistantTarget, detail, selected])

  useEffect(() => {
    if (!user || view !== 'orders') return
    const controller = new AbortController(); let running = false
    const owner = user
    async function load() {
      if (running) return
      running = true
      try {
        const result = await api(`/account/requests?${new URLSearchParams({ page: orderPage, state: filter })}`, { signal: controller.signal })
        if (currentUser.current !== owner || controller.signal.aborted) return
        skew.current = Date.parse(result.serverTime) - Date.now(); setOrders(result); setOrdersError('')
        const stored = readPending(owner)
        for (const intent of stored) {
          let item = result.items.find(x => x.requestKey === intent.key)
          if (!item) { try { item = (await api(`/account/requests/by-key/${encodeURIComponent(intent.key)}`, { signal: controller.signal })).item } catch (e) { if (e.status !== 404) throw e } }
          if (item && item.state !== 'ACCEPTED') forget(owner, intent.key)
        }
        if (currentUser.current === owner && !controller.signal.aborted) setPending(readPending(owner))
      } catch (e) { if (!controller.signal.aborted && currentUser.current === owner) setOrdersError(sessionFailure(e)) }
      finally { running = false }
    }
    load(); const timer = setInterval(load, 2500)
    document.addEventListener('visibilitychange', load)
    return () => { controller.abort(); clearInterval(timer); document.removeEventListener('visibilitychange', load) }
  }, [user, view, orderPage, filter, refresh])

  useEffect(() => {
    if (!user || view !== 'orders' || !showHistory) return
    const controller = new AbortController(); const owner = user
    const load = () => api(`/account/order-history?${new URLSearchParams({ page: historyPage })}`, { signal: controller.signal }).then(result => {
      if (currentUser.current === owner && !controller.signal.aborted) { setHistory(result); setHistoryError('') }
    }).catch(e => { if (!controller.signal.aborted && currentUser.current === owner) setHistoryError(sessionFailure(e)) })
    load(); const timer = setInterval(load, 3000)
    return () => { controller.abort(); clearInterval(timer) }
  }, [user, view, showHistory, historyPage, refresh])

  useEffect(() => {
    if (!user || view !== 'orders') return
    const controller = new AbortController(); const owner = user
    const load = () => api('/account/waitlists', { signal: controller.signal }).then(result => {
      if (currentUser.current === owner && !controller.signal.aborted) { setWaitlists(result); setWaitlistsError('') }
    }).catch(e => { if (!controller.signal.aborted && currentUser.current === owner) setWaitlistsError(sessionFailure(e)) })
    load(); const timer = setInterval(load, 3000)
    return () => { controller.abort(); clearInterval(timer) }
  }, [user, view, refresh])

  useEffect(() => {
    const sync = event => { if (event.key === `life.pending.v1.${user}`) setPending(readPending(user)) }
    window.addEventListener('storage', sync); return () => window.removeEventListener('storage', sync)
  }, [user])

  async function purchase(offer, shop, existing) {
    if (!session) { setAuth(true); return }
    if (lock.current) return
    lock.current = true; setBusy(true)
    const owner = user, attempt = ++generation.current
    const started = performance.now()
    let intent, persisted = false
    try {
      intent = existing || readPending(owner).find(x => x.activityId === offer.id) || {
        key: crypto.randomUUID(),
        activityId: offer.id,
        offerTitle: offer.title || '活动票档',
        shopName: shop?.name || '校园活动',
        priceCents: offer.priceCents,
        createdAt: new Date().toISOString(),
      }
      remember(owner, intent)
      persisted = true
      setPending(readPending(owner))
      setPurchaseFlow({
        requestKey: intent.key,
        activityId: intent.activityId,
        shopName: intent.shopName,
        offerTitle: intent.offerTitle,
        priceCents: intent.priceCents || offer.priceCents,
        offer,
        shop,
        status: 'SUBMITTING',
        detail: '正在通过前置准入限流与 Redis Lua 原子库存预扣…',
      })
      setSelected(null); setView('orders'); setFilter(''); setOrderPage(1)

      const result = await api('/requests', { method: 'POST', csrf: session.csrfToken, body: { requestId: intent.key, activityId: intent.activityId } })
      const elapsed = Math.round(performance.now() - started)
      if (currentUser.current !== owner) return
      recordTrace('POST /requests', intent.key, result.state, true, elapsed)
      if (result.state !== 'ACCEPTED') forget(owner, intent.key)
      setPurchaseFlow(prev => ({
        ...prev,
        status: result.state,
        httpStatus: result.state === 'ACCEPTED' ? 202 : 200,
        latencyMs: elapsed,
        detail: result.state === 'ACCEPTED'
          ? '已写入 MySQL 请求表与 Outbox，RocketMQ 消费者正在异步扣库建单，页面每 2.5 秒自动同步结果。'
          : `请求终态：${labels[result.state] || result.state}`,
      }))
      setNotice(result.state === 'ACCEPTED' ? '请求已受理，正在异步建单确认。' : `请求状态：${labels[result.state] || result.state}`)
    } catch (e) {
      const elapsed = Math.round(performance.now() - started)
      const rejectedBeforeAcceptance = ['INVALID_REQUEST', 'ACTIVITY_NOT_FOUND', 'ACTIVITY_CLOSED', 'SOLD_OUT', 'SOLD_OUT_HINT', 'ALREADY_PURCHASED'].includes(e.code)
      if (persisted && rejectedBeforeAcceptance) forget(owner, intent.key)
      if (intent) recordTrace('POST /requests', intent.key, e.code || `HTTP_${e.status || 'ERR'}`, false, elapsed)
      if ((e.code === 'SOLD_OUT' || e.code === 'SOLD_OUT_HINT') && shop?.id) {
        setPurchaseFlow(prev => prev && {
          ...prev,
          status: 'SOLD_OUT',
          httpStatus: e.status || 409,
          latencyMs: elapsed,
          detail: '有人取消订单或超时未支付时，候补队列将按顺序自动补位。',
        })
        setView('discover'); setSelected(shop.id)
      } else if (!persisted) {
        setSelected(null)
      } else if (currentUser.current === owner) {
        setPurchaseFlow(prev => prev && {
          ...prev,
          status: rejectedBeforeAcceptance ? 'ERROR' : 'RECOVERABLE_ERROR',
          headline: explain(e),
          httpStatus: e.status,
          latencyMs: elapsed,
          detail: rejectedBeforeAcceptance
            ? explain(e)
            : `${explain(e)} 可直接通过只读接口 GET /v2/requests/by-key 核查原幂等键状态，或使用原键安全重试。`,
        })
      }
      if (currentUser.current === owner) {
        setNotice(e.code === 'SOLD_OUT'
          ? '本场刚刚售罄，可以加入候补队列。'
          : persisted
            ? `${sessionFailure(e)}${rejectedBeforeAcceptance ? '' : ' 原请求已保留，可按幂等键查结果或重试。'}`
            : '无法保存请求，请检查浏览器本地存储或先处理待确认请求。本次尚未发送下单请求。')
      }
    } finally {
      if (currentUser.current === owner) { setPending(readPending(owner)); setRefresh(x => x + 1) }
      if (attempt === generation.current) { lock.current = false; setBusy(false) }
    }
  }

  async function check(intent) {
    if (lock.current) return
    const owner = user
    const key = intent.key || intent.requestKey
    const activityId = intent.activityId
    const started = performance.now()
    lock.current = true; setBusy(true)
    try {
      let resolved
      if (activityId) {
        try {
          const direct = await api(`/requests/by-key/${encodeURIComponent(key)}?activityId=${encodeURIComponent(activityId)}`)
          resolved = direct
        } catch (err) {
          if (err.status !== 404) throw err
        }
      }
      if (!resolved) {
        const { item } = await api(`/account/requests/by-key/${encodeURIComponent(key)}`)
        resolved = item
      }
      const elapsed = Math.round(performance.now() - started)
      if (currentUser.current !== owner) return
      const nextState = phase(resolved)
      recordTrace('GET /requests/by-key', key, nextState, true, elapsed)
      if (resolved.state !== 'ACCEPTED') forget(owner, key)
      setPurchaseFlow(prev => prev && prev.requestKey === key ? {
        ...prev,
        status: nextState,
        latencyMs: elapsed,
        detail: `已通过幂等键核实服务端最新状态：${labels[nextState] || nextState}。`,
      } : prev)
      setNotice(`最新状态：${labels[nextState] || nextState}`)
      setPending(readPending(owner)); setRefresh(x => x + 1)
    } catch (e) {
      const elapsed = Math.round(performance.now() - started)
      recordTrace('GET /requests/by-key', key, e.code || `HTTP_${e.status || 'ERR'}`, false, elapsed)
      if (currentUser.current === owner) setNotice(sessionFailure(e))
    } finally {
      lock.current = false; setBusy(false)
    }
  }

  async function joinWaitlist(offer) {
    if (!session) { setAuth(true); return }
    if (lock.current) return
    lock.current = true; setBusy(true); const owner = user
    const started = performance.now()
    try {
      const entry = await api('/waitlists', { method: 'POST', csrf: session.csrfToken, body: { activityId: offer.id } })
      recordTrace('POST /waitlists', `act-${offer.id}`, `POS_${entry.position}`, true, Math.round(performance.now() - started))
      if (currentUser.current !== owner) return
      setPurchaseFlow(null); setSelected(null); setView('orders'); setFilter(''); setOrderPage(1)
      setNotice(`已加入候补，当前第 ${entry.position} 位。名额释放后将尝试自动补位，请以最终结果为准。`)
    } catch (e) {
      recordTrace('POST /waitlists', `act-${offer.id}`, e.code || 'ERR', false, Math.round(performance.now() - started))
      if (currentUser.current === owner) setNotice(sessionFailure(e))
    } finally {
      lock.current = false; setBusy(false); if (currentUser.current === owner) setRefresh(x => x + 1)
    }
  }

  async function cancelWaitlist(entry) {
    if (lock.current) return
    lock.current = true; setBusy(true); const owner = user
    try {
      await api(`/waitlists/${entry.id}/cancel`, { method: 'POST', csrf: session.csrfToken })
      if (currentUser.current === owner) setNotice('已退出候补队列。')
    } catch (e) { if (currentUser.current === owner) setNotice(sessionFailure(e)) }
    finally { lock.current = false; setBusy(false); if (currentUser.current === owner) setRefresh(x => x + 1) }
  }

  async function transition(item, action) {
    if (lock.current) return
    lock.current = true; setBusy(true); const owner = user
    const started = performance.now()
    try {
      await api(`/requests/${item.id}/${action}`, { method: 'POST', csrf: session.csrfToken })
      const result = await api(`/account/requests/${item.id}`)
      recordTrace(`POST /${action}`, item.id, phase(result.item), true, Math.round(performance.now() - started))
      if (currentUser.current === owner) setNotice(`订单状态：${labels[phase(result.item)]}`)
    } catch (e) {
      recordTrace(`POST /${action}`, item.id, e.code || 'ERR', false, Math.round(performance.now() - started))
      if (currentUser.current === owner) setNotice(`${sessionFailure(e)} 请以刷新后的订单状态为准。`)
    } finally {
      lock.current = false; setBusy(false); setCancel(null); if (currentUser.current === owner) setRefresh(x => x + 1)
    }
  }

  async function logout() {
    if (busy) return
    try { await api('/auth/logout', { method: 'POST', csrf: session.csrfToken }); acceptSession(null); setView('discover'); setNotice('已退出登录。') }
    catch (e) { if (e.status === 401) acceptSession(null); setNotice(explain(e)) }
  }

  async function toggleSaved(shop) {
    if (localLife && !session) { setAuth(true); return }
    const feedback = text => { setSavedFeedback(text); setNotice(text) }
    const exists = savedItems.some(x => x.id === shop.id)
    if (!exists && savedItems.length >= 50) { feedback('最多可收藏 50 场活动，请先取消部分收藏。'); return }
    const next = exists ? savedItems.filter(x => x.id !== shop.id) : [{ ...shop, savedAt: new Date().toISOString() }, ...savedItems].slice(0, 50)
    try {
      if (localLife) await api(`/account/favorites/EVENT/${shop.id}`, { method: exists ? 'DELETE' : 'PUT', csrf: session.csrfToken })
      else localStorage.setItem(savedKey, JSON.stringify(next))
    } catch { feedback('收藏未保存，请检查浏览器存储权限后重试。'); return }
    setSavedItems(next)
    feedback(exists ? `已取消收藏「${shop.name}」。` : `已收藏「${shop.name}」，可在收藏页随时查看。`)
  }

  function resetFilters() { setQuery(''); setCategory(''); setArea(''); setSort('recommended'); setPage(1) }
  function clearFilter(setter, value = '') { setter(value); setPage(1) }
  function goOrders() { if (!session) setAuth(true); setSelected(null); setView('orders') }
  function openMandate(id, action = '') {
    setMandateId(id || null)
    setMandateAction(action || '')
    setSelected(null)
    if (id) {
      window.location.hash = `#/mandates/${id}${action ? `?action=${encodeURIComponent(action)}` : ''}`
    } else {
      window.location.hash = '#/mandates'
    }
    setView('mandates')
  }

  const unresolved = pending.filter(x => !orders?.items.some(item => item.requestKey === x.key))
  const allCategories = catalog?.categories || []
  const visibleCategories = showAllCategories ? allCategories : categoryOrder.filter(x => allCategories.includes(x))
  const activeFilterCount = [query, category, area, sort !== 'recommended'].filter(Boolean).length
  const activeFlowOrder = purchaseFlow ? orders?.items.find(x => x.requestKey === purchaseFlow.requestKey) : null
  const heroShop = catalog?.items?.[0]

  return <>
    <header className="topbar">
      <div className="top-inner">
        <a className="brand" href="/" aria-label="趣票首页"><Ticket size={25} /><span>趣票</span></a>
        <span className="demo-label">校园票务</span>
        <nav aria-label="主导航">
          <button aria-label="活动广场" className={view === 'discover' ? 'active' : ''} onClick={() => setView('discover')}><Grid2X2 size={17} />活动</button>
          <button aria-label="我的收藏" className={view === 'saved' ? 'active' : ''} onClick={() => { setSelected(null); setView('saved') }}><Heart size={17} fill={view === 'saved' ? 'currentColor' : 'none'} />收藏{savedItems.length > 0 && <span className="count saved-count">{savedItems.length}</span>}</button>
          <button aria-label="活动规划" className={view === 'plan' ? 'active' : ''} onClick={() => { setSelected(null); setView('plan') }}><Sparkles size={17} />规划</button>
          <button aria-label="智能票务助手" className={view === 'assistant' ? 'active' : ''} onClick={() => { setSelected(null); setView('assistant') }}><BrainCircuit size={17} />助手</button>
          <button aria-label="委托候补授权" className={view === 'mandates' ? 'active' : ''} onClick={() => openMandate(mandateId)}><ShieldCheck size={17} />委托</button>
          <button aria-label="我的票夹" className={view === 'orders' ? 'active' : ''} onClick={goOrders}><Ticket size={17} />票夹{orders?.pendingCount > 0 && <span className="count">{orders.pendingCount}</span>}</button>
          <button aria-label="运行监控" className={view === 'monitor' ? 'active' : ''} onClick={() => { setSelected(null); setView('monitor') }}><Activity size={17} />监控</button>
        </nav>
        <div className="account">
          {session
            ? <><span><UserRound size={16} />{session.user.displayName}</span><button className="icon" onClick={logout} disabled={busy} title="退出登录" aria-label="退出登录"><LogOut size={18} /></button></>
            : <button className="outline" disabled={!ready} onClick={() => setAuth(true)}><UserRound size={16} />{ready ? '登录 / 注册' : '连接中…'}</button>}
        </div>
      </div>
    </header>

    <main className="page">
      {authError && <p className="error" role="alert">{authError}</p>}

      {view === 'discover' ? <>
        <div className="heading home-heading">
          <div>
            <p className="eyebrow"><span className="city-pill"><MapPin size={13} />上海</span>校园演出与文体抢票</p>
            <h1>发现校园好现场</h1>
          </div>
          <div className="search">
            <Search size={19} />
            <input aria-label="搜索校园活动" placeholder="搜索演出、场馆或活动类型" value={query} maxLength={80} onChange={e => { setQuery(e.target.value); setPage(1) }} />
            {query && <button className="icon" aria-label="清空搜索" onClick={() => setQuery('')}><X size={16} /></button>}
          </div>
        </div>

        {heroShop && !query && !category && !area && (
          <button className="ticket-hero" onClick={() => setSelected(heroShop.id)} aria-label={`查看本周热门活动${heroShop.name}`}>
            <img src={resolveEventPoster(heroShop)} alt="" />
            <span className="ticket-hero-shade" />
            <span className="ticket-hero-copy">
              <small>本周焦点 · 限量抢票</small>
              <strong>{heroShop.name}</strong>
              <span className="hero-meta-row">
                <span>{heroShop.area}</span>
                {heroShop.nextSessionAt && <span>· {sessionWhen(heroShop.nextSessionAt)}</span>}
                <span>· ¥{money(heroShop.fromPrice)} 起</span>
                <span className="hero-stock-pill">{heroShop.totalAvailable > 0 ? `正在售票 · 余 ${heroShop.totalAvailable} 张` : '售罄可候补'}</span>
              </span>
              <b>查看场次与票档 <ArrowRight size={16} /></b>
            </span>
          </button>
        )}

        <div className="category-strip" role="group" aria-label="活动分类">
          <button aria-pressed={category === ''} className={category === '' ? 'selected' : ''} onClick={() => { setCategory(''); setPage(1) }}>
            <Grid2X2 size={15} />全部
          </button>
          {visibleCategories.map(x => {
            const Icon = categoryIcons[x] || Sparkles
            return (
              <button aria-pressed={category === x} className={category === x ? 'selected' : ''} onClick={() => { setCategory(x); setPage(1) }} key={x}>
                <Icon size={15} />{x}
              </button>
            )
          })}
          <button className="more-scenes" aria-expanded={showAllCategories} onClick={() => setShowAllCategories(x => !x)}>
            {showAllCategories ? '收起' : '更多'}
          </button>
        </div>

        {catalog?.items?.length > 0 && !query && !category && !area && (
          <section className="deal-band">
            <div className="section-heading">
              <div><h2>热门开抢</h2><p className="muted small">实时库存校验 · 售完支持候补</p></div>
              <span className="muted small">限量名额</span>
            </div>
            <div className="deal-list">
              {catalog.items.slice(0, 3).map(shop => (
                <button className="deal-item" key={shop.id} onClick={() => setSelected(shop.id)}>
                  <img src={resolveEventPoster(shop)} alt="" />
                  <span className="deal-item-copy">
                    <b>{shop.name}</b>
                    <small>{shop.area}{shop.nextSessionAt ? ` · ${sessionWhen(shop.nextSessionAt)}` : ''}</small>
                  </span>
                  <span className="deal-item-price">
                    <strong>¥{money(shop.fromPrice)}</strong>
                    <span className="deal-status-chip">{shop.totalAvailable > 0 ? `余 ${shop.totalAvailable} 张` : '可候补'}</span>
                  </span>
                </button>
              ))}
            </div>
          </section>
        )}

        <div className="catalog-toolbar">
          <div><h2>全部活动</h2><p className="muted small">按开票状态、价格与余票实时展示</p></div>
          <span className="muted small">{loading ? '更新中…' : `${catalog?.total || 0} 场活动`}</span>
        </div>

        <div className="catalog-controls">
          <label>校区<select aria-label="选择校区" value={area} onChange={e => { setArea(e.target.value); setPage(1) }}><option value="">全部校区</option>{(catalog?.areas || []).map(x => <option key={x}>{x}</option>)}</select></label>
          <div className="sort-tabs" role="group" aria-label="活动排序">
            {[['recommended', '综合推荐'], ['price', '价格优先'], ['availability', '余票优先']].map(([key, label]) => (
              <button key={key} aria-pressed={sort === key} className={sort === key ? 'selected' : ''} onClick={() => { setSort(key); setPage(1) }}>{label}</button>
            ))}
          </div>
        </div>

        {activeFilterCount > 0 && (
          <div className="active-filters" aria-live="polite">
            <span>已筛选 {activeFilterCount} 项</span>
            {query && <button onClick={() => clearFilter(setQuery)}>关键词：{query}<X size={13} /></button>}
            {category && <button onClick={() => clearFilter(setCategory)}>分类：{category}<X size={13} /></button>}
            {area && <button onClick={() => clearFilter(setArea)}>校区：{area}<X size={13} /></button>}
            {sort !== 'recommended' && <button onClick={() => clearFilter(setSort, 'recommended')}>{sort === 'price' ? '价格优先' : '余票优先'}<X size={13} /></button>}
            <button className="clear-filters" onClick={resetFilters}>清除全部</button>
          </div>
        )}

        {catalogError
          ? <div className="empty"><p className="error">{catalogError}</p><button className="outline" onClick={() => setRefresh(x => x + 1)}><RefreshCw size={16} />重新加载</button></div>
          : loading && !catalog
            ? <div className="shop-grid" aria-label="加载中">{[1, 2, 3, 4].map(x => <div className="skeleton" key={x} />)}</div>
            : catalog?.items.length
              ? <div className={`shop-grid ${loading ? 'updating' : ''}`} aria-live="polite">{catalog.items.map(shop => <EventCard key={shop.id} shop={shop} saved={savedItems.some(x => x.id === shop.id)} open={setSelected} toggle={toggleSaved} />)}</div>
              : <div className="empty"><Search size={30} /><h2>没有找到匹配的活动</h2><p className="muted">换个活动名称、分类或校区试试。</p><button className="outline" onClick={resetFilters}>清除筛选条件</button></div>}
        {catalog?.total > 12 && <Pager page={page} total={catalog.total} size={12} change={setPage} />}
      </> : view === 'saved' ? <>
        <div className="heading saved-heading"><div><p className="eyebrow">SAVED EVENTS</p><h1>我的收藏</h1><p className="muted">先收藏感兴趣的活动，决定好后再抢票。</p></div><button className="outline" onClick={() => setView('discover')}><Search size={16} />继续发现</button></div>
        {savedItems.length
          ? <><div className="saved-summary"><Heart size={18} fill="currentColor" /><span>已收藏 {savedItems.length} 场活动</span><small>保存在当前浏览器 · 余票与价格以详情实时信息为准</small></div><div className="shop-grid saved-grid">{savedItems.map(shop => <EventCard key={shop.id} shop={shop} saved open={setSelected} toggle={toggleSaved} />)}</div></>
          : <div className="empty saved-empty"><span className="empty-icon"><Heart size={31} /></span><h2>还没有收藏活动</h2><p className="muted">点击活动卡片右上角的爱心，就能保存在当前浏览器，方便下次查看。</p><button className="primary" onClick={() => setView('discover')}>去发现活动 <ArrowRight size={16} /></button></div>}
      </> : view === 'plan' ? <Planner session={session} openAuth={() => setAuth(true)} sessionFailure={sessionFailure} />
        : view === 'assistant' ? <TicketAssistant key={user || 'guest'} session={session} openAuth={() => setAuth(true)} openActivity={activity => { setAssistantTarget(activity.activityId); setSelected(activity.shopId) }} openOrders={goOrders} openMandate={openMandate} sessionFailure={sessionFailure} />
          : view === 'mandates' ? <MandateConsole session={session} selectedId={mandateId} initialAction={mandateAction} onSelectId={id => { setMandateId(id); setMandateAction(''); if (id) window.location.hash = `#/mandates/${id}` }} openAuth={() => setAuth(true)} sessionFailure={sessionFailure} />
            : view === 'monitor' ? <PipelineMonitor catalog={catalog} traces={traces} />
            : <>
              <div className="heading"><div><p className="eyebrow">MY TICKETS</p><h1>我的票夹</h1><p className="muted">异步抢票结果、倒计时支付、候补与退款记录。</p></div><button className="outline" onClick={() => setRefresh(x => x + 1)} disabled={!session || busy}><RefreshCw size={16} />刷新</button></div>
              {!session ? <div className="empty"><UserRound size={32} /><h2>登录后查看你的订单</h2><button className="primary" onClick={() => setAuth(true)}>登录 / 注册</button></div> : <>
                <PurchaseFeedback
                  flow={purchaseFlow}
                  orderItem={activeFlowOrder}
                  tick={tick}
                  skew={skew.current}
                  busy={busy}
                  sandboxPayments={sandboxPayments}
                  onPay={setPaymentOrder}
                  onConfirm={item => transition(item, 'confirm')}
                  onCheckByKey={check}
                  onRetry={flow => purchase(flow.offer || { id: flow.activityId }, flow.shop || {}, { key: flow.requestKey, activityId: flow.activityId, offerTitle: flow.offerTitle, shopName: flow.shopName, createdAt: new Date().toISOString() })}
                  onJoinWaitlist={joinWaitlist}
                  onDismiss={() => setPurchaseFlow(null)}
                />

                {unresolved.length > 0 && (
                  <section className="recovery">
                    <h2><Clock3 size={19} />结果待确认</h2>
                    <p className="muted small">网络中断或限流不代表下单失败，查结果（by-key）或重试都会沿用原幂等键。</p>
                    {unresolved.map(intent => (
                      <div className="recovery-row" key={intent.key}>
                        <div><strong>{intent.shopName} · {intent.offerTitle}</strong><p className="muted small">{when(intent.createdAt)} · 幂等键 {intent.key.slice(0, 8)}</p></div>
                        <div className="actions"><button className="outline" disabled={busy} onClick={() => check(intent)}>查结果</button><button className="outline" disabled={busy} onClick={() => purchase({ id: intent.activityId }, {}, intent)}>原请求重试</button></div>
                      </div>
                    ))}
                  </section>
                )}

                {waitlistsError && <p className="error" role="alert">{waitlistsError}</p>}
                {waitlists?.items?.some(x => ['WAITING', 'PROMOTING'].includes(x.state)) && (
                  <section className="waitlist-panel">
                    <div className="waitlist-heading"><div><h2><ListOrdered size={19} />我的候补</h2><p className="muted small">名额释放后将尝试自动补位，成功后会生成待支付订单。</p></div></div>
                    {waitlists.items.filter(x => ['WAITING', 'PROMOTING'].includes(x.state)).map(entry => (
                      <article className="waitlist-row" key={entry.id}>
                        <img src={resolveEventPoster(entry)} alt="" />
                        <div><strong>{entry.shopName} · {entry.offerTitle}</strong><p className="muted small">{entry.state === 'WAITING' ? `当前第 ${entry.position} 位` : '正在为你锁定释放的名额'} · {when(entry.createdAt)}</p></div>
                        <span className={`status ${entry.state.toLowerCase()}`}>{waitlistLabels[entry.state]}</span>
                        {entry.state === 'WAITING' && <button className="outline compact" disabled={busy} onClick={() => cancelWaitlist(entry)}>退出候补</button>}
                      </article>
                    ))}
                  </section>
                )}

                <section className="history-access"><div><h2>历史订单（分表投影查询）</h2><p className="muted small">后台异步投影至 32 张按用户路由的历史查询表。最新状态与操作请以当前订单列表为准。</p></div><button className="outline" onClick={() => { setShowHistory(x => !x); setHistoryPage(1); setHistory(null); setHistoryError('') }}>{showHistory ? '收起历史查询' : '查看历史查询'}</button></section>
                {showHistory && <section className="history-panel" aria-label="历史订单结果">{historyError ? <p className="error" role="alert">{historyError}</p> : !history ? <p className="empty">正在加载历史订单…</p> : history.items.length ? <><p className="history-consistency"><ShieldCheck size={15} />订单记录 · 共 {history.total} 条</p><div className="history-list">{history.items.map(item => <article className="history-row" key={item.id}><img src={resolveEventPoster(item)} alt="" /><div><strong>{item.shopName || '活动订单'}</strong><p>{item.offerTitle || `活动 ${item.activityId}`}</p><p className="muted small">{when(item.createdAt)} · 订单 {item.id.slice(0, 8)}</p></div><b>¥{money(item.priceCents)}</b><span className={`status ${item.state.toLowerCase()}`}>{labels[item.state] || item.state}</span></article>)}</div>{history.total > 20 && <Pager page={historyPage} total={history.total} size={20} change={setHistoryPage} />}</> : <div className="empty"><Ticket size={28} /><h2>暂无历史订单</h2><p className="muted">新订单会由后台同步，稍后自动刷新。</p></div>}</section>}

                <div className="order-tabs" role="group" aria-label="订单筛选">
                  {[['', '全部订单'], ['pending', '处理中'], ['confirmed', '已出票'], ['closed', '已关闭']].map(([key, label]) => (
                    <button key={key} className={filter === key ? 'selected' : ''} aria-pressed={filter === key} onClick={() => { setFilter(key); setOrderPage(1); setOrders(null) }}>{label}</button>
                  ))}
                </div>

                {ordersError && <p className="error" role="alert">{ordersError}</p>}
                {!orders && !ordersError ? <p className="empty">正在读取订单…</p> : orders?.items.length ? (
                  <div className="order-list">
                    {orders.items.map(item => {
                      const state = phase(item), left = Math.max(0, Math.ceil((Date.parse(item.confirmUntil) - tick - skew.current) / 1000))
                      const progress = state === 'ACCEPTED' ? 1 : state === 'PENDING_CONFIRM' ? 2 : state === 'CONFIRMED' ? 3 : 1
                      const stubClass = state === 'CONFIRMED' ? 'stub-confirmed' : state === 'PENDING_CONFIRM' ? 'stub-pending' : ''
                      return (
                        <article className={`order ${stubClass}`} key={item.id}>
                          <div className="order-top"><span>{when(item.createdAt)} <span className="request-number">· 请求 {item.id.slice(0, 8)}</span></span><span className={`status ${state.toLowerCase()}`}>{labels[state]}</span></div>
                          <div className="order-body">
                            <img src={resolveEventPoster(item)} alt={item.shopName || '校园活动'} />
                            <div className="order-info">
                              <h2>{item.shopName || '活动订单'}</h2>
                              <p>{item.offerTitle || `活动 ${item.activityId}`}</p>
                              <p className="muted small">
                                {state === 'PENDING_CONFIRM'
                                  ? left > 0 ? `剩余 ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')} 支付` : '支付时间已到，正在核对状态…'
                                  : state === 'ACCEPTED'
                                    ? 'Outbox / RocketMQ 异步建单确认中，尚未生成最终订单'
                                    : state === 'REJECTED'
                                      ? explain({ code: item.reason })
                                      : state === 'CONFIRMED'
                                        ? '电子票已生成 · 请按活动要求入场'
                                        : '订单已关闭'}
                              </p>
                            </div>
                            <b className="order-price">¥{money(item.priceCents || 0)}</b>
                          </div>
                          <div className={`order-progress ${['REJECTED', 'EXPIRED', 'CANCELLED'].includes(state) ? 'closed' : ''}`}>
                            {[['请求受理', 1], ['余票确认', 2], ['出票完成', 3]].map(([name, step]) => (
                              <span key={name} className={progress >= step ? 'done' : ''}><i>{progress > step ? <Check size={12} /> : step}</i><b>{name}</b></span>
                            ))}
                          </div>
                          {state === 'PENDING_CONFIRM' && (
                            <div className="order-footer">
                              <span className="muted small">每人每票档限购一次，超时将由延迟关单释放库存</span>
                              <div className="actions">
                                <button className="outline" disabled={busy} onClick={() => setCancel(item)}>取消订单</button>
                                <button className="primary" disabled={busy || left === 0} onClick={() => sandboxPayments ? setPaymentOrder(item) : transition(item, 'confirm')}><Check size={16} />{sandboxPayments ? '模拟支付' : '确认出票'}</button>
                              </div>
                            </div>
                          )}
                          {sandboxPayments && item.orderState && state !== 'PENDING_CONFIRM' && (
                            <div className="order-footer"><span className="muted small">查看模拟付款流水及迟到付款自动退款进度</span><button className="outline" onClick={() => setPaymentOrder(item)}>付款记录</button></div>
                          )}
                        </article>
                      )
                    })}
                  </div>
                ) : !ordersError && <div className="empty"><Ticket size={32} /><h2>票夹还是空的</h2><button className="text-button" onClick={() => setView('discover')}>去活动广场 <ArrowRight size={16} /></button></div>}
                {orders?.total > 20 && <Pager page={orderPage} total={orders.total} size={20} change={setOrderPage} />}
              </>}
            </>}
    </main>

    <footer className="footer"><span>趣票 QUPIAO</span><span>高并发校园文体活动抢票平台 · 模拟支付演示 · 不涉及真实资金</span></footer>

    {selected && (
      <Modal wide title={detail?.shop.name || '活动详情'} close={() => { setSelected(null); setAssistantTarget(null) }}>
        {detailError ? (
          <div className="empty"><p className="error" role="alert">{detailError}</p><button className="outline" onClick={() => setRefresh(x => x + 1)}><RefreshCw size={16} />重新加载活动</button></div>
        ) : !detail ? (
          <p className="empty">加载中…</p>
        ) : (
          <div className="shop-detail">
            <div className="detail-top-grid">
              <div className="detail-poster-wrap">
                <img src={resolveEventPoster(detail.shop)} alt={detail.shop.name} />
              </div>
              <div className="detail-summary-col">
                <div className="detail-title-row">
                  <span className="tag">{detail.shop.category}</span>
                  <button className={`detail-save ${savedItems.some(x => x.id === detail.shop.id) ? 'saved' : ''}`} aria-pressed={savedItems.some(x => x.id === detail.shop.id)} onClick={() => toggleSaved(detail.shop)}>
                    <Heart size={15} fill={savedItems.some(x => x.id === detail.shop.id) ? 'currentColor' : 'none'} />
                    {savedItems.some(x => x.id === detail.shop.id) ? '已收藏' : '收藏'}
                  </button>
                </div>
                <p className="detail-desc">{detail.shop.description}</p>
                <div className="detail-info-pills">
                  <span><MapPin size={14} />{detail.shop.address}</span>
                  <span><Clock3 size={14} />{detail.profile.businessHours}</span>
                  <span><ShieldCheck size={14} />限购一单 · 5 分钟超时关单</span>
                </div>
              </div>
            </div>

            {savedFeedback && <p className="save-feedback" role="status">{savedFeedback}</p>}

            <h3 ref={offersHeading} tabIndex={-1} className="offer-section-title">
              选择票档 <span className="muted small">{detail.offers.length} 个票档</span>
            </h3>
            {detail.offers.map(offer => {
              const now = tick + skew.current
              const startsAtMs = Date.parse(offer.startsAt)
              const endsAtMs = Date.parse(offer.endsAt)
              const upcoming = now < startsAtMs
              const open = now >= startsAtMs && now < endsAtMs
              const available = offer.available > 0 && open
              return (
                <section className="offer" id={`ticket-offer-${offer.id}`} tabIndex={-1} key={offer.id}>
                  <div className="offer-header">
                    <div>
                      <h3>{offer.title}</h3>
                      <p className="muted small">票面价 ¥{money(offer.faceValueCents)} · 实时剩余 {offer.available} / {offer.capacity} 张</p>
                    </div>
                    <b className="price"><small>¥</small>{money(offer.priceCents)}</b>
                  </div>
                  <p className="terms">{offer.terms}</p>
                  <div className="offer-bottom">
                    <span className="muted small">
                      <Timer size={13} />
                      {upcoming
                        ? `距离开抢 ${formatCountdown(startsAtMs - now)}（${when(offer.startsAt)} 开售）`
                        : `${when(offer.endsAt)} 截止`}
                    </span>
                    {offer.available === 0 && open ? (
                      <button className="outline waitlist-button" disabled={busy || !ready} onClick={() => joinWaitlist(offer)}>
                        <Users size={16} />{session ? '加入候补' : '登录后候补'}
                      </button>
                    ) : (
                      <button className="primary" disabled={!available || busy || !ready} onClick={() => purchase(offer, detail.shop)}>
                        {!available ? (upcoming ? '尚未开售' : '抢票已结束') : busy ? '正在提交…' : session ? '立即抢票' : '登录后抢票'}
                        <ArrowRight size={16} />
                      </button>
                    )}
                  </div>
                </section>
              )
            })}
            {!detail.offers.length && <p className="empty">当前暂无在售票档。</p>}

            <section className="service-notice"><h3><Info size={17} />购票与入场须知</h3><p>{detail.profile.serviceNotice}</p></section>
          </div>
        )}
      </Modal>
    )}

    {auth && <AuthForm close={() => setAuth(false)} done={value => { acceptSession(value); setAuth(false); setNotice('登录成功。'); setRefresh(x => x + 1) }} />}
    {paymentOrder && session && <Modal title="订单支付" close={() => setPaymentOrder(null)}><Payment key={`${user}:${paymentOrder.id}`} item={paymentOrder} session={session} changed={() => setRefresh(x => x + 1)} sessionFailure={sessionFailure} /></Modal>}
    {cancel && <Modal title="取消这笔订单？" close={() => { if (!busy) setCancel(null) }}><p>取消后名额将回补，但你不能再次购买同一票档。</p><p className="muted small">{cancel.shopName} · {cancel.offerTitle}</p><div className="modal-actions"><button className="outline" disabled={busy} onClick={() => setCancel(null)}>保留订单</button><button className="danger" disabled={busy} onClick={() => transition(cancel, 'cancel')}>{busy ? '处理中…' : '确认取消'}</button></div></Modal>}
    {notice && !(selected && savedFeedback === notice) && <div className="toast" role="status"><span>{notice}</span><button className="icon" aria-label="关闭提示" onClick={() => setNotice('')}><X size={18} /></button></div>}
  </>
}

function Pager({ page, total, size, change }) {
  return (
    <div className="pager">
      <button className="icon" title="上一页" aria-label="上一页" disabled={page === 1} onClick={() => change(page - 1)}><ChevronLeft size={19} /></button>
      <span>{page} / {Math.ceil(total / size)}</span>
      <button className="icon" title="下一页" aria-label="下一页" disabled={page * size >= total} onClick={() => change(page + 1)}><ChevronRight size={19} /></button>
    </div>
  )
}
