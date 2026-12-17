package cn.photolib.photo;

/**
 * 相机记录的区域。坐标原点在已旋正画面的左上角，x、y 表示中心，宽高均为画幅比例。
 * 部分机型只给出一个点，此时两条边都为 0。不能由选中位置推断相机已经合焦。
 */
public record FocusArea(Kind kind, double x, double y, double width, double height) {
    public enum Kind { IN_FOCUS, SELECTED, POSITION }

    FocusArea oriented(int orientation) {
        return switch (orientation) {
            case 2 -> new FocusArea(kind, 1 - x, y, width, height);
            case 3 -> new FocusArea(kind, 1 - x, 1 - y, width, height);
            case 4 -> new FocusArea(kind, x, 1 - y, width, height);
            case 5 -> new FocusArea(kind, y, x, height, width);
            case 6 -> new FocusArea(kind, 1 - y, x, height, width);
            case 7 -> new FocusArea(kind, 1 - y, 1 - x, height, width);
            case 8 -> new FocusArea(kind, y, 1 - x, height, width);
            default -> this;
        };
    }

    /** 编辑器先顺时针旋转，再在旋转后的坐标系里裁切。中心已被裁掉的点不再显示。 */
    FocusArea cropped(int rotation, double left, double top, double w, double h) {
        FocusArea area = oriented(switch (rotation) {
            case 90 -> 6;
            case 180 -> 3;
            case 270 -> 8;
            default -> 1;
        });
        double cx = (area.x - left) / w, cy = (area.y - top) / h;
        if (!(cx >= 0 && cx <= 1 && cy >= 0 && cy <= 1)) return null;
        // 保持相机记录的中心不偏移。贴近裁切边缘的框由显示层在画幅边界裁掉。
        return new FocusArea(kind, cx, cy, Math.min(1, area.width / w), Math.min(1, area.height / h));
    }
}
