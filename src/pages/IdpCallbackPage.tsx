import { Button } from 'antd'
import { useEffect, useRef, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api, type LoginResult } from '../api'
import { useAuth } from '../auth'
import { afterLoginRoute } from '../loginRedirect'
import AuthShell from '../idp/AuthShell'
import LoadingMark from '../idp/LoadingMark'

export default function IdpCallbackPage() {
  const { updateSession } = useAuth()
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const code = params.get('code') ?? ''
  const state = params.get('state') ?? ''
  const [error, setError] = useState('')
  const exchanged = useRef(false)

  useEffect(() => {
    if (exchanged.current) return
    exchanged.current = true
    if (!code || !state) {
      setError('单点登录回调参数不完整，请重新发起登录。')
      return
    }
    void api<LoginResult>({
      method: 'POST',
      url: '/auth/idp/exchange',
      data: {
        code,
        state,
        redirectUri: `${window.location.origin}/auth/callback`,
      },
    }).then((result) => {
      updateSession(result)
      navigate(afterLoginRoute(result.user, null), { replace: true })
    }).catch((err: unknown) => {
      setError(err instanceof Error ? err.message : '统一认证登录失败，请重试')
    })
  }, [code, navigate, state, updateSession])

  return <AuthShell>
    {error ? <div className="idp-controls">
      <h1>统一认证登录未完成</h1>
      <p className="idp-error" role="alert">{error}</p>
      <Button block size="large" type="primary" onClick={() => navigate('/login', { replace: true })}>
        返回登录页
      </Button>
    </div> : <div className="idp-controls" role="status">
      <h1>正在验证身份</h1>
      <p className="idp-progress"><LoadingMark />正在同步账号信息…</p>
    </div>}
  </AuthShell>
}
