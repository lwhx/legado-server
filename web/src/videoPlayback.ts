import type Artplayer from 'artplayer'
import type Hls from 'hls.js'
import { detectPipSupport } from './videoGestures'

export type VideoFormat = 'mp4' | 'hls'
export type VideoPlaybackStrategy = 'native-mp4' | 'hls-js' | 'native-hls' | 'unsupported'
export type VideoMediaErrorKind = 'offline' | 'network' | 'decode' | 'unsupported' | 'aborted' | 'expired'

export interface VideoMediaErrorInfo {
  kind: VideoMediaErrorKind
  retryable: boolean
  httpStatus?: number
  detail?: string
}

export const STOP_OTHER_MEDIA_EVENT = 'legado:stop-other-media'

/**
 * 纯策略选择器（与浏览器 DOM 解耦，便于单测验证）：
 * - MP4 走浏览器原生 `<video>`；
 * - HLS 优先由 `hls.js`（MSE）接管，保证无 `.m3u8` 后缀的地址也能按服务端 `format: "hls"` 稳定播放；
 * - 在不支持 MSE 但原生支持 HLS 的浏览器（如 iOS Safari）回退到原生 HLS；
 * - 两者均不支持时返回 `unsupported`，由上层给出明确错误与替代入口。
 */
export function selectPlaybackStrategy(
  format: VideoFormat,
  capabilities: { canNativeHls: boolean; hlsJsSupported: boolean },
): VideoPlaybackStrategy {
  if (format === 'mp4') return 'native-mp4'
  if (capabilities.hlsJsSupported) return 'hls-js'
  if (capabilities.canNativeHls) return 'native-hls'
  return 'unsupported'
}

/**
 * §07 混合内容显式前置检测：
 * 当站点运行在 HTTPS 下且服务端返回明文 `http://` 直链时，现代浏览器会直接拦截媒体请求。
 * 提前识别并引导用户启用受控媒体转发、打开来源页或换源，避免落入笼统网络错误。
 */
export function isMixedContentBlockedUrl(
  playUrl: string,
  transport: 'direct' | 'proxy',
  pageProtocol?: string,
): boolean {
  if (transport !== 'direct') return false
  const proto = (pageProtocol ?? (typeof window !== 'undefined' ? window.location.protocol : '')).trim().toLowerCase()
  if (proto !== 'https:') return false
  return playUrl.trim().toLowerCase().startsWith('http://')
}

/**
 * §04.1 可内嵌网页源隔离 iframe 守卫：
 * 仅当服务端明确返回 `embedAllowed === true`（命中后台域名白名单）且不存在 HTTPS→HTTP 混合内容时允许启用隔离预览。
 */
export function isEmbedIframeAllowed(
  webpage: { pageUrl: string; embedAllowed?: boolean } | null | undefined,
  pageProtocol?: string,
): boolean {
  if (!webpage || webpage.embedAllowed !== true) return false
  const url = webpage.pageUrl.trim().toLowerCase()
  if (!url.startsWith('https://') && !url.startsWith('http://')) return false
  const proto = (pageProtocol ?? (typeof window !== 'undefined' ? window.location.protocol : '')).trim().toLowerCase()
  if (proto === 'https:' && url.startsWith('http://')) return false
  return true
}

export function isAutoplayBlockedError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const name = (err as { name?: string }).name
  const msg = String((err as { message?: string }).message ?? '')
  return name === 'NotAllowedError' || /not allowed|user gesture|autoplay/i.test(msg)
}

export function isPlayAbortedError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const name = (err as { name?: string }).name
  const msg = String((err as { message?: string }).message ?? '')
  return name === 'AbortError' || /interrupted by a call to pause|interrupted by a new load/i.test(msg)
}

/**
 * 将浏览器 `<video>` / HLS.js 播放失败归类为准确原因，绝不一律甩锅 CORS 或 403。
 */
