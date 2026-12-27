import { ArrowRightOutlined, CloseCircleFilled, LayoutOutlined, PictureOutlined, PushpinFilled, PushpinOutlined,
  SearchOutlined, SettingOutlined, ThunderboltOutlined } from '@ant-design/icons'
import { App, Button } from 'antd'
import { detailTabBlocked, openDetailTab } from './detailTab'
import { useCallback, useContext, useEffect, useId, useRef, useState, type ChangeEventHandler } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from './auth'
import { hasPermission } from './permissions'
import { matchDestinations, parseSearch, type Destination, type SearchMode } from './searchCatalog'
import { makeShortcut, shortcutId } from './quickAccess'
import { useQuickAccess } from './useQuickAccess'
import { WorkspaceNav } from './workspaceNav'
import { ADMIN_SECTION_ICONS } from './adminIcons'
import { adminSectionOf } from './adminNav'
import { api } from './api'
import { useRefreshOnResume } from './hooks'
import {
  DEFAULT_PHOTO_LIBRARY_FILTERS, photoLibraryRequestParams, suggestedPhotoTags, writePhotoLibraryFilters,
  type PhotoLibraryFilters,
} from './photoLibrarySearch'
import { PreviewPhotoImg } from './PreviewPhoto'
import { refreshPhotoPreviewUrl } from './previewRefresh'
import type { PageData, Photo } from './types'

interface PhotoSearchProps {
  value: string
  setValue: (value: string) => void
  onChange: ChangeEventHandler<HTMLInputElement>
  onSearch: (keyword: string) => void
  onClear: () => void
  onUpload?: () => void
  filters?: PhotoLibraryFilters
  favoritesOnly?: boolean
  autoFocus?: boolean
}

// 用序列化后的筛选条件判定请求是否变化，避免图库其他状态的更新打断正在输入的搜索。
function useSuggestions(query: string) {
  const [result, setResult] = useState<{ query: string; page: PageData<Photo> | null }>()
  const [revision, setRevision] = useState(0)
  useRefreshOnResume(useCallback(() => setRevision(n => n + 1), []))
  useEffect(() => {
    if (!query) return
    const controller = new AbortController()
    const { signal } = controller
    const timer = window.setTimeout(async () => {
      try {
        const page = await api<PageData<Photo>>({ url: '/photos', params: new URLSearchParams(query), signal })
        if (!signal.aborted) setResult({ query, page })
      } catch {
        if (!signal.aborted) setResult(previous => previous?.query === query ? previous : { query, page: null })
      }
    }, 220)
    return () => {
      window.clearTimeout(timer)
      controller.abort()
    }
  }, [query, revision])
  return result?.query === query ? result.page : undefined
}

