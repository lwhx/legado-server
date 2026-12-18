/**
 * 视频与短剧播放第 3 阶段：移动端手势、能力探测与受控预解析策略（纯逻辑模块，便于单测验证）。
 *
 * 严格遵循开发说明书 §05.2 / §05.3 / §08.2：
 * - 竖屏滑动切集：仅在竖屏模式且纵向位移超过视口高度 12%（最低 60px）且纵向明显大于横向（>= 1.6 倍）时触发，
 *   单次手势只切一集；进度条、控制栏、系统边缘（24px）、选集抽屉与按钮区绝不抢手势；
 * - 长按临时 2x 倍速：按住 >= 350ms 且位移 < 10px 触发，松手 / 取消 / 失焦 / 切后台立刻恢复原倍速；
 * - 画中画（PiP）与硬件音量探测：不支持的能力自动隐藏，不渲染假按钮；
 * - 受控下一集预解析：默认省流关闭；弱网、省流模式、页面隐藏或当前集卡顿/错误时自动停用。
 */

export const PORTRAIT_SWIPE_VIEWPORT_RATIO = 0.12
export const PORTRAIT_SWIPE_MIN_PX = 60
export const PORTRAIT_SWIPE_DOMINANCE_RATIO = 1.6
export const SYSTEM_EDGE_GUARD_PX = 24
export const LONG_PRESS_DELAY_MS = 350
export const LONG_PRESS_MAX_DRIFT_PX = 10
export const LONG_PRESS_BOOST_RATE = 2

export type PortraitSwipeDirection = 'next' | 'prev' | null

export function isPortraitAspect(width: number, height: number): boolean {
  if (!Number.isFinite(width) || !Number.isFinite(height) || width <= 0 || height <= 0) {
    return false
  }
  return height > width * 1.05
}

export function isSystemEdgeTouch(
  clientX: number,
  clientY: number,
  viewportWidth: number,
  viewportHeight: number,
  edgePx = SYSTEM_EDGE_GUARD_PX,
): boolean {
  if (viewportWidth <= 0 || viewportHeight <= 0) return false
  return (
    clientX <= edgePx ||
    clientX >= viewportWidth - edgePx ||
    clientY <= edgePx ||
    clientY >= viewportHeight - edgePx
  )
}

/**
 * 判定指针事件落点是否属于交互/排除区域（绝不与抽屉滚动、时间轴拖动、按钮点击冲突）。
 */
export function shouldIgnoreStageGestureTarget(target: EventTarget | null): boolean {
  if (!target || typeof (target as Element).closest !== 'function') return false
  const el = target as Element
  return Boolean(
    el.closest(
      [
        '.video-control-bar',
        '.video-episode-panel',
        '.video-drawer-backdrop',
        '.video-overlay-card',
        '.video-banner',
        '.video-topbar',
        '.art-bottom',
        '.art-progress',
        '.art-controls',
        '.art-setting',
        '.art-contextmenu',
        'button',
        'a',
        'input',
        'select',
        'textarea',
        'label',
        '[role="slider"]',
        '[role="dialog"]',
        '[data-gesture-ignore="true"]',
      ].join(','),
    ),
  )
}

/**
 * 评估一次完整纵向手势是否触发切集（单次手势最多返回 'next' 或 'prev'，绝不连切多集）。
 */
export function evaluatePortraitSwipe(params: {
  startX: number
  startY: number
  endX: number
  endY: number
  viewportWidth: number
  viewportHeight: number
  wasLongPressBoosted?: boolean
}): PortraitSwipeDirection {
  if (params.wasLongPressBoosted) return null
  if (isSystemEdgeTouch(params.startX, params.startY, params.viewportWidth, params.viewportHeight)) {
    return null
  }
  const dx = params.endX - params.startX
  const dy = params.endY - params.startY
  const absX = Math.abs(dx)
  const absY = Math.abs(dy)
  const threshold = Math.max(PORTRAIT_SWIPE_MIN_PX, params.viewportHeight * PORTRAIT_SWIPE_VIEWPORT_RATIO)
  if (absY < threshold) return null
  if (absX > 0 && absY < absX * PORTRAIT_SWIPE_DOMINANCE_RATIO) return null
  // 上滑（dy < 0）下一集，下滑（dy > 0）上一集
  return dy < 0 ? 'next' : 'prev'
}

export interface LongPressSpeedOptions {
  delayMs?: number
  maxDriftPx?: number
  boostRate?: number
  onBoostStart: (boostRate: number) => void
  onBoostEnd: (restoredRate: number) => void
}

/**
 * 长按临时 2x 倍速状态机：保证任何取消路径（松手/拖走/pointercancel/切后台/卸载）都严格恢复原倍速。
 */
