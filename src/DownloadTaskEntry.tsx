import { lazy, Suspense, useSyncExternalStore } from 'react'
import { historyFor, memberScope } from './downloadHistory'

const DownloadTasks = lazy(() => import('./DownloadTasks'))

export default function DownloadTaskEntry({ userId }: { userId: string }) {
  const history = historyFor(memberScope(userId))
  const tasks = useSyncExternalStore(history.subscribe, history.list)
  return tasks.length ? <Suspense fallback={null}><DownloadTasks userId={userId} /></Suspense> : null
}