export function classifyVideoMediaError(
  mediaErrorCode?: number | null,
  hlsErrorType?: string | null,
  offline = false,
  httpStatus?: number | null,
): VideoMediaErrorInfo {
  if (offline) {
    return { kind: 'offline', retryable: true, detail: 'offline' }
  }
  if (httpStatus === 410 || httpStatus === 403) {
    return { kind: 'expired', retryable: true, httpStatus, detail: `HTTP_${httpStatus}` }
  }
  if (hlsErrorType === 'networkError') {
    return { kind: 'network', retryable: true, httpStatus: httpStatus ?? undefined, detail: hlsErrorType }
  }
  if (hlsErrorType === 'mediaError') {
    return { kind: 'decode', retryable: true, httpStatus: httpStatus ?? undefined, detail: hlsErrorType }
  }
  switch (mediaErrorCode) {
    case 1:
      return { kind: 'aborted', retryable: true, detail: 'MEDIA_ERR_ABORTED' }
    case 2:
      return { kind: 'network', retryable: true, detail: 'MEDIA_ERR_NETWORK' }
    case 3:
      return { kind: 'decode', retryable: true, detail: 'MEDIA_ERR_DECODE' }
    case 4:
      return { kind: 'unsupported', retryable: true, detail: 'MEDIA_ERR_SRC_NOT_SUPPORTED' }
    default:
      return { kind: 'network', retryable: true, httpStatus: httpStatus ?? undefined, detail: hlsErrorType ?? undefined }
  }
}

/**
 * 媒体互斥：视频开始播放前，立即停止页面上可能存在的 TTS 朗读与其他 `<audio>`/`<video>`。
 */
export function stopOtherMediaPlayback(currentVideo?: HTMLVideoElement | null): void {
  if (typeof window === 'undefined') return
  try {
    if ('speechSynthesis' in window && (window.speechSynthesis.speaking || window.speechSynthesis.paused)) {
      window.speechSynthesis.cancel()
    }
  } catch {
    // ignore speechSynthesis errors
  }
  try {
    window.dispatchEvent(new CustomEvent(STOP_OTHER_MEDIA_EVENT, { detail: { source: 'video' } }))
  } catch {
    // ignore
  }
  try {
    if (typeof document !== 'undefined') {
      document.querySelectorAll('audio, video').forEach(el => {
        if (el !== currentVideo && el instanceof HTMLMediaElement && !el.paused) {
          el.pause()
        }
      })
    }
  } catch {
    // ignore
  }
}

export interface VideoPlayingInfo {
  currentSec: number
  durationSec: number
  readyState: number
  videoWidth: number
  videoHeight: number
  initialSeekPending: boolean
  playbackCycleId: number
}

export interface VideoTimeUpdateInfo {
  readyState: number
  videoWidth: number
  videoHeight: number
  initialSeekPending: boolean
  paused: boolean
}

export interface VideoSeekedInfo {
  programmatic: boolean
  initialSeekCompleted: boolean
}

export interface VideoMountOptions {
  container: HTMLDivElement
  playUrl: string
  format: VideoFormat
  playbackRate: number
  initialSeekSec?: number
  autoPlay?: boolean
  onMetadata?: (durationSec: number, width: number, height: number) => void
  onPlaying?: (info: VideoPlayingInfo) => void
  onPaused?: () => void
  onBuffering?: () => void
  onTimeUpdate?: (currentSec: number, durationSec: number, info: VideoTimeUpdateInfo) => void
  onSeeked?: (currentSec: number, durationSec: number, info: VideoSeekedInfo) => void
  onEnded?: (info: { playbackCycleId: number }) => void
  onAutoplayBlocked?: () => void
  onPipChange?: (inPip: boolean) => void
  onError?: (err: VideoMediaErrorInfo) => void
}

/**
 * 单例可控媒体加载器（封装 Artplayer + HLS.js + 原生 `<video>`）：
 * - 按需动态加载 `artplayer` 与 `hls.js`，不污染主应用首屏包；
 * - 每次加载或销毁严格递增代际并清理 HLS/Artplayer/`<video>` 资源，兼容 React 19 StrictMode 双挂载。
 */
export class VideoPlaybackController {
  private art: Artplayer | null = null
  private hls: Hls | null = null
  private video: HTMLVideoElement | null = null
  private cleanupListeners: Array<() => void> = []
  private generation = 0
  private destroyed = false
  private programmaticSeeksInFlight = 0
  private initialSeekPending = false
  private endedEmittedForCycle = false
  private currentCycleId = 0

