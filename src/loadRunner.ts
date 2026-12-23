/** 一个视图只接收最后一次前台请求的结果。静默刷新可以搭在已有请求上，
 * 但不能抢走它的完成权，否则 loading 会一直为 true。 */
export function createLoadRunner<T>(load: () => Promise<T>, update: {
  data: (value: T) => void
  loading: (busy: boolean) => void
  error: (message: string) => void
}) {
  let active: { done?: Promise<void> } | undefined
  function run(quiet: boolean) {
    if (quiet && active?.done) return active.done
    const request: NonNullable<typeof active> = {}
    active = request
    if (!quiet) {
      update.loading(true)
      update.error('')
    }
    request.done = (async () => {
      try {
        const value = await load()
        if (active !== request) return
        update.data(value)
        update.error('')
      } catch (reason) {
        if (active === request && !quiet) {
          update.error(reason instanceof Error && reason.message ? reason.message : '暂时无法加载，请重试')
        }
      } finally {
        if (active === request) {
          active = undefined
          if (!quiet) update.loading(false)
        }
      }
    })()
    return request.done
  }
  return {
    reload: () => run(false),
    refresh: () => run(true),
    invalidate: () => { active = undefined },
  }
}
