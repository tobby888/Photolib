import React from 'react'
import ReactDOM from 'react-dom/client'
import { App as AntApp, ConfigProvider, theme } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import 'dayjs/locale/zh-cn'
import { HashRouter } from 'react-router-dom'
import { AuthProvider } from './auth'
import { BrandingProvider } from './branding'
import App from './App'
import AppErrorBoundary from './AppErrorBoundary'
import { cacheBustedUrl } from './clientCacheReset'
import { hashRouteForDeepLink } from './deepLink'
import { markReloadPending } from './routeErrors'
import './useUploadLeaveGuard'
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
      <ConfigProvider locale={zhCN} button={{ autoInsertSpace: false }} theme={{
        algorithm: theme.defaultAlgorithm,
        // 与 src/theme.css 的调色板保持一致：灰白背景与深绿色强调。
        token: {
          colorPrimary: '#126b56',
          colorInfo: '#126b56',
          colorSuccess: '#16a34a',
          colorWarning: '#b45309',
          colorError: '#dc2626',
          colorLink: '#126b56',
          colorText: '#192622',
          colorTextSecondary: '#687571',
          colorTextTertiary: '#7c8984',
          colorBorder: '#e1e6e4',
          colorBorderSecondary: '#eef1ef',
          colorBgBase: '#ffffff',
          colorBgLayout: '#f7f8f7',
          colorBgContainer: '#ffffff',
          colorBgElevated: '#ffffff',
          borderRadiusSM: 4,
          borderRadius: 8,
          borderRadiusLG: 12,
          motionDurationFast: '0.12s',
          motionDurationMid: '0.15s',
          motionDurationSlow: '0.24s',
          motionEaseOut: 'cubic-bezier(0, 0, .58, 1)',
          motionEaseInOut: 'cubic-bezier(.42, 0, .58, 1)',
          motionEaseOutQuint: 'var(--ease-out)',
          motionEaseInQuint: 'var(--ease-in)',
          motionEaseOutCirc: 'var(--ease-out)',
          controlHeight: 38,
          boxShadowSecondary: '0 22px 54px rgba(16, 24, 40, .16)',
          fontFamily: '"Segoe UI", "PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "Source Han Sans SC", system-ui, sans-serif',
        },
        components: {
          Layout: { bodyBg: '#f7f8f7', siderBg: '#ffffff', headerBg: '#ffffff' },
          Menu: {
            itemBg: 'transparent',
            itemColor: '#384842',
            itemHoverBg: '#eef1ef',
            itemHoverColor: '#192622',
            itemSelectedBg: '#e2f1eb',
            itemSelectedColor: '#126b56',
            itemBorderRadius: 8,
          },
          Card: { headerBg: 'transparent' },
          Button: { primaryShadow: 'none', defaultShadow: 'none' },
          Table: { headerBg: '#f5f7f6', headerColor: '#687571', rowHoverBg: '#f5f7f6' },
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
