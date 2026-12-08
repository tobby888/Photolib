import React from 'react'
import ReactDOM from 'react-dom/client'
import { App as AntApp, ConfigProvider, theme } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import { HashRouter } from 'react-router-dom'
import { AuthProvider } from './auth'
import { BrandingProvider } from './branding'
import App from './App'
import AppErrorBoundary from './AppErrorBoundary'
import { cacheBustedUrl } from './clientCacheReset'
import { hashRouteForDeepLink } from './deepLink'
import { markReloadPending } from './routeErrors'
import './styles.css'
// 主题层在 styles.css 之后引入：它重新定义旧主题变量并覆盖写死的青蓝数值。
import './theme.css'

// 路径式深链（后端 forward 到 index.html 的那批）在 HashRouter 挂载之前搬进 hash，
// 否则访问者会停在 "/"。用 replaceState 而不是跳转：地址栏就地改好，不多一次整页加载，
// 也不在历史里留下"回退就回到打不开的那个地址"的一条记录。
const deepLinkRoute = hashRouteForDeepLink(window.location)
if (deepLinkRoute) window.history.replaceState(null, '', deepLinkRoute)

const PRELOAD_RELOAD_KEY = 'photolib_preload_reload'
window.addEventListener('vite:preloadError', (event) => {
  const lastReload = Number(sessionStorage.getItem(PRELOAD_RELOAD_KEY) || 0)
  if (Date.now() - lastReload < 30_000) return

  event.preventDefault()
  markReloadPending()
  sessionStorage.setItem(PRELOAD_RELOAD_KEY, Date.now().toString())
  window.location.replace(cacheBustedUrl(window.location.href))
})

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <AppErrorBoundary>
      <ConfigProvider locale={zhCN} theme={{
        algorithm: theme.defaultAlgorithm,
        // 与 src/theme.css 的调色板保持一致：中性冷灰 + 单一靛蓝强调。
        token: {
          colorPrimary: '#4f46e5',
          colorInfo: '#4f46e5',
          colorSuccess: '#16a34a',
          colorWarning: '#b45309',
          colorError: '#dc2626',
          colorLink: '#4f46e5',
          colorText: '#111827',
          colorTextSecondary: '#6b7280',
          colorTextTertiary: '#9ca3af',
          colorBorder: '#e5e7eb',
          colorBorderSecondary: '#f3f4f6',
          colorBgBase: '#ffffff',
          colorBgLayout: '#f5f6f8',
          colorBgContainer: '#ffffff',
          colorBgElevated: '#ffffff',
          borderRadius: 10,
          controlHeight: 38,
          boxShadowSecondary: '0 22px 54px rgba(16, 24, 40, .16)',
          fontFamily: '"PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "Source Han Sans SC", system-ui, sans-serif',
        },
        components: {
          Layout: { bodyBg: '#f5f6f8', siderBg: '#ffffff', headerBg: '#ffffff' },
          Menu: {
            itemBg: 'transparent',
            itemColor: '#374151',
            itemHoverBg: '#f3f4f6',
            itemHoverColor: '#111827',
            itemSelectedBg: '#eef2ff',
            itemSelectedColor: '#4f46e5',
            itemBorderRadius: 8,
          },
          Card: { headerBg: 'transparent' },
          Button: { primaryShadow: 'none', defaultShadow: 'none' },
          Table: { headerBg: '#f9fafb', headerColor: '#6b7280', rowHoverBg: '#f9fafb' },
        },
      }}>
        <AntApp>
          <HashRouter>
            <BrandingProvider><AuthProvider><App /></AuthProvider></BrandingProvider>
          </HashRouter>
        </AntApp>
      </ConfigProvider>
    </AppErrorBoundary>
  </React.StrictMode>,
)