export default function PhotoSearch({ value, setValue, onChange, onSearch, onClear, onUpload, filters, favoritesOnly, autoFocus }: PhotoSearchProps) {
  const { message } = App.useApp()
  const input = useRef<HTMLInputElement>(null)
  const listId = useId()
  const [focused, setFocused] = useState(false)
  const [composing, setComposing] = useState(false)
  const [active, setActive] = useState(-1)
  const open = focused && !composing
  const scope = favoritesOnly ? '收藏图片' : '图片库'
  const { user } = useAuth()
  const location = useLocation()
  const inAdmin = location.pathname.startsWith('/admin')
  const workspace = useContext(WorkspaceNav).flatMap(group => group.children.map(item => ({ ...item, group: group.label })))
  const { catalog, pins, toggle, settings, run, pageActions } = useQuickAccess()
  const [localActions, setLocalActions] = useState<Destination[]>([])
  const saved = new Set(pins.map(shortcutId))
  const { mode, term: keyword } = parseSearch(value)
  const allowPhotos = !inAdmin && hasPermission(user, 'PHOTO_VIEW')
  const showPhotos = allowPhotos && mode === 'all'
  const placeholder = allowPhotos ? '搜图片、标签、拍摄者或学号' : catalog.commands.length ? '搜索命令或页面' : '搜索页面'
  const search = { ...(filters ?? DEFAULT_PHOTO_LIBRARY_FILTERS), page: 1, keyword }
  const page = useSuggestions(open && showPhotos
    ? photoLibraryRequestParams({ ...search, pageSize: 4 }, { favoritesOnly }).toString() : '')
  const items = page?.items ?? []
  const tags = keyword ? [] : suggestedPhotoTags(items)
  const contextual = localActions.filter(item => !saved.has(shortcutId(makeShortcut('commands', item))))
  const commandMatches = matchDestinations([...contextual, ...catalog.commands], keyword)
  const pageMatches = matchDestinations(catalog.pages, keyword)
  const commands = mode === 'pages' ? [] : commandMatches.slice(0, mode === 'commands' ? undefined : keyword ? 3 : 2)
  const pages = mode === 'commands' ? [] : pageMatches.slice(0, mode === 'pages' ? undefined : keyword ? 4 : 2)
  const destinations = [...commands, ...pages]
  const offset = destinations.length
  const count = offset + (keyword ? items.length : tags.length)
  const selected = active < count ? active : -1
  const highlighted = selected === -1 && !showPhotos && count ? 0 : selected
  const optionId = (index: number) => `${listId}-${index}`

  useEffect(() => {
    const focusSearch = (event: KeyboardEvent) => {
      if (event.key !== '/' || event.altKey || event.ctrlKey || event.metaKey || event.isComposing
        || document.querySelector('[role="dialog"]')
        || (event.target instanceof HTMLElement && event.target.closest('input,textarea,select,[contenteditable]'))) return
      event.preventDefault()
      input.current?.focus()
    }
    window.addEventListener('keydown', focusSearch)
    return () => window.removeEventListener('keydown', focusSearch)
  }, [])

  function setMode(next: SearchMode) {
    const prefix = next === 'commands' ? '> ' : next === 'pages' ? '@ ' : ''
    setValue(prefix + keyword)
    setActive(-1)
    input.current?.focus()
  }

  function submit(index = -1) {
    const destination = destinations[index < 0 && !showPhotos ? 0 : index]
    if (destination) {
      input.current?.blur()
      setValue(filters?.keyword ?? '')
      const same = location.pathname === destination.key
      // 图库刚提交筛选时，路由的并发渲染可能还没跟上。原地开窗不覆盖已提交的查询。
      if (same && destination.dialog === 'upload' && onUpload) return onUpload()
      run(destination)
      return
    }
    if (!showPhotos || (!keyword && index < 0 && !filters)) {
      input.current?.focus()
      return
    }
    input.current?.blur()
    if (keyword && index >= offset) {
      const root = favoritesOnly ? '/favorites' : '/photos'
      const path = `${root}/${items[index - offset].id}?${writePhotoLibraryFilters(search)}`
      if (!openDetailTab(path)) message.warning(detailTabBlocked)
    } else {
      onSearch(index >= offset ? tags[index - offset] : keyword)
    }
  }

  function summary() {
    if (page === undefined) return keyword ? '正在查找…' : '正在加载标签…'
    if (!page) return '提示暂不可用，仍可搜索'
    if (!page.total) return keyword ? '没有匹配的图片，换个词试试' : '当前范围内暂无图片'
    if (!keyword) return tags.length ? '试试这些标签' : null
    return <button type="button" tabIndex={-1} onClick={() => submit()}>
      查看全部 {page.total} 张 <ArrowRightOutlined />
    </button>
  }
  const optionProps = (index: number) => ({
    id: optionId(index), role: 'option', 'aria-selected': highlighted === index,
    onClick: () => submit(index),
  })

  function group(type: 'commands' | 'pages', rows: Destination[], start: number) {
    const label = type === 'commands' ? mode === 'commands' ? '全部命令' : '常用命令' : '页面'
    if (!rows.length) return null
    return <div role="group" aria-label={label} className="search-destinations">
      <div className="search-group-title">{label}</div>
      {rows.map((item, index) => {
        const pin = makeShortcut(type, item)
        const id = shortcutId(pin)
        const pinned = saved.has(id)
        const title = (pinned ? '取消固定' : '固定') + item.label
        return <div key={id} {...optionProps(start + index)}>
          {type === 'commands' ? <ThunderboltOutlined /> : workspace.find(page => page.key === item.key.split('?')[0])?.icon
            ?? ADMIN_SECTION_ICONS[adminSectionOf(item.key.split('?')[0])?.key ?? '-'] ?? <LayoutOutlined />}
          <strong title={item.label}>{item.label}</strong>
          <small>{item.group}</small>
          <button className="search-pin" title={title} aria-label={title} aria-pressed={pinned}
            type="button" tabIndex={-1} onClick={event => {
              event.stopPropagation()
              setActive(-1)
              toggle(pin)
            }}>{pinned ? <PushpinFilled /> : <PushpinOutlined />}</button>
        </div>
      })}
    </div>
  }

  return <div className="library-search" role="search" data-liquid-ignore="">
    <button aria-label={allowPhotos ? `搜索${scope}` : placeholder} type="button" onMouseDown={event => event.preventDefault()}
      onClick={() => open ? submit(selected) : input.current?.focus()}><SearchOutlined /></button>
    <input ref={input} id={filters ? 'photo-filter-search' : undefined} autoFocus={autoFocus}
      type="text" inputMode="search" enterKeyHint="search" autoComplete="off" placeholder={placeholder}
      role="combobox" aria-autocomplete="list" aria-label={allowPhotos ? `在${scope}中搜索图片名称、文件名、描述、标签、拍摄者姓名或学号，或查找命令和页面` : placeholder}
      aria-keyshortcuts="/" aria-expanded={open} aria-controls={open ? listId : undefined}
      aria-activedescendant={open && highlighted >= 0 ? optionId(highlighted) : undefined}
      value={value} onChange={event => { setActive(-1); onChange(event) }}
      onFocus={() => {
        setLocalActions(pageActions(true).filter(action => action.openButton))
        setFocused(true)
      }}
      onBlur={() => { setFocused(false); setActive(-1); setComposing(false) }}
      onCompositionStart={() => setComposing(true)} onCompositionEnd={() => setComposing(false)}
      onKeyDown={event => {
        if (composing || event.nativeEvent.isComposing || event.keyCode === 229) return
        if (event.key === 'Escape') {
          event.preventDefault()
          if (mode !== 'all') setValue(filters?.keyword ?? '')
          event.currentTarget.blur()
        } else if (event.key === 'Enter' && event.shiftKey && highlighted >= 0 && highlighted < offset) {
          event.preventDefault()
          toggle(makeShortcut(highlighted < commands.length ? 'commands' : 'pages', destinations[highlighted]))
          setActive(-1)
        } else if (event.key === 'Enter') {
          event.preventDefault()
          submit(selected)
        } else if (count && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
          event.preventDefault()
          const next = event.key === 'ArrowDown' ? (highlighted + 1) % count : highlighted <= 0 ? count - 1 : highlighted - 1
          setActive(next)
          document.getElementById(optionId(next))?.scrollIntoView({ block: 'nearest' })
        }
      }} />
    {value ? <button type="button" aria-label="清空搜索" className="search-clear"
      onMouseDown={event => event.preventDefault()}
      onClick={() => { setActive(-1); if (mode === 'all') onClear(); else setValue(''); input.current?.focus() }}><CloseCircleFilled /></button>
      : <kbd title="按 / 聚焦搜索框">/</kbd>}
    {open && <div className="search-hints" onMouseDown={event => event.preventDefault()}>
      <div className="search-modes">
        <button type="button" tabIndex={-1} aria-pressed={mode === 'all'} onClick={() => setMode('all')}>全部</button>
        {!!catalog.commands.length && <button type="button" tabIndex={-1} aria-pressed={mode === 'commands'}
          onClick={() => setMode('commands')}><kbd>&gt;</kbd> 命令 <small>{commandMatches.length}</small></button>}
        <button type="button" tabIndex={-1} aria-pressed={mode === 'pages'}
          onClick={() => setMode('pages')}><kbd>@</kbd> 页面 <small>{pageMatches.length}</small></button>
        <button className="search-settings" type="button" tabIndex={-1} aria-label="管理快捷入口"
          onClick={() => { input.current?.blur(); settings('shortcuts') }}><SettingOutlined /></button>
      </div>
      <div role="listbox" id={listId} aria-label="搜索建议" key={value}>
        {group('commands', commands, 0)}
        {group('pages', pages, commands.length)}
        {showPhotos && <div role="group" aria-label={scope}>
          <div className="search-summary" role="status">
            <strong>{scope}</strong>
            {summary()}
          </div>
          {!keyword && <div className="search-fields">图片名称、文件名、标签、拍摄者姓名或学号</div>}
          <div className={keyword ? 'search-matches' : 'search-tags'}>
            {tags.map((tag, index) => <div key={tag} {...optionProps(offset + index)} title={tag}>{tag}</div>)}
            {keyword && items.map((photo, index) => <div key={photo.id} {...optionProps(offset + index)}>
              {photo.thumbnailUrl
                ? <PreviewPhotoImg src={photo.thumbnailUrl} alt="" refresh={() => refreshPhotoPreviewUrl(photo.id)} />
                : <PictureOutlined />}
              <div>
                <strong>{photo.title}</strong>
                <small>{[photo.photographerName,
                  photo.photographerStudentId?.toLowerCase().includes(keyword.toLowerCase()) && photo.photographerStudentId,
                  photo.storedFileName?.toLowerCase().includes(keyword.toLowerCase()) && photo.storedFileName,
                  ...(photo.tags ?? [])].filter(Boolean).join(' · ')}</small>
              </div>
              <ArrowRightOutlined />
            </div>)}
          </div>
        </div>}
        {!showPhotos && !count && <div role="status" className="search-empty">
          没有匹配的{mode === 'commands' ? '命令' : mode === 'pages' ? '页面' : '结果'}，换个词试试
        </div>}
      </div>
      <div className="search-help">
        {!!count && <span><kbd>↑</kbd><kbd>↓</kbd> 选择</span>}
        {(showPhotos || !!count) && <span><kbd>Enter</kbd> {!showPhotos || (selected >= 0 && (selected < offset || keyword)) ? '打开' : '搜索图片'}</span>}
        {highlighted >= 0 && highlighted < offset ? <span><kbd>⇧ ↵</kbd> 固定</span> : <span><kbd>Esc</kbd> 收起</span>}
      </div>
    </div>}
  </div>
}

export function LibrarySearch({ mobile }: { mobile: boolean }) {
  const navigate = useNavigate()
  const [value, setValue] = useState('')
  const [expanded, setExpanded] = useState(false)
  if (mobile && !expanded) return <Button type="text" aria-label="打开搜索"
    icon={<SearchOutlined />} onClick={() => setExpanded(true)} />
  const field = <PhotoSearch autoFocus={mobile} value={value} setValue={setValue} onChange={event => setValue(event.target.value)}
    onClear={() => setValue('')} onSearch={keyword => navigate(`/photos?keyword=${encodeURIComponent(keyword)}`)} />
  if (!mobile) return field
  return <div className="mobile-search" onBlur={event => {
    if (!event.currentTarget.contains(event.relatedTarget)) setExpanded(false)
  }}>
    {field}
    <Button type="text" onClick={() => setExpanded(false)}>取消</Button>
  </div>
}
