import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import '../src/i18n'
import { changeAppLanguage } from '../src/i18n'
import {
  LongPressSpeedController,
  detectPipSupport,
  evaluatePortraitSwipe,
  isHardwareVolumeOnlyDevice,
  isPortraitAspect,
  isSystemEdgeTouch,
  shouldIgnoreStageGestureTarget,
  shouldPrefetchNextEpisode,
} from '../src/videoGestures'
import { VIDEO_RATE_PRESETS } from '../src/videoProgress'
import { VideoPlayerScreen } from '../src/VideoPlayerScreen'

test('第 3 阶段 - 竖屏比例识别、12% 视口阈值、纵向主导与系统边缘/控件排除区', () => {
  assert.equal(isPortraitAspect(360, 640), true)
  assert.equal(isPortraitAspect(640, 360), false)
  assert.equal(isPortraitAspect(500, 500), false)
  assert.equal(isPortraitAspect(0, 640), false)

  // 系统边缘 24px 内（系统返回手势区）不得触发切集
  assert.equal(isSystemEdgeTouch(10, 400, 390, 844), true)
  assert.equal(isSystemEdgeTouch(380, 400, 390, 844), true)
  assert.equal(isSystemEdgeTouch(195, 10, 390, 844), true)
  assert.equal(isSystemEdgeTouch(195, 420, 390, 844), false)

  // 上滑超过视口 12%（844 * 0.12 = 101.28px）且纵向主导 -> 下一集
  assert.equal(
    evaluatePortraitSwipe({ startX: 195, startY: 500, endX: 205, endY: 360, viewportWidth: 390, viewportHeight: 844 }),
    'next',
  )
  // 下滑超过阈值 -> 上一集
  assert.equal(
    evaluatePortraitSwipe({ startX: 195, startY: 300, endX: 185, endY: 460, viewportWidth: 390, viewportHeight: 844 }),
    'prev',
  )
  // 位移不足 12% -> 不触发
  assert.equal(
    evaluatePortraitSwipe({ startX: 195, startY: 500, endX: 195, endY: 420, viewportWidth: 390, viewportHeight: 844 }),
    null,
  )
  // 横向拖动/斜向拖动（例如拖进度条） -> 不触发
  assert.equal(
    evaluatePortraitSwipe({ startX: 100, startY: 500, endX: 240, endY: 350, viewportWidth: 390, viewportHeight: 844 }),
    null,
  )
  // 边缘起步手势 -> 不触发
  assert.equal(
    evaluatePortraitSwipe({ startX: 12, startY: 500, endX: 15, endY: 200, viewportWidth: 390, viewportHeight: 844 }),
    null,
  )
  // 刚结束长按加速 -> 不误触发切集
  assert.equal(
    evaluatePortraitSwipe({
      startX: 195, startY: 500, endX: 195, endY: 300,
      viewportWidth: 390, viewportHeight: 844,
      wasLongPressBoosted: true,
    }),
    null,
  )

  // 排除区域：抽屉、控制栏、时间轴、按钮绝不抢手势
  const mkEl = (matched: boolean) => ({ closest: () => (matched ? {} : null) }) as unknown as EventTarget
  assert.equal(shouldIgnoreStageGestureTarget(mkEl(true)), true)
  assert.equal(shouldIgnoreStageGestureTarget(mkEl(false)), false)
})