  async mount(options: VideoMountOptions): Promise<void> {
    if (this.destroyed) return
    this.teardownMedia()
    const myGen = ++this.generation
    this.programmaticSeeksInFlight = 0
    this.initialSeekPending = (options.initialSeekSec ?? 0) > 0.25
    this.endedEmittedForCycle = false
    this.currentCycleId += 1

    const [{ default: ArtplayerCtor }, hlsModule] = await Promise.all([
      import('artplayer'),
      options.format === 'hls' ? import('hls.js') : Promise.resolve(null),
    ])

    if (this.destroyed || myGen !== this.generation) return

    const HlsCtor = hlsModule?.default ?? null
    const probeVideo = document.createElement('video')
    const canNativeHls = Boolean(probeVideo.canPlayType('application/vnd.apple.mpegurl'))
    const hlsJsSupported = Boolean(HlsCtor && typeof HlsCtor.isSupported === 'function' && HlsCtor.isSupported())
    const strategy = selectPlaybackStrategy(options.format, { canNativeHls, hlsJsSupported })

    if (strategy === 'unsupported') {
      options.onError?.({ kind: 'unsupported', retryable: false, detail: 'HLS_UNSUPPORTED' })
      return
    }

    // 清空挂载点，避免 StrictMode 或切集残留旧 DOM
    options.container.innerHTML = ''
    let initialSeekApplied = false
    let mediaRecoveryAttempts = 0
    let wantAutoPlay = options.autoPlay !== false
    let autoPlayInFlight = false

    const triggerAutoPlay = (targetVideo: HTMLVideoElement | null) => {
      if (!wantAutoPlay || autoPlayInFlight || !targetVideo) return
      if (myGen !== this.generation || this.destroyed) return
      if (!targetVideo.paused) {
        wantAutoPlay = false
        return
      }
      autoPlayInFlight = true
      stopOtherMediaPlayback(targetVideo)
      const playPromise = targetVideo.play()
      if (playPromise && typeof playPromise.then === 'function') {
        playPromise.then(() => {
          autoPlayInFlight = false
          if (myGen !== this.generation || this.destroyed) return
          wantAutoPlay = false
        }).catch(err => {
          autoPlayInFlight = false
          if (myGen !== this.generation || this.destroyed) return
          if (isPlayAbortedError(err)) return
          wantAutoPlay = false
          if (isAutoplayBlockedError(err)) {
            options.onAutoplayBlocked?.()
          }
        })
      } else {
        autoPlayInFlight = false
      }
    }

    const art = new ArtplayerCtor({
      container: options.container,
      url: options.playUrl,
      type: strategy === 'hls-js' ? 'm3u8' : '',
      playsInline: true,
      autoplay: false,
      muted: false,
      pip: false,
      fullscreen: true,
      fullscreenWeb: false,
      setting: false,
      playbackRate: false,
      aspectRatio: false,
      autoSize: false,
      miniProgressBar: true,
      theme: 'var(--accent)',
      customType: {
        m3u8: (videoEl: HTMLVideoElement, url: string) => {
          if (myGen !== this.generation || this.destroyed) return
          if (!HlsCtor) {
            options.onError?.({ kind: 'unsupported', retryable: false, detail: 'HLS_MISSING' })
            return
          }
          if (this.hls) {
            this.hls.destroy()
            this.hls = null
          }
          const hls = new HlsCtor({
            enableWorker: true,
            lowLatencyMode: false,
            backBufferLength: 30,
          })
          this.hls = hls
          hls.loadSource(url)
          hls.attachMedia(videoEl)
          hls.on(HlsCtor.Events.MANIFEST_PARSED, () => {
            if (myGen !== this.generation || this.destroyed) return
            triggerAutoPlay(videoEl)
          })
          let expiryNotified = false
          hls.on(HlsCtor.Events.ERROR, (_event, data) => {
            if (myGen !== this.generation || this.destroyed) return
            const offline = typeof navigator !== 'undefined' && navigator.onLine === false
            const httpStatus = (data as { response?: { code?: number } }).response?.code ?? null
            // 分片或清单明确返回 410/403（地址过期/句柄失效）：不等 hls.js 反复非致命重试，立即触发单次自动续签
            if ((httpStatus === 410 || httpStatus === 403) && !expiryNotified) {
              expiryNotified = true
              options.onError?.(classifyVideoMediaError(null, String(data.type ?? ''), offline, httpStatus))
              return
            }
            if (!data.fatal) return
            if (data.type === HlsCtor.ErrorTypes.MEDIA_ERROR && mediaRecoveryAttempts < 1) {
              mediaRecoveryAttempts++
              hls.recoverMediaError()
              return
            }
            options.onError?.(classifyVideoMediaError(null, String(data.type ?? ''), offline, httpStatus))
          })
        },
      },
    })

    if (this.destroyed || myGen !== this.generation) {
      art.destroy(true)
      return
    }

    this.art = art
    const videoEl = art.video
    this.video = videoEl
    videoEl.playsInline = true
    videoEl.setAttribute('playsinline', '')
    videoEl.setAttribute('webkit-playsinline', '')
    videoEl.preload = 'metadata'
    videoEl.playbackRate = options.playbackRate

    const bind = <K extends keyof HTMLMediaElementEventMap>(
      event: K,
      handler: (ev: HTMLMediaElementEventMap[K]) => void,
    ) => {
      videoEl.addEventListener(event, handler)
      this.cleanupListeners.push(() => videoEl.removeEventListener(event, handler))
    }

    const applyInitialSeekIfNeeded = () => {
      if (initialSeekApplied) return
      const target = options.initialSeekSec ?? 0
      if (target <= 0.25) {
        initialSeekApplied = true
        this.initialSeekPending = false
        return
      }
      if (Number.isFinite(videoEl.duration) && videoEl.duration > 0) {
        initialSeekApplied = true
        const clamped = Math.min(target, Math.max(0, videoEl.duration - 1))
        if (clamped > 0.25 && Math.abs((videoEl.currentTime || 0) - clamped) > 0.05) {
          this.initialSeekPending = true
          this.programmaticSeeksInFlight += 1
          try {
            videoEl.currentTime = clamped
          } catch {
            this.programmaticSeeksInFlight = Math.max(0, this.programmaticSeeksInFlight - 1)
            this.initialSeekPending = false
          }
        } else {
          this.initialSeekPending = false
        }
      }
    }

    bind('loadedmetadata', () => {
      if (myGen !== this.generation || this.destroyed) return
      videoEl.playbackRate = options.playbackRate
      applyInitialSeekIfNeeded()
      const duration = Number.isFinite(videoEl.duration) ? videoEl.duration : 0
      options.onMetadata?.(duration, videoEl.videoWidth || 0, videoEl.videoHeight || 0)
    })

    bind('canplay', () => {
      if (myGen !== this.generation || this.destroyed) return
      applyInitialSeekIfNeeded()
      triggerAutoPlay(videoEl)
    })

    bind('playing', () => {
      if (myGen !== this.generation || this.destroyed) return
      wantAutoPlay = false
      const cur = Number.isFinite(videoEl.currentTime) ? videoEl.currentTime : 0
      const dur = Number.isFinite(videoEl.duration) ? videoEl.duration : 0
      // V6：仅当上一轮已播完且确实已回到片尾之前开始新一轮播放时，才开启新播放周期并允许重新响应 ended；
      // 缓冲恢复或片尾重复触发绝不误重置去重状态。
      if (this.endedEmittedForCycle && !videoEl.ended && (dur <= 0 || cur < Math.max(0, dur - 0.5))) {
        this.endedEmittedForCycle = false
        this.currentCycleId += 1
      }
      stopOtherMediaPlayback(videoEl)
      options.onPlaying?.({
        currentSec: cur,
        durationSec: dur,
        readyState: videoEl.readyState,
        videoWidth: videoEl.videoWidth || 0,
        videoHeight: videoEl.videoHeight || 0,
        initialSeekPending: this.initialSeekPending,
        playbackCycleId: this.currentCycleId,
      })
    })

    bind('pause', () => {
      if (myGen !== this.generation || this.destroyed) return
      if (!videoEl.ended) {
        options.onPaused?.()
      }
    })

    bind('waiting', () => {
      if (myGen !== this.generation || this.destroyed) return
      options.onBuffering?.()
    })

    bind('timeupdate', () => {
      if (myGen !== this.generation || this.destroyed) return
      const cur = Number.isFinite(videoEl.currentTime) ? videoEl.currentTime : 0
      const dur = Number.isFinite(videoEl.duration) ? videoEl.duration : 0
      options.onTimeUpdate?.(cur, dur, {
        readyState: videoEl.readyState,
        videoWidth: videoEl.videoWidth || 0,
        videoHeight: videoEl.videoHeight || 0,
        initialSeekPending: this.initialSeekPending,
        paused: videoEl.paused,
      })
    })

    bind('seeked', () => {
      if (myGen !== this.generation || this.destroyed) return
      const cur = Number.isFinite(videoEl.currentTime) ? videoEl.currentTime : 0
      const dur = Number.isFinite(videoEl.duration) ? videoEl.duration : 0
      const wasInitial = this.initialSeekPending
      const programmatic = this.programmaticSeeksInFlight > 0 || wasInitial
      if (this.programmaticSeeksInFlight > 0) {
        this.programmaticSeeksInFlight -= 1
      }
      if (wasInitial) {
        this.initialSeekPending = false
      }
      options.onSeeked?.(cur, dur, { programmatic, initialSeekCompleted: wasInitial })
    })

    bind('ended', () => {
      if (myGen !== this.generation || this.destroyed || this.endedEmittedForCycle) return
      this.endedEmittedForCycle = true
      options.onEnded?.({ playbackCycleId: this.currentCycleId })
    })

    bind('error', () => {
      if (myGen !== this.generation || this.destroyed) return
      // HLS.js 致命错误由 HLS 回调统一上报，避免重复上报原生空错误
      if (strategy === 'hls-js' && !videoEl.error) return
      const offline = typeof navigator !== 'undefined' && navigator.onLine === false
      options.onError?.(classifyVideoMediaError(videoEl.error?.code, null, offline))
    })

    const onEnterPip = () => {
      if (myGen !== this.generation || this.destroyed) return
      options.onPipChange?.(true)
    }
    const onLeavePip = () => {
      if (myGen !== this.generation || this.destroyed) return
      options.onPipChange?.(false)
    }
    videoEl.addEventListener('enterpictureinpicture', onEnterPip)
    videoEl.addEventListener('leavepictureinpicture', onLeavePip)
    const onSafariPresentation = () => {
      if (myGen !== this.generation || this.destroyed) return
      const mode = (videoEl as HTMLVideoElement & { webkitPresentationMode?: string }).webkitPresentationMode
      options.onPipChange?.(mode === 'picture-in-picture')
    }
    videoEl.addEventListener('webkitpresentationmodechanged', onSafariPresentation)
    this.cleanupListeners.push(() => {
      videoEl.removeEventListener('enterpictureinpicture', onEnterPip)
      videoEl.removeEventListener('leavepictureinpicture', onLeavePip)
      videoEl.removeEventListener('webkitpresentationmodechanged', onSafariPresentation)
    })

    if (strategy !== 'hls-js') {
      triggerAutoPlay(videoEl)
    }
  }

