package cn.photolib.common.util;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;

/**
 * 按单元格内容估算列宽：中日韩文字和全角符号按 2 个字符宽，其余按 1 个，再留 2 个字符的余量。
 *
 * <p>不用 POI 的 {@code autoSizeColumn}：它靠 AWT 字体度量，结果随服务器装了哪些字体而变，
 * 无头或缺字体的环境里会抛异常；GraalVM Native Image 在 macOS 上更是根本没有 AWT。
 * 按字符估算在 JVM 与各平台原生镜像上得到同样的列宽。</p>
 */
public final class SpreadsheetColumns {
    /** Excel 单列宽度上限是 255 个字符。 */
    private static final int MAX_CHARACTERS = 255;
    private static final int PADDING_CHARACTERS = 2;
    private static final int MIN_CHARACTERS = 4;

    private SpreadsheetColumns() {
    }

    /** 把前 {@code columns} 列的宽度设成能放下该列最长的内容。 */
    public static void fitToContent(Sheet sheet, int columns) {
        DataFormatter formatter = new DataFormatter();
        int[] widths = new int[columns];
        for (Row row : sheet) {
            for (int column = 0; column < columns; column++) {
                Cell cell = row.getCell(column);
                if (cell == null) continue;
                widths[column] = Math.max(widths[column], displayWidth(formatter.formatCellValue(cell)));
            }
        }
        for (int column = 0; column < columns; column++) {
            int characters = Math.min(MAX_CHARACTERS,
                    Math.max(MIN_CHARACTERS, widths[column] + PADDING_CHARACTERS));
            sheet.setColumnWidth(column, characters * 256);
        }
    }

    /** 多行文本取最长的一行。 */
    static int displayWidth(String text) {
        int widest = 0;
        int current = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (codePoint == '\n') {
                widest = Math.max(widest, current);
                current = 0;
                continue;
            }
            current += isWide(codePoint) ? 2 : 1;
        }
        return Math.max(widest, current);
    }

    /** 东亚宽字符：谚文字母、中日韩部首到彝文、谚文音节、兼容汉字、竖排与全角形式、扩展汉字。 */
    private static boolean isWide(int codePoint) {
        return (codePoint >= 0x1100 && codePoint <= 0x115F)
                || (codePoint >= 0x2E80 && codePoint <= 0xA4CF)
                || (codePoint >= 0xAC00 && codePoint <= 0xD7A3)
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)
                || (codePoint >= 0xFE30 && codePoint <= 0xFE4F)
                || (codePoint >= 0xFF00 && codePoint <= 0xFF60)
                || (codePoint >= 0xFFE0 && codePoint <= 0xFFE6)
                || (codePoint >= 0x20000 && codePoint <= 0x3FFFD);
    }
}
