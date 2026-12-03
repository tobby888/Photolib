package cn.photolib.common.util;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SpreadsheetColumnsTests {

    @Test
    void countsEastAsianCharactersAsDoubleWidth() {
        assertThat(SpreadsheetColumns.displayWidth("姓名")).isEqualTo(4);
        assertThat(SpreadsheetColumns.displayWidth("拍摄时长（小时）")).isEqualTo(16);
        assertThat(SpreadsheetColumns.displayWidth("abc 123")).isEqualTo(7);
        assertThat(SpreadsheetColumns.displayWidth("短\n更长的一行")).isEqualTo(10);
        assertThat(SpreadsheetColumns.displayWidth("")).isZero();
    }

    @Test
    void widensEachColumnToItsLongestValue() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet();
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("姓名");
            header.createCell(1).setCellValue("拍摄时长（小时）");
            header.createCell(2).setCellValue("x");
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("测试摄影师甲");
            data.createCell(1).setCellValue(12.5);

            SpreadsheetColumns.fitToContent(sheet, 3);

            assertThat(sheet.getColumnWidth(0)).isEqualTo((12 + 2) * 256);
            assertThat(sheet.getColumnWidth(1)).isEqualTo((16 + 2) * 256);
            // 太窄的列保留最小宽度，避免表头被挤成一个字符宽。
            assertThat(sheet.getColumnWidth(2)).isEqualTo(4 * 256);
        }
    }

    @Test
    void capsWidthAtExcelMaximum() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("长".repeat(400));

            SpreadsheetColumns.fitToContent(sheet, 1);

            assertThat(sheet.getColumnWidth(0)).isEqualTo(255 * 256);
        }
    }
}
