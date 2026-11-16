package cn.cordys.crm.aiagent.service;

import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiAgentTabularImportServiceTest {
    @TempDir Path root;
    private AiAgentDatasourceConnections connections;
    private AiAgentTabularImportService imports;

    @BeforeEach void setup() {
        connections = new AiAgentDatasourceConnections(root.toString());
        imports = new AiAgentTabularImportService(connections);
    }

    private AiAgentTabularImportService.Imported upload(String filename, byte[] bytes) {
        return imports.importFile(UUID.randomUUID().toString().replace("-", ""), "Import",
                new MockMultipartFile("file", filename, "application/octet-stream", bytes), "UTF-8");
    }

    private static byte[] bytes(Workbook workbook) throws Exception {
        try (workbook; var output = new ByteArrayOutputStream()) {
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private void assertCountAndSum(Connection db, String table, String column, int rows, long sum) throws Exception {
        try (var sql = db.createStatement(); var result = sql.executeQuery("SELECT COUNT(*), SUM(\"" + column + "\") FROM \"" + table + "\"")) {
            result.next();
            assertThat(result.getLong(1)).isEqualTo(rows);
            assertThat(result.getBigDecimal(2).longValueExact()).isEqualTo(sum);
        }
    }

    @Test void importsAllFiveExcelSheetsAboveOldTotalCellLimitWithoutDuplicatingBatches() throws Exception {
        var workbook = new SXSSFWorkbook(100);
        for (int s = 0; s < 5; s++) {
            var sheet = workbook.createSheet("月份" + (s + 1));
            var header = sheet.createRow(0);
            for (int c = 0; c < 10; c++) header.createCell(c).setCellValue("value_" + c);
            for (int r = 1; r <= 5001; r++) {
                var row = sheet.createRow(r);
                for (int c = 0; c < 10; c++) row.createCell(c).setCellValue(r);
            }
        }
        var imported = upload("2026.xlsx", bytes(workbook)); // 250,050 data cells, across the five sheets in the screenshot.
        assertThat(imported.tables()).hasSize(5);
        try (var db = connections.open(imported.config())) {
            for (int s = 0; s < 5; s++) {
                assertThat(imported.tables().get(s).getComment()).isEqualTo("月份" + (s + 1));
                assertCountAndSum(db, "table_" + (s + 1), "value_0", 5001, 5001L * 5002 / 2);
            }
            try (var statement = db.createStatement()) {
                assertThatThrownBy(() -> statement.execute("DELETE FROM \"table_1\""))
                        .isInstanceOf(java.sql.SQLException.class);
            }
        }
        try (var files = Files.list(root)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).noneMatch(n -> n.startsWith("import-"));
        }
    }

    @Test void csvAboveOldCellLimitIncludesLastPartialBatchAndInfersLateMixedType() throws Exception {
        var csv = new StringBuilder("amount,mixed\n");
        for (int r = 1; r <= 100001; r++) csv.append(r).append(',').append(r == 100001 ? "最后一行" : r).append('\n');
        var imported = upload("large.csv", csv.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(imported.tables().getFirst().getColumns().get(1).getType()).isEqualTo("VARCHAR(8000)");
        try (var db = connections.open(imported.config())) {
            assertCountAndSum(db, "table_1", "amount", 100001, 100001L * 100002 / 2);
            try (var statement = db.createStatement(); var row = statement.executeQuery("SELECT \"mixed\" FROM \"table_1\" WHERE \"amount\"=100001")) {
                row.next(); assertThat(row.getString(1)).isEqualTo("最后一行");
            }
        }
    }

    @Test void acceptsCsvBetweenTwentyAndFiftyMegabytes() throws Exception {
        String note = "x".repeat(7900);
        byte[] data = ("amount,notes\n" + ("1," + note + "\n").repeat(2700)).getBytes(StandardCharsets.UTF_8);
        assertThat(data.length).isGreaterThan(20 * 1024 * 1024).isLessThan(50 * 1024 * 1024);
        var imported = upload("large.csv", data);
        try (var db = connections.open(imported.config())) {
            assertCountAndSum(db, "table_1", "amount", 2700, 2700);
        }
    }

    @Test void sparseFormattedRowsDoNotCreateDataOrTriggerOldCellLimit() throws Exception {
        var workbook = new XSSFWorkbook();
        var sheet = workbook.createSheet("Sparse");
        sheet.createRow(0).createCell(0).setCellValue("amount");
        sheet.createRow(1).createCell(0).setCellValue(7);
        var style = workbook.createCellStyle(); style.setDataFormat((short) 1);
        sheet.createRow(1_048_575).createCell(0).setCellStyle(style);
        var imported = upload("sparse.xlsx", bytes(workbook));
        try (var db = connections.open(imported.config())) {
            assertCountAndSum(db, "table_1", "amount", 1, 7);
        }
    }

    @Test void xlsxRetainsCachedFormulasDatesLeadingZeroIdsAndMissingCells() throws Exception {
        var workbook = new XSSFWorkbook();
        workbook.getCTWorkbook().getWorkbookPr().setDate1904(true);
        var sheet = workbook.createSheet("Types");
        var header = sheet.createRow(0);
        String[] headers = {"formula", "day", "flag", "code", "mixed", "optional"};
        for (int c = 0; c < headers.length; c++) header.createCell(c).setCellValue(headers[c]);
        var first = sheet.createRow(1);
        first.createCell(0).setCellFormula("25/2");
        var dateStyle = workbook.createCellStyle(); dateStyle.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
        first.createCell(1).setCellValue(LocalDateTime.of(2026, 10, 14, 12, 30)); first.getCell(1).setCellStyle(dateStyle);
        first.createCell(2).setCellValue(true); first.createCell(3).setCellValue("00123"); first.createCell(4).setCellValue(12);
        var second = sheet.createRow(2); second.createCell(4).setCellValue("unknown"); second.createCell(5).setCellValue("尾列");
        workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
        var imported = upload("types.xlsx", bytes(workbook));
        assertThat(imported.tables().getFirst().getColumns()).extracting(c -> c.getType())
                .containsExactly("DECIMAL(38,12)", "TIMESTAMP", "BOOLEAN", "VARCHAR(8000)", "VARCHAR(8000)", "VARCHAR(8000)");
        try (var db = connections.open(imported.config()); var sql = db.createStatement();
             ResultSet rows = sql.executeQuery("SELECT * FROM \"table_1\" ORDER BY \"formula\" DESC NULLS LAST")) {
            rows.next();
            assertThat(rows.getBigDecimal(1)).isEqualByComparingTo("12.5");
            assertThat(rows.getTimestamp(2).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 10, 14, 12, 30));
            assertThat(rows.getBoolean(3)).isTrue(); assertThat(rows.getString(4)).isEqualTo("00123");
            assertThat(rows.getObject(6)).isNull();
            rows.next(); assertThat(rows.getObject(1)).isNull(); assertThat(rows.getString(6)).isEqualTo("尾列");
        }
    }

    @Test void legacyXlsAlsoAcceptsMoreThanTwoHundredThousandCells() throws Exception {
        var workbook = new HSSFWorkbook();
        var sheet = workbook.createSheet("Legacy"); var header = sheet.createRow(0);
        for (int c = 0; c < 40; c++) header.createCell(c).setCellValue("value_" + c);
        for (int r = 1; r <= 5001; r++) {
            var row = sheet.createRow(r);
            for (int c = 0; c < 40; c++) row.createCell(c).setCellValue(1);
        }
        var imported = upload("legacy.xls", bytes(workbook));
        try (var db = connections.open(imported.config())) { assertCountAndSum(db, "table_1", "value_0", 5001, 5001); }
    }

    @Test void failedLaterSheetRemovesEarlierCommittedBatchesAndTemporaryWorkbook() throws Exception {
        var workbook = new SXSSFWorkbook(100);
        var first = workbook.createSheet("Good"); first.createRow(0).createCell(0).setCellValue("amount");
        for (int r = 1; r <= 501; r++) first.createRow(r).createCell(0).setCellValue(1);
        var second = workbook.createSheet("Bad"); second.createRow(0).createCell(0).setCellValue("notes");
        second.createRow(1).createCell(0).setCellValue("x".repeat(8001));
        byte[] file = bytes(workbook);
        assertThatThrownBy(() -> upload("bad.xlsx", file)).hasMessageContaining("8000");
        try (var files = Files.list(root)) { assertThat(files.toList()).isEmpty(); }
    }

    @Test void blankHeaderReceivesSqlBotNameWithoutLosingValuesInThatColumn() throws Exception {
        var workbook = new XSSFWorkbook(); var sheet = workbook.createSheet("Blank header");
        var header = sheet.createRow(0); header.createCell(0).setCellValue("name"); header.createCell(2).setCellValue("amount");
        var row = sheet.createRow(1); row.createCell(0).setCellValue("A"); row.createCell(1).setCellValue("00123"); row.createCell(2).setCellValue(7);
        var imported = upload("blank-header.xlsx", bytes(workbook));
        assertThat(imported.tables().getFirst().getColumns().get(1).getComment()).isEqualTo("Unnamed: 1");
        try (var db = connections.open(imported.config()); var query = db.createStatement();
             var rows = query.executeQuery("SELECT \"col_2\", \"amount\" FROM \"table_1\"")) {
            rows.next(); assertThat(rows.getString(1)).isEqualTo("00123"); assertThat(rows.getInt(2)).isEqualTo(7);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"xlsx", "xls"})
    void mergedTitleDoesNotDiscardColumnsPresentInLaterRows(String extension) throws Exception {
        Workbook workbook = extension.equals("xlsx") ? new XSSFWorkbook() : new HSSFWorkbook();
        var sheet = workbook.createSheet("Title"); sheet.createRow(0).createCell(0).setCellValue("说明");
        sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, 2));
        var header = sheet.createRow(1); header.createCell(0).setCellValue("name"); header.createCell(1).setCellValue("amount"); header.createCell(2).setCellValue("code");
        var row = sheet.createRow(2); row.createCell(0).setCellValue("客户"); row.createCell(1).setCellValue(7); row.createCell(2).setCellValue("00123");
        var imported = upload("title." + extension, bytes(workbook));
        assertThat(imported.tables().getFirst().getColumns()).hasSize(3);
        try (var db = connections.open(imported.config()); var query = db.createStatement();
             var rows = query.executeQuery("SELECT \"col_2\", \"col_3\" FROM \"table_1\" WHERE \"col_1\"='客户'")) {
            assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).startsWith("7"); assertThat(rows.getString(2)).isEqualTo("00123");
        }
    }

    @Test void rejectsOverFiftyMegabytesBeforeReadingOrCreatingDatabase() {
        var file = new MockMultipartFile("file", "huge.xlsx", "application/octet-stream", new byte[]{1}) {
            @Override public long getSize() { return 50L * 1024 * 1024 + 1; }
            @Override public java.io.InputStream getInputStream() { throw new AssertionError("Oversized uploads must not be read"); }
        };
        assertThatThrownBy(() -> imports.importFile("a".repeat(32), "Huge", file, "UTF-8"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("50MB");
    }
}
