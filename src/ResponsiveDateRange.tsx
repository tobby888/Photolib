import { Button, DatePicker, Dropdown, Grid } from 'antd'
import { DownOutlined } from '@ant-design/icons'
import type { Dayjs } from 'dayjs'
import type { CSSProperties } from 'react'
import './responsiveDateRange.css'

type DateRange = [Dayjs | null, Dayjs | null]

interface ResponsiveDateRangeProps {
  value: DateRange
  onChange: (range: DateRange | null) => void
  placeholder?: [string, string]
  allowEmpty?: [boolean, boolean]
  allowClear?: boolean
  maxDate?: Dayjs
  presets?: { label: string; value: [Dayjs, Dayjs] }[]
  style?: CSSProperties
}

/** 小屏分开选两端，避免双月面板溢出。完整区间（如导出）始终保持两个有效值。 */
export default function ResponsiveDateRange(props: ResponsiveDateRangeProps) {
  const { value: [from, to], onChange, placeholder = ['开始日期', '结束日期'],
    allowClear = true, allowEmpty, maxDate, presets } = props
  if (Grid.useBreakpoint().md) {
    return <DatePicker.RangePicker {...props} onChange={range =>
      onChange(range ? [range[0] ?? null, range[1] ?? null] : null)} />
  }

  const endLimit = maxDate && to?.isAfter(maxDate, 'day') ? maxDate : to ?? maxDate
  const field = (index: 0 | 1) => <DatePicker
    inputReadOnly
    aria-label={placeholder[index]}
    placeholder={placeholder[index]}
    classNames={{ popup: { root: 'compact-date-popup' } }}
    value={props.value[index]}
    allowClear={allowClear && !!allowEmpty?.[index]}
    minDate={index === 1 ? from ?? undefined : undefined}
    maxDate={index === 0 ? endLimit : maxDate}
    onChange={date => {
      const next: DateRange = index === 0 ? [date, to] : [from, date]
      onChange(next[0] || next[1] ? next : null)
    }}
  />

  return <div className="compact-date-range" role="group" aria-label="日期范围">
    {field(0)}
    {field(1)}
    {!!presets?.length && <Dropdown trigger={['click']} menu={{
      items: presets.map(({ label, value }, index) => ({ key: index, label, onClick: () => onChange(value) })),
    }}>
      <Button type="text" aria-label="快捷日期范围" icon={<DownOutlined />} />
    </Dropdown>}
  </div>
}