  getVideo(): HTMLVideoElement | null {
    return this.video
  }

  setPlaybackRate(rate: number): void {
    if (this.video) {
      this.video.playbackRate = rate
    }
  }

  async play(): Promise<'playing' | 'blocked' | 'aborted'> {
    const v = this.video
    if (!v) return 'aborted'
    stopOtherMediaPlayback(v)
    try {
      await v.play()
      return 'playing'
    } catch (err) {
      if (isPlayAbortedError(err)) return 'aborted'
      if (isAutoplayBlockedError(err)) return 'blocked'
      return 'aborted'
    }
  }

  pause(): void {
    this.video?.pause()
  }

  togglePlay(): Promise<'playing' | 'blocked' | 'aborted'> | void {
    const v = this.video
    if (!v) return
    if (v.paused || v.ended) {
      return this.play()
    }
    v.pause()
  }

  seekTo(seconds: number, options?: { programmatic?: boolean }): void {
    const v = this.video
    if (!v) return
    const dur = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : Number.POSITIVE_INFINITY
    const clamped = Math.max(0, Math.min(seconds, dur))
    const willMove = Math.abs((Number.isFinite(v.currentTime) ? v.currentTime : 0) - clamped) > 0.01
    if (options?.programmatic && willMove) {
      this.programmaticSeeksInFlight += 1
    }
    try {
      v.currentTime = clamped
    } catch {
      if (options?.programmatic && willMove) {
        this.programmaticSeeksInFlight = Math.max(0, this.programmaticSeeksInFlight - 1)
      }
    }
  }

