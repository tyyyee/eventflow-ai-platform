// Maps campus event titles/categories to verified real photography bundled under public/.
const TITLE_MATCHERS = [
  [/音乐节|草坪音乐|演唱会|乐队/, '/event-photos/music-festival.jpg'],
  [/脱口秀|话剧|戏剧|喜剧/, '/local-photos/cafe-interior-5.jpg'],
  [/篮球|全明星|体育|羽毛球/, '/local-photos/badminton-4.jpg'],
  [/电影|放映/, '/local-photos/cafe-interior-9.jpg'],
  [/天文|星空/, '/event-photos/music-festival.jpg'],
  [/攀岩|挑战/, '/local-photos/indoor-climbing-4.jpg'],
  [/艺术|美术|展览|市集/, '/local-photos/art-gallery-3.jpg'],
  [/人工智能|辩论|讲座|论坛/, '/local-photos/library-interior-5.jpg'],
  [/非遗|手作|陶艺/, '/local-photos/pottery-0.jpg'],
  [/烘焙|甜点/, '/local-photos/bakery-2.jpg'],
  [/正念|减压|瑜伽/, '/local-photos/yoga-mat-1.jpg'],
  [/桌游|社团/, '/local-photos/board-game-0.jpg'],
]

const CATEGORY_FALLBACK = {
  '音乐演出': '/event-photos/music-festival.jpg',
  '戏剧舞台': '/local-photos/cafe-interior-5.jpg',
  '校园赛事': '/local-photos/badminton-4.jpg',
  '电影放映': '/local-photos/cafe-interior-9.jpg',
  '展览市集': '/local-photos/art-gallery-3.jpg',
  '讲座论坛': '/local-photos/library-interior-5.jpg',
  '创意工坊': '/local-photos/pottery-0.jpg',
  '运动体验': '/local-photos/indoor-climbing-4.jpg',
  '社团活动': '/local-photos/board-game-0.jpg',
}

export function resolveEventPoster(shop) {
  if (!shop) return '/event-photos/music-festival.jpg'
  const raw = shop.imagePath || ''
  if (raw && !raw.endsWith('.svg')) return raw
  const name = shop.name || shop.shopName || ''
  for (const [pattern, photo] of TITLE_MATCHERS) {
    if (pattern.test(name)) return photo
  }
  if (shop.category && CATEGORY_FALLBACK[shop.category]) {
    return CATEGORY_FALLBACK[shop.category]
  }
  return raw || '/event-photos/music-festival.jpg'
}
