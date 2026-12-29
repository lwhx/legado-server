import React, { useMemo, useState } from 'react'
import type { LocalLibraryCategoryNode } from './localLibraryApi'

export type FolderTreeNode = {
  path: string
  name: string
  parentPath: string | null
  bookCount: number
  children: FolderTreeNode[]
}

/**
 * 将后端返回的扁平目录路径节点列表组装成多层树结构，支持任意层级嵌套目录。
 */
export function buildFolderTree(nodes: LocalLibraryCategoryNode[]): FolderTreeNode[] {
  const byPath = new Map<string, FolderTreeNode>()

  const ensureNode = (rawPath: string, count: number | null): FolderTreeNode => {
    const cleanPath = rawPath.replace(/\\/g, '/').replace(/^\/+|\/+$/g, '')
    const existing = byPath.get(cleanPath)
    if (existing) {
      if (count !== null && count > existing.bookCount) {
        existing.bookCount = count
      }
      return existing
    }
    const idx = cleanPath.lastIndexOf('/')
    const parentPath = idx >= 0 ? cleanPath.slice(0, idx) : null
    const name = idx >= 0 ? cleanPath.slice(idx + 1) : cleanPath
    const created: FolderTreeNode = {
      path: cleanPath,
      name,
      parentPath,
      bookCount: count ?? 0,
      children: [],
    }
    byPath.set(cleanPath, created)
    if (parentPath) {
      const parent = ensureNode(parentPath, null)
      if (!parent.children.some(c => c.path === created.path)) {
        parent.children.push(created)
      }
    }
    return created
  }

  for (const node of nodes) {
    const p = node.path.replace(/\\/g, '/').replace(/^\/+|\/+$/g, '')
    if (!p) continue
    ensureNode(p, node.bookCount)
  }

  const sortRecursive = (list: FolderTreeNode[]) => {
    list.sort((a, b) => a.name.localeCompare(b.name, 'zh-Hans-CN'))
    for (const item of list) {
      sortRecursive(item.children)
    }
  }

  const roots = Array.from(byPath.values()).filter(n => !n.parentPath)
  sortRecursive(roots)
  return roots
}

export type LocalLibraryFolderTreeProps = {
  nodes: LocalLibraryCategoryNode[]
  selectedFolder: string
  totalBooks: number
  onSelectFolder: (folderPath: string) => void
}

export function LocalLibraryFolderTree({
  nodes,
  selectedFolder,
  totalBooks,
  onSelectFolder,
}: LocalLibraryFolderTreeProps) {
  const tree = useMemo(() => buildFolderTree(nodes), [nodes])
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set())

  const allExpandablePaths = useMemo(() => {
    const paths: string[] = []
    const walk = (list: FolderTreeNode[]) => {
      for (const n of list) {
        if (n.children.length > 0) {
          paths.push(n.path)
          walk(n.children)
        }
      }
    }
    walk(tree)
    return paths
  }, [tree])

  const toggleExpand = (path: string) => {
    setExpanded(prev => {
      const next = new Set(prev)
      if (next.has(path)) next.delete(path)
      else next.add(path)
      return next
    })
  }

  const renderNode = (node: FolderTreeNode, depth: number): React.ReactNode => {
    const hasChildren = node.children.length > 0 && depth < 128
    const isExpanded = expanded.has(node.path)
    const isSelected = selectedFolder === node.path

    return (
      <li key={node.path} className="folder-tree-item">
        <div
          className={`folder-tree-row ${isSelected ? 'selected' : ''}`}
          style={{ paddingLeft: `${8 + depth * 16}px` }}
        >
          {hasChildren ? (
            <button
              type="button"
              className="folder-tree-toggle"
              aria-label={isExpanded ? `折叠 ${node.name}` : `展开 ${node.name}`}
              aria-expanded={isExpanded}
              onClick={() => toggleExpand(node.path)}
            >
              {isExpanded ? '▾' : '▸'}
            </button>
          ) : (
            <span className="folder-tree-spacer" aria-hidden="true" />
          )}
          <button
            type="button"
            className="folder-tree-label"
            title={node.path}
            onClick={() => onSelectFolder(node.path)}
          >
            <span className="folder-tree-name">{node.name}</span>
            <span className="folder-tree-count">{node.bookCount}</span>
          </button>
        </div>
        {hasChildren && isExpanded && (
          <ul className="folder-tree-children">
            {node.children.map(child => renderNode(child, depth + 1))}
          </ul>
        )}
      </li>
    )
  }

  return (
    <aside className="local-lib-folder-tree" aria-label="文件夹树形导航">
      <div className="folder-tree-header">
        <strong>文件夹目录</strong>
        {allExpandablePaths.length > 0 && (
          <div className="folder-tree-header-actions">
            <button
              type="button"
              className="btn-ghost-xs"
              title={allExpandablePaths.length > 1000 ? '为避免大目录卡顿，最多展开 1000 个目录节点' : undefined}
              onClick={() => setExpanded(new Set(allExpandablePaths.slice(0, 1000)))}
            >
              {allExpandablePaths.length > 1000 ? '展开前 1000 个' : '展开'}
            </button>
            <button
              type="button"
              className="btn-ghost-xs"
              onClick={() => setExpanded(new Set())}
            >
              折叠
            </button>
          </div>
        )}
      </div>

      <ul className="folder-tree-root">
        <li className="folder-tree-item">
          <div className={`folder-tree-row ${selectedFolder === '' ? 'selected' : ''}`} style={{ paddingLeft: '8px' }}>
            <span className="folder-tree-spacer" aria-hidden="true" />
            <button
              type="button"
              className="folder-tree-label"
              onClick={() => onSelectFolder('')}
            >
              <span className="folder-tree-name">全部目录</span>
              <span className="folder-tree-count">{totalBooks}</span>
            </button>
          </div>
        </li>
        {tree.map(node => renderNode(node, 0))}
      </ul>
      {tree.length === 0 && (
        <div className="folder-tree-empty">暂无多级子目录</div>
      )}
    </aside>
  )
}