  /** V6：统一重播入口——推进播放周期并复位 ended 去重标记，归零后启动播放。 */
  async replay(): Promise<{ status: 'playing' | 'blocked' | 'aborted'; playbackCycleId: number }> {
    this.endedEmittedForCycle = false
    this.initialSeekPending = false
    this.currentCycleId += 1
    const cycleId = this.currentCycleId
    this.seekTo(0, { programmatic: true })
    const status = await this.play()
    return { status, playbackCycleId: cycleId }
  }

  getPlaybackCycleId(): number {
    return this.currentCycleId
  }

  seekBy(deltaSeconds: number): void {
    const v = this.video
    if (!v) return
    const current = Number.isFinite(v.currentTime) ? v.currentTime : 0
    this.seekTo(current + deltaSeconds)
  }

  toggleFullscreen(): void {
    if (this.art) {
      this.art.fullscreen = !this.art.fullscreen
      return
    }
    const v = this.video
    if (!v) return
    if (typeof document !== 'undefined' && document.fullscreenElement) {
      void document.exitFullscreen().catch(() => undefined)
    } else if (typeof v.requestFullscreen === 'function') {
      void v.requestFullscreen().catch(() => undefined)
    }
  }

  isFullscreen(): boolean {
    if (typeof document !== 'undefined' && Boolean(document.fullscreenElement)) return true
    return Boolean(this.art?.fullscreen)
  }

