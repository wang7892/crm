package cn.cordys.crm.aiagent.service;

import cn.cordys.crm.aiagent.dto.response.AiAgentChatResponse;
import cn.cordys.crm.aiagent.dto.response.AiAgentResultTable;
import org.apache.poi.common.usermodel.HyperlinkType;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbookType;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class AiAgentSkillReportTest {
    private static AiAgentChatResponse response() {
        var response = new AiAgentChatResponse();
        response.setQueryQuestion("$orders 本月订单");
        response.setAnswer("按 {{question}} 统计");
        var table = new AiAgentResultTable();
        table.setColumns(List.of(new AiAgentResultTable.Column("order", "订单编号", "string"),
                new AiAgentResultTable.Column("total", "金额", "number")));
        table.setRows(List.of(Map.of("order", 12345678901234567L, "total", 10),
                Map.of("order", "=1+1", "total", 14.50)));
        response.setResultTable(table);
        var forecast = new AiAgentResultTable();
        forecast.setColumns(List.of(new AiAgentResultTable.Column("amount", "预测金额", "number")));
        forecast.setRows(List.of(Map.of("amount", 25)));
        response.setPredictionTable(forecast);
        return response;
    }

    private static byte[] template(Consumer<XSSFWorkbook> build) throws IOException {
        try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            build.accept(book);
            book.write(bytes);
            return bytes.toByteArray();
        }
    }

    private static XSSFWorkbook render(AiAgentChatResponse response, byte[] template) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(AiAgentSkillReport.render(response, template)));
    }

    @Test void preservesPlainExportAndNeverInterpretsQueryValuesAsFormulas() throws IOException {
        try (var book = render(response(), null)) {
            assertThat(book.getNumberOfSheets()).isEqualTo(2);
            var result = book.getSheet("查询结果");
            assertThat(result.getPaneInformation().isFreezePane()).isTrue();
            assertThat(result.getRow(0).getCell(0).getStringCellValue()).isEqualTo("订单编号");
            assertThat(result.getRow(1).getCell(0).getStringCellValue()).isEqualTo("12345678901234567");
            assertThat(result.getRow(2).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(book.getSheet("预测数据").getRow(1).getCell(0).getNumericCellValue()).isEqualTo(25);
        }
        assertThatIllegalArgumentException().isThrownBy(() -> AiAgentSkillReport.render(new AiAgentChatResponse(), null))
                .withMessageContaining("没有可导出");
    }

    @Test void fillsBothTablesAtOffsetsAndExtendsStylesWithoutEvaluatingNestedPlaceholders() throws IOException {
        byte[] template = template(book -> {
            var sheet = book.createSheet("销售报表");
            sheet.createRow(0).createCell(0).setCellValue("问：{{question}}  答：{{answer}}");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.setColumnWidth(2, 4000);
            var header = sheet.createRow(2).createCell(1);
            header.setCellValue("{{result}}");
            var titleStyle = book.createCellStyle();
            titleStyle.setAlignment(HorizontalAlignment.CENTER);
            header.setCellStyle(titleStyle);
            var money = book.createCellStyle();
            money.setDataFormat(book.createDataFormat().getFormat("#,##0.00"));
            var sample = sheet.createRow(3);
            sample.setHeight((short) 600);
            sample.createCell(2).setCellStyle(money);
            sheet.createRow(6).createCell(1).setCellValue("{{prediction}}");
        });
        try (var book = render(response(), template)) {
            assertThat(book.getNumberOfSheets()).isEqualTo(1);
            var sheet = book.getSheet("销售报表");
            assertThat(sheet.getColumnWidth(2)).isEqualTo(4000);
            assertThat(sheet.getNumMergedRegions()).isEqualTo(1);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("问：$orders 本月订单  答：按 {{question}} 统计");
            assertThat(sheet.getRow(2).getCell(2).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.CENTER);
            assertThat(sheet.getRow(4).getHeight()).isEqualTo((short) 600);
            assertThat(sheet.getRow(4).getCell(2).getCellStyle().getDataFormatString()).isEqualTo("#,##0.00");
            assertThat(sheet.getRow(4).getCell(2).getNumericCellValue()).isEqualTo(14.5);
            assertThat(sheet.getRow(4).getCell(1).getStringCellValue()).isEqualTo("=1+1");
            assertThat(sheet.getRow(7).getCell(1).getNumericCellValue()).isEqualTo(25);
        }
    }

    @Test void appendsUnplacedTablesAndLabelsMissingPredictions() throws IOException {
        var response = response();
        response.setPredictionTable(null);
        byte[] template = template(book -> book.createSheet("查询结果").createRow(0).createCell(0).setCellValue("{{prediction}}"));
        try (var book = render(response, template)) {
            assertThat(book.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo("暂无预测数据");
            assertThat(book.getSheet("查询结果 (2)").getRow(1).getCell(1).getNumericCellValue()).isEqualTo(10);
        }
    }

    @Test void rejectsOverlapsAndDuplicateAnchors() throws IOException {
        for (String content : List.of("{{result}}", "{{prediction}}", "固定说明")) {
            byte[] template = template(book -> {
                var sheet = book.createSheet();
                sheet.createRow(0).createCell(0).setCellValue("{{result}}");
                sheet.createRow(2).createCell(1).setCellValue(content);
            });
            assertThatIllegalArgumentException().isThrownBy(() -> AiAgentSkillReport.render(response(), template));
        }
    }

    @Test void handlesInlineStringCellsFromOtherSpreadsheetEditors() throws IOException {
        byte[] template = template(book -> {
            var sheet = book.createSheet();
            var inline = sheet.createRow(0).createCell(0).getCTCell();
            inline.setT(STCellType.INLINE_STR);
            inline.addNewIs().setT("{{result}}");
        });
        try (var book = render(response(), template)) {
            assertThat(book.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo("订单编号");
        }
    }

    @Test void boundsTemplateComplexityAndRenderedArea() throws IOException {
        byte[] complex = template(book -> {
            for (int i = 0; i < 17; i++) book.createSheet();
        });
        assertThatIllegalArgumentException().isThrownBy(() -> AiAgentSkillReport.render(response(), complex))
                .withMessageContaining("过于复杂");
        var large = response();
        large.getResultTable().setRows(Collections.nCopies(100_000, Map.of("total", 1)));
        byte[] minimal = template(XSSFWorkbook::createSheet);
        assertThatIllegalArgumentException().isThrownBy(() -> AiAgentSkillReport.render(large, minimal))
                .withMessageContaining("20 万");
    }

    @Test void rejectsActiveContentAndInvalidPackages() throws IOException {
        byte[] formula = template(book -> book.createSheet().createRow(0).createCell(0).setCellFormula("1+1"));
        byte[] macro = template(book -> {
            book.setWorkbookType(XSSFWorkbookType.XLSM);
            book.createSheet();
        });
        byte[] link = template(book -> {
            var hyperlink = book.getCreationHelper().createHyperlink(HyperlinkType.URL);
            hyperlink.setAddress("https://example.invalid/");
            book.createSheet().createRow(0).createCell(0).setHyperlink(hyperlink);
        });
        for (byte[] bytes : List.of(formula, macro, link, new byte[]{1, 2, 3}, new byte[AiAgentSkillReport.MAX_TEMPLATE_BYTES + 1]))
            assertThatIllegalArgumentException().isThrownBy(() -> AiAgentSkillReport.render(response(), bytes));
    }
}
