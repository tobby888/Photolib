import { Col, Row } from 'antd'
import './photoBrowse.css'

// 复用图墙列宽和真实封面高度。只放首屏附近的静态块，避免 96 个骨架同时动画。
export default function PhotoGridPlaceholder({ library = false }: { library?: boolean }) {
  return <Row gutter={[16, 20]} className={`photo-grid photo-grid-placeholder${library ? ' library-grid' : ''}`}
    role="status" aria-label="正在加载图片">
    {Array.from({ length: 8 }, (_, index) =>
      <Col xs={24} sm={12} lg={8} xxl={6} key={index} aria-hidden>
        <div className="photo-card-placeholder">
          <div className="photo-cover" />
          <div className="photo-placeholder-lines" />
        </div>
      </Col>)}
  </Row>
}
