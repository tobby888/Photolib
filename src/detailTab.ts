/** 只对详情入口新开标签，列表、批量上传和选片等操作页沿用原导航。 */
export function isDetailPath(path: string) {
  return /^\/(projects|photos|favorites)\/\d+(?:\?|$)/.test(path)
}

export const detailLinkProps = {
  target: '_blank',
  rel: 'noopener noreferrer',
  title: '在新标签页打开详情',
}

export const detailTabBlocked = '未能打开详情，请允许本站打开新标签页后重试。'

/** 必须在点击或键盘事件内同步调用。先断开空白页的 opener，再写入它独有的相册上下文。 */
export function openDetailTab(path: string, prepare?: (storage: Storage) => void): boolean {
  const tab = window.open('about:blank', '_blank')
  if (!tab) return false
  tab.opener = null
  if (prepare) {
    try {
      prepare(tab.sessionStorage)
    } catch {
      // 隐私模式或配额不足时仍能按直链打开详情。
    }
  }
  // 空白页里相对的 #/... 不会加载应用。保留部署路径和 hash 之前的查询参数。
  tab.location.replace(new URL('#' + path, window.location.href).href)
  return true
}