  exitFullscreen(): void {
    if (this.art?.fullscreen) {
      this.art.fullscreen = false
    }
    if (typeof document !== 'undefined' && document.fullscreenElement) {
      void document.exitFullscreen().catch(() => undefined)
    }
  }

  isPipSupported(): boolean {
    return detectPipSupport(this.video)
  }

  isInPip(): boolean {
    if (!this.video || typeof document === 'undefined') return false
    if (document.pictureInPictureElement === this.video) return true
    const safariMode = (this.video as HTMLVideoElement & { webkitPresentationMode?: string }).webkitPresentationMode
    return safariMode === 'picture-in-picture'
  }

  async togglePip(): Promise<boolean> {
    const v = this.video
    if (!v || !detectPipSupport(v)) return false
    const safariVideo = v as HTMLVideoElement & {
      webkitSupportsPresentationMode?: (mode: string) => boolean
      webkitPresentationMode?: string
      webkitSetPresentationMode?: (mode: string) => void
    }
    try {
      if (typeof document !== 'undefined' && document.pictureInPictureElement === v) {
        await document.exitPictureInPicture()
        return false
      }
      if (typeof v.requestPictureInPicture === 'function' && document.pictureInPictureEnabled && !v.disablePictureInPicture) {
        await v.requestPictureInPicture()
        return true
      }
      if (typeof safariVideo.webkitSetPresentationMode === 'function' && safariVideo.webkitSupportsPresentationMode?.('picture-in-picture')) {
        const nextMode = safariVideo.webkitPresentationMode === 'picture-in-picture' ? 'inline' : 'picture-in-picture'
        safariVideo.webkitSetPresentationMode(nextMode)
        return nextMode === 'picture-in-picture'
      }
    } catch {
      return this.isInPip()
    }
    return false
  }

  exitPipIfActive(): void {
    const v = this.video
    if (!v) return
    try {
      if (typeof document !== 'undefined' && document.pictureInPictureElement === v) {
        void document.exitPictureInPicture().catch(() => undefined)
      }
      const safariVideo = v as HTMLVideoElement & {
        webkitPresentationMode?: string
        webkitSetPresentationMode?: (mode: string) => void
      }
      if (safariVideo.webkitPresentationMode === 'picture-in-picture' && typeof safariVideo.webkitSetPresentationMode === 'function') {
        safariVideo.webkitSetPresentationMode('inline')
      }
    } catch {
      // ignore
    }
  }

  teardownMedia(): void {
    this.generation++
    this.programmaticSeeksInFlight = 0
    this.initialSeekPending = false
    this.endedEmittedForCycle = false
    for (const off of this.cleanupListeners) {
      try {
        off()
      } catch {
        // ignore
      }
    }
    this.cleanupListeners = []

    if (this.hls) {
      try {
        this.hls.destroy()
      } catch {
        // ignore
      }
      this.hls = null
    }

    if (this.video) {
      try {
        this.video.pause()
        this.video.removeAttribute('src')
        this.video.load()
      } catch {
        // ignore
      }
      this.video = null
    }

    if (this.art) {
      try {
        this.art.destroy(true)
      } catch {
        // ignore
      }
      this.art = null
    }
  }

  destroy(): void {
    this.destroyed = true
    this.exitPipIfActive()
    this.teardownMedia()
  }
}
