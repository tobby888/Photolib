import { useRef, useState } from 'react'
import { Alert, Form, Input, Modal } from 'antd'
import './rowActions.css'

export interface ReasonPrompt {
  title: string
  label: string
  placeholder: string
  okText: string
  danger?: boolean
  onSubmit: (reason: string) => Promise<void>
}

/** 父级在关闭时卸载，下一条记录从空表单开始。请求失败留在原处，便于修改或重试。 */
export default function ReasonDialog({ prompt, onClose }: { prompt: ReasonPrompt; onClose: () => void }) {
  const [form] = Form.useForm<{ reason: string }>()
  const submitting = useRef(false)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const submit = async ({ reason }: { reason: string }) => {
    if (submitting.current) return
    submitting.current = true
    setSaving(true)
    setError('')
    try {
      await prompt.onSubmit(reason.trim())
      onClose()
    } catch (failure) {
      setError((failure as Error).message || '提交失败，请重试')
      submitting.current = false
      setSaving(false)
    }
  }
  return <Modal open title={prompt.title} okText={prompt.okText} cancelText="取消"
    okButtonProps={{ className: 'row-action-plain', danger: prompt.danger, disabled: saving, loading: saving && { delay: 300 } }}
    cancelButtonProps={{ disabled: saving }} closable={!saving}
    onCancel={() => { if (!submitting.current) onClose() }} onOk={() => form.submit()}>
    <Form layout="vertical" form={form} onFinish={submit} scrollToFirstError={{ focus: true }}>
      <Form.Item name="reason" label={prompt.label}
        rules={[{ required: true, whitespace: true, message: '请填写' + prompt.label }]}>
        <Input.TextArea autoFocus rows={4} maxLength={500} showCount readOnly={saving}
          placeholder={prompt.placeholder} />
      </Form.Item>
      {error && <Alert type="error" showIcon title={error} />}
    </Form>
  </Modal>
}