test('第 3 阶段 - 长按临时 2x 倍速状态机：按住触发、松手/取消严格恢复原倍速、拖动不误触', async () => {
  const events: Array<{ type: 'start' | 'end'; rate: number }> = []
  const ctrl = new LongPressSpeedController({
    delayMs: 30,
    maxDriftPx: 10,
    boostRate: 2,
    onBoostStart: rate => events.push({ type: 'start', rate }),
    onBoostEnd: rate => events.push({ type: 'end', rate }),
  })

  // 1. 按住不动 >= delayMs -> 触发 2x，松手后精准恢复 1.25x
  ctrl.start(200, 300, 1.25)
  await new Promise(r => setTimeout(r, 55))
  assert.equal(ctrl.isBoosted(), true)
  assert.equal(ctrl.end(), true)
  assert.equal(ctrl.isBoosted(), false)
  assert.deepEqual(events, [
    { type: 'start', rate: 2 },
    { type: 'end', rate: 1.25 },
  ])

  // 2. 尚未触发就移动超过 10px（滑切手势）-> 自动取消长按
  events.length = 0
  ctrl.start(200, 300, 1.5)
  ctrl.move(200, 340)
  await new Promise(r => setTimeout(r, 55))
  assert.equal(ctrl.isBoosted(), false)
  assert.equal(ctrl.end(), false)
  assert.equal(events.length, 0)

  // 3. 触发后被 pointercancel / 切后台 cancel() -> 同样立即恢复原倍速
  ctrl.start(200, 300, 0.75)
  await new Promise(r => setTimeout(r, 55))
  assert.equal(ctrl.isBoosted(), true)
  ctrl.cancel()
  assert.equal(ctrl.isBoosted(), false)
  assert.deepEqual(events, [
    { type: 'start', rate: 2 },
    { type: 'end', rate: 0.75 },
  ])
})

test('第 3 阶段 - 3x 倍速档位、PiP 能力探测自动隐藏、实体音量键探测与受控预解析守卫', async () => {
  assert.ok((VIDEO_RATE_PRESETS as readonly number[]).includes(3), '第 3 阶段倍速预设需包含 3x')

  // 无 document 环境（SSR/不支持浏览器）PiP 探测返回 false -> 自动隐藏按钮
  assert.equal(detectPipSupport(null), false)

  // iPhone / iPad 识别为硬件音量键设备；桌面 Chrome 为 false
  assert.equal(isHardwareVolumeOnlyDevice('Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)', 5), true)
  assert.equal(isHardwareVolumeOnlyDevice('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)', 5), true)
  assert.equal(isHardwareVolumeOnlyDevice('Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/130.0', 0), false)

  // 受控预解析：默认关闭；省流/弱网/隐藏/缓冲均禁预解析；仅正常播放且开启时允许
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: false,
      documentHidden: false,
      saveData: false,
      effectiveType: '4g',
      playerState: 'playing',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    false,
  )
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: true,
      documentHidden: false,
      saveData: true,
      effectiveType: '4g',
      playerState: 'playing',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    false,
  )
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: true,
      documentHidden: false,
      saveData: false,
      effectiveType: '3g',
      playerState: 'playing',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    false,
  )
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: true,
      documentHidden: true,
      saveData: false,
      effectiveType: '4g',
      playerState: 'playing',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    false,
  )
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: true,
      documentHidden: false,
      saveData: false,
      effectiveType: '4g',
      playerState: 'buffering',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    false,
  )
  assert.equal(
    shouldPrefetchNextEpisode({
      userEnabled: true,
      documentHidden: false,
      saveData: false,
      effectiveType: '4g',
      playerState: 'playing',
      hasNextEpisode: true,
      alreadyPrefetched: false,
    }),
    true,
  )

  // SSR 渲染检查：含 3x 选项、aria-live 无障碍播报区、默认隐藏不支持的画中画按钮、含预解析开关
  await changeAppLanguage('zh-CN')
  const html = renderToStaticMarkup(
    React.createElement(VideoPlayerScreen, {
      openBook: {
        details: { sourceId: 's', name: '竖屏测试短剧', author: '作者', tocUrl: 'toc', bookKind: 'video' },
        bookUrl: 'b',
        bookKind: 'video',
        chapters: [{ index: 0, title: '第 1 集', url: 'https://example.invalid/ep1' }],
      },
      startIndex: 0,
      onClose: () => {},
      theme: 'light',
    }),
  )
  assert.ok(html.includes('>3x</option>'), '倍速选择器应包含 3x')
  assert.ok(html.includes('aria-live="polite"'), '必须包含屏幕阅读器 aria-live 播报区')
  assert.ok(!html.includes('退出画中画') && !html.includes('>画中画<'), '不支持 PiP 的环境应自动隐藏画中画按钮')
  assert.ok(html.includes('预解析下集'), '控制栏应包含受控预解析开关（默认关闭）')
})
