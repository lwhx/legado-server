/**
 * 本地导入书的**唯一判定点**（前端侧）。
 *
 * 判据与服务端 `BookKind.isLocalRef` / `ShelfKind.isLocalBook` 的三条身份判据逐字对齐：
 * `sourceId === 'loc_book'`（本服务自己导入时写的虚拟书源）或 `bookUrl` 以 `local://` 开头。
 *
 * ## 为什么需要它（issue #66 用户要求）
 * 「**本地书根本不要有清除缓存的按钮**」「缓存按钮也不该有」。
 * 本地书的正文是用户上传的原文件解析后落库的，**线上没有"下次阅读会重新下载"这一步**
 * （删了只能靠服务端「重新解析本地文件」从留存的原文件重建）。所以凡是"缓存 / 清除缓存"
 * 的动作，对本地书一律**不渲染**（不是禁用），这才是用户要的语义。
 *
 * 它被三处共用，因此独立成纯模块（可测、不依赖 React）：
 * ① `main.tsx` 的书籍管理弹窗 / 角标接线；② `shelfModalStack.ts` 拒绝把本地书送进清缓存范围弹窗；
 * ③ `ReaderScreen.tsx` 的目录抽屉缓存区隐藏。
 */
export function isLocalBook(item: { sourceId: string; bookUrl: string }): boolean {
  return item.sourceId === 'loc_book' || item.bookUrl.startsWith('local://')
}

/** 判定是否为独立本地书库书籍（`local://lib/<id>`），与旧版上传本地书（`local://<id>`）区分。 */
export function isLocalLibraryBook(item: { sourceId?: string; bookUrl: string }): boolean {
  return item.bookUrl.startsWith('local://lib/')
}

/** 从 `local://lib/<id>` 提取独立本地书库书籍 ID。 */
export function extractLocalLibraryBookId(bookUrl: string): string | null {
  if (!bookUrl.startsWith('local://lib/')) return null
  const id = bookUrl.slice('local://lib/'.length).split('/')[0]
  return id ? id : null
}

/**
 * 统一生成书架移出确认提示文案：
 * - 单本本地书库书：明确说明仅解除书架关联，保留进度/收藏/封面/原文件；
 * - 批量纯本地书库书：同上；
 * - 批量混选网络/旧上传书与本地书库书：分别说明两类书籍的行为，避免误导。
 */
export function describeShelfRemovePrompt(
  items: Array<{ sourceId?: string; bookUrl: string; name?: string }>,
  t: (key: string, defaultValue: string, options?: Record<string, unknown>) => string,
): string {
  if (items.length === 1) {
    const item = items[0]
    const name = item.name ?? ''
    if (isLocalLibraryBook(item)) {
      return t(
        'shelf.removeLocalLibraryConfirm',
        '将《{{name}}》移出书架仅解除书架关联，会保留本地书库记录、阅读进度、收藏、封面与原文件，确定继续吗？',
        { name },
      )
    }
    return t(
      'shelf.removeFromShelfConfirmDetailed',
      '移出“{{name}}”将清除书架、阅读进度和缓存封面，确定继续吗？',
      { name },
    )
  }
  const libCount = items.filter(isLocalLibraryBook).length
  const otherCount = items.length - libCount
  if (libCount > 0 && otherCount === 0) {
    return t(
      'shelf.batchDeleteLocalLibraryOnlyConfirm',
      '确定将选中的 {{count}} 本本地书库书籍移出书架吗？仅解除书架关联，保留本地书库记录、阅读进度、收藏、封面与原文件。',
      { count: libCount },
    )
  }
  if (libCount > 0 && otherCount > 0) {
    return t(
      'shelf.batchDeleteMixedConfirm',
      '选中包含 {{otherCount}} 本书架/网络书籍和 {{libCount}} 本本地书库书籍：书架/网络书籍将清除阅读进度与离线缓存；本地书库书籍仅解除书架关联，保留书库记录、阅读进度、收藏、封面与原文件。确定继续吗？',
      { otherCount, libCount },
    )
  }
  return t(
    'shelf.batchDeleteConfirm',
    '确定将选中的 {{count}} 本书籍移出书架吗？将清除阅读进度与离线缓存。',
    { count: items.length },
  )
}