export class LongPressSpeedController {
  private readonly delayMs: number
  private readonly maxDriftPx: number
  private readonly boostRate: number
  private readonly onBoostStart: (rate: number) => void
  private readonly onBoostEnd: (restoredRate: number) => void

  private timer: ReturnType<typeof setTimeout> | null = null
  private startX = 0
  private startY = 0
  private savedRate = 1
  private boosted = false
  private armed = false

  constructor(options: LongPressSpeedOptions) {
    this.delayMs = options.delayMs ?? LONG_PRESS_DELAY_MS
    this.maxDriftPx = options.maxDriftPx ?? LONG_PRESS_MAX_DRIFT_PX
    this.boostRate = options.boostRate ?? LONG_PRESS_BOOST_RATE
    this.onBoostStart = options.onBoostStart
    this.onBoostEnd = options.onBoostEnd
  }

  start(clientX: number, clientY: number, currentRate: number): void {
    this.cancel()
    this.startX = clientX
    this.startY = clientY
    this.savedRate = currentRate
    this.armed = true
    this.timer = setTimeout(() => {
      this.timer = null
      if (!this.armed) return
      this.boosted = true
      this.onBoostStart(this.boostRate)
    }, this.delayMs)
  }

  move(clientX: number, clientY: number): void {
    if (!this.armed || this.boosted) return
    const dist = Math.hypot(clientX - this.startX, clientY - this.startY)
    if (dist > this.maxDriftPx) {
      this.cancel()
    }
  }

  /** 结束手势并返回本次是否曾经进入长按加速态。 */
  end(): boolean {
    const wasBoosted = this.boosted
    this.cancel()
    return wasBoosted
  }

  cancel(): void {
    this.armed = false
    if (this.timer !== null) {
      clearTimeout(this.timer)
      this.timer = null
    }
    if (this.boosted) {
      this.boosted = false
      this.onBoostEnd(this.savedRate)
    }
  }

  isBoosted(): boolean {
    return this.boosted
  }
}

type SafariPipVideo = HTMLVideoElement & {
  webkitSupportsPresentationMode?: (mode: string) => boolean
  webkitPresentationMode?: string
  webkitSetPresentationMode?: (mode: string) => void
}

export function detectPipSupport(video?: HTMLVideoElement | null): boolean {
  if (typeof document === 'undefined') return false
  if (video) {
    const safariVideo = video as SafariPipVideo
    if (typeof safariVideo.webkitSupportsPresentationMode === 'function') {
      try {
        if (safariVideo.webkitSupportsPresentationMode('picture-in-picture')) return true
      } catch {
        // ignore
      }
    }
    if (video.disablePictureInPicture) return false
    if (document.pictureInPictureEnabled && typeof video.requestPictureInPicture === 'function') {
      return true
    }
    return false
  }
  return Boolean(document.pictureInPictureEnabled)
}

export function isHardwareVolumeOnlyDevice(userAgent?: string, maxTouchPoints?: number): boolean {
  const ua = userAgent ?? (typeof navigator !== 'undefined' ? navigator.userAgent : '')
  const touches = maxTouchPoints ?? (typeof navigator !== 'undefined' ? navigator.maxTouchPoints ?? 0 : 0)
  if (/iPhone|iPod|iPad/i.test(ua)) return true
  if (/Macintosh/i.test(ua) && touches > 1) return true
  return false
}

export interface NextPrefetchGuardInput {
  userEnabled: boolean
  documentHidden: boolean
  saveData?: boolean
  effectiveType?: string | null
  playerState: string
  hasNextEpisode: boolean
  alreadyPrefetched: boolean
}

const SLOW_NETWORK_TYPES = new Set(['slow-2g', '2g', '3g'])

/**
 * 第 3 阶段下一集受控预解析守卫（§5.3）：
 * 默认省流不开启；开启后在省流模式、弱网、页面隐藏或当前集缓冲/错误态自动停用。
 */
export function shouldPrefetchNextEpisode(input: NextPrefetchGuardInput): boolean {
  if (!input.userEnabled) return false
  if (input.documentHidden) return false
  if (input.saveData) return false
  if (input.effectiveType && SLOW_NETWORK_TYPES.has(input.effectiveType.toLowerCase())) return false
  if (input.playerState !== 'playing') return false
  if (!input.hasNextEpisode || input.alreadyPrefetched) return false
  return true
}

export function readNetworkHint(): { saveData: boolean; effectiveType: string | null } {
  if (typeof navigator === 'undefined') {
    return { saveData: false, effectiveType: null }
  }
  const conn = (navigator as Navigator & {
    connection?: { saveData?: boolean; effectiveType?: string }
  }).connection
  return {
    saveData: Boolean(conn?.saveData),
    effectiveType: typeof conn?.effectiveType === 'string' ? conn.effectiveType : null,
  }
}
