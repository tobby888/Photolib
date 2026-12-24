import assert from 'node:assert/strict'
import { test } from 'node:test'
import { buttonCommands, quickButton, registerMenu } from '../src/quickButton.ts'

test('图片加载完成后，同一菜单可以重新登记快捷指令，关闭页面即注销', () => {
  const trigger = { ariaLabel: '更多图片操作' } as HTMLButtonElement
  let opened = 0
  const action = { label: '添加到项目', quick: true, onClick: () => { opened++ } }
  const loading = registerMenu(trigger, [{ ...action, disabled: true }], assert.fail)
  assert.deepEqual(buttonCommands(trigger), [])
  loading()
  const ready = registerMenu(trigger, [action], assert.fail)
  const [command] = buttonCommands(trigger, true)
  assert.equal(command.label, action.label)
  command.open!()
  assert.equal(opened, 1)
  ready()
  assert.deepEqual(buttonCommands(trigger, true), [])
})

test('修改状态和危险操作只能定位，即使误标为快捷打开也不能直接删除', () => {
  const trigger = {} as HTMLButtonElement
  const revealed: string[] = []
  const dispose = registerMenu(trigger, [
    { label: '标记为已完成', onClick: assert.fail },
    { label: '删除图片', quick: true, danger: true, onClick: assert.fail },
    { label: '编辑信息', quick: true, disabled: true, onClick: assert.fail },
  ], label => revealed.push(label))
  assert.deepEqual(buttonCommands(trigger, true), [])
  for (const command of buttonCommands(trigger)) {
    assert.equal(command.open, undefined)
    command.reveal!()
  }
  assert.deepEqual(revealed, ['标记为已完成', '删除图片'])
  dispose()
})

test('图标按钮继续按无障碍名称定位，单独注册的按钮可直接打开', () => {
  const button = { ariaLabel: '返回收藏图片', innerText: '' } as HTMLButtonElement
  assert.equal(buttonCommands(button)[0].label, '返回收藏图片')
  assert.equal(buttonCommands(button)[0].open, undefined)
  const action = () => {}
  const dispose = quickButton(action).ref(button)
  assert.equal(buttonCommands(button, true)[0].open, action)
  dispose!()
  assert.deepEqual(buttonCommands(button, true), [])
})
