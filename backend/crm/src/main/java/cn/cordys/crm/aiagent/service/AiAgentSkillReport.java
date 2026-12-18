package cn.cordys.crm.aiagent.service;

import cn.cordys.crm.aiagent.dto.response.AiAgentChatResponse;
import cn.cordys.crm.aiagent.dto.response.AiAgentResultTable;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/** Renders a previously authorized query snapshot. Templates are data, never executable code. */
public final class AiAgentSkillReport {
    public static final int MAX_TEMPLATE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_EXPANDED_BYTES = 8 * 1024 * 1024;
    private static final String RESULT = "{{result}}";
    private static final String PREDICTION = "{{prediction}}";
    private static final Pattern TEXT = Pattern.compile("\\{\\{(question|answer)}}");
    private static final Pattern PART = Pattern.compile(
            "\\[Content_Types]\\.xml|_rels/\\.rels|docProps/(core|app|custom)\\.xml|"
            + "xl/(_rels/workbook\\.xml\\.rels|(workbook|styles|sharedStrings|theme/theme[0-9]+|worksheets/sheet[0-9]+)\\.xml)");
    private static final Set<String> BLOCKED = Set.of("f", "formula", "formula1", "formula2", "definedName",
            "externalReference", "hyperlink", "oleObject", "ddeLink", "control", "webPublishObject");

    private AiAgentSkillReport() { }

    public static byte[] render(AiAgentChatResponse response, byte[] template) {
        if (response.getResultTable() == null && response.getPredictionTable() == null)
            throw new IllegalArgumentException("该记录没有可导出的数据。");
        if (template != null && cellCount(response.getResultTable()) + cellCount(response.getPredictionTable()) > 200_000)
            throw new IllegalArgumentException("模板导出最多支持 20 万个单元格，请缩小查询范围。");
        try (var workbook = template == null ? new XSSFWorkbook() : openTemplate(template);
             var output = new ByteArrayOutputStream()) {
            var anchors = template == null ? Map.<String, Cell>of() : populateText(workbook, response);
            writeTable(workbook, anchors.get(RESULT), "查询结果", response.getResultTable());
            writeTable(workbook, anchors.get(PREDICTION), "预测数据", response.getPredictionTable());
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("导出失败", e);
        }
    }

    private static long cellCount(AiAgentResultTable table) {
        return table == null ? 0 : (1L + table.getRows().size()) * table.getColumns().size();
    }

    // Inspect the bounded XML parts before POI builds its in-memory workbook. Do not alter global POI limits.
    private static XSSFWorkbook openTemplate(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_TEMPLATE_BYTES)
            throw new IllegalArgumentException("Excel 模板不能为空或超过 2 MiB。");
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            var names = new HashSet<String>();
            int remaining = MAX_EXPANDED_BYTES;
            var limits = new TemplateLimits();
            var reader = XMLHelper.newXMLReader();
            reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            reader.setContentHandler(limits);
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (!names.add(name) || names.size() > 64)
                    throw new IllegalArgumentException("Excel 模板的组件重复或过多。");
                if (!entry.isDirectory() && !PART.matcher(name).matches())
                    throw new IllegalArgumentException("请使用仅含单元格和样式的 .xlsx 模板，移除宏、外链、图片及嵌入对象。");
                byte[] xml = zip.readNBytes(remaining + 1);
                remaining -= xml.length;
                if (remaining < 0) throw new IllegalArgumentException("Excel 模板解压后超过 8 MiB。");
                if (!entry.isDirectory()) reader.parse(new InputSource(new ByteArrayInputStream(xml)));
            }
            if (!names.contains("xl/workbook.xml")) throw new IllegalArgumentException("请使用有效的 .xlsx 模板。");
            return new XSSFWorkbook(new ByteArrayInputStream(bytes));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Excel 模板格式无效，请使用未加密的 .xlsx 文件。", e);
        }
    }

    private static final class TemplateLimits extends DefaultHandler {
        private int depth, elements, cells, styles, sheets, merges;
        @Override public void startElement(String uri, String local, String name, Attributes attrs) {
            if (++depth > 64 || ++elements > 100_000 || ("c".equals(local) && ++cells > 10_000)
                    || ("xf".equals(local) && ++styles > 1_024) || ("sheet".equals(local) && ++sheets > 16)
                    || ("mergeCell".equals(local) && ++merges > 256))
                throw new IllegalArgumentException("Excel 模板过于复杂，请减少工作表、单元格或样式。");
            String contentType = Objects.toString(attrs.getValue("ContentType"), "").toLowerCase(Locale.ROOT);
            if (BLOCKED.contains(local) || contentType.contains("macro") || contentType.contains("vba")
                    || "External".equalsIgnoreCase(attrs.getValue("TargetMode")))
                throw new IllegalArgumentException("Excel 模板不能包含公式、定义名称、宏或外部链接。");
        }
        @Override public void endElement(String uri, String local, String name) { depth--; }
    }

    // Resolve anchors before any data is written, so user content never becomes a template directive.
    private static Map<String, Cell> populateText(XSSFWorkbook book, AiAgentChatResponse response) {
        Map<String, Cell> anchors = new HashMap<>();
        int replacements = 0;
        for (Sheet sheet : book) for (Row row : sheet) for (Cell cell : row) {
            if (cell.getCellType() != CellType.STRING) continue;
            String raw = cell.getStringCellValue();
            if (RESULT.equals(raw) || PREDICTION.equals(raw)) {
                if (anchors.put(raw, cell) != null)
                    throw new IllegalArgumentException("每个表格占位符只能使用一次：" + raw);
                continue;
            }
            if (raw.contains(RESULT) || raw.contains(PREDICTION))
                throw new IllegalArgumentException("请将表格占位符单独放在一个单元格中。");
            var matcher = TEXT.matcher(raw);
            if (!matcher.find()) continue;
            var text = new StringBuilder();
            do {
                if (++replacements > 64) throw new IllegalArgumentException("Excel 模板最多支持 64 个文本占位符。");
                String value = "question".equals(matcher.group(1)) ? response.getQueryQuestion() : response.getAnswer();
                matcher.appendReplacement(text, Matcher.quoteReplacement(Objects.toString(value, "")));
                if (text.length() > 32_767) throw new IllegalArgumentException("Excel 模板文本超过单元格长度限制。");
            } while (matcher.find());
            matcher.appendTail(text);
            if (text.length() > 32_767) throw new IllegalArgumentException("Excel 模板文本超过单元格长度限制。");
            // Clear inlineStr runs before writing. Otherwise some spreadsheet readers show the original placeholder.
            cell.setBlank();
            cell.setCellValue(text.toString());
        }
        return anchors;
    }

    private static void writeTable(XSSFWorkbook workbook, Cell anchor, String title, AiAgentResultTable table) {
        if (anchor != null) anchor.setBlank();
        if (table == null) {
            if (anchor != null) anchor.setCellValue("暂无" + title);
            return;
        }
        if (anchor == null) {
            String name = title;
            for (int i = 2; workbook.getSheet(name) != null; i++) name = title + " (" + i + ")";
            Sheet sheet = workbook.createSheet(name);
            sheet.createFreezePane(0, 1);
            anchor = sheet.createRow(0).createCell(0);
        }
        Sheet sheet = anchor.getSheet();
        int top = anchor.getRowIndex(), left = anchor.getColumnIndex();
        int width = table.getColumns().size(), height = table.getRows().size();
        if (width == 0) return;
        var area = new CellRangeAddress(top, top + height, left, left + width - 1);
        area.validate(SpreadsheetVersion.EXCEL2007);
        if (sheet.getMergedRegions().stream().anyMatch(area::intersects))
            throw new IllegalArgumentException("模板表格区域不能包含合并单元格。");
        Row detail = sheet.getRow(top + 1);
        for (int i = 0; i <= height; i++) {
            Row row = sheet.getRow(top + i);
            if (row == null) {
                row = sheet.createRow(top + i);
                if (detail != null) row.setHeight(detail.getHeight());
            }
            for (int j = 0; j < width; j++) {
                var column = table.getColumns().get(j);
                Cell cell = row.getCell(left + j);
                if (cell == null) cell = row.createCell(left + j);
                else if (cell.getCellType() != CellType.BLANK)
                    throw new IllegalArgumentException("模板表格区域与已有内容重叠，请在占位符右侧和下方预留空白。");
                Row sample = i == 0 ? anchor.getRow() : detail;
                if (sample != null && cell.getCellStyle().getIndex() == 0) {
                    Cell source = sample.getCell(left + j);
                    if (source == null || source.getCellStyle().getIndex() == 0) source = sample.getCell(left);
                    if (source != null && source.getCellStyle().getIndex() != 0) cell.setCellStyle(source.getCellStyle());
                }
                writeValue(cell, i == 0 ? column.label() : table.getRows().get(i - 1).get(column.key()));
            }
        }
    }

    private static void writeValue(Cell cell, Object value) {
        if (value instanceof Number n && Double.isFinite(n.doubleValue()) && n.toString().replaceAll("[^0-9]", "").length() <= 15)
            cell.setCellValue(n.doubleValue());
        else if (value instanceof Boolean b) cell.setCellValue(b);
        else if (value != null) cell.setCellValue(String.valueOf(value));
        else cell.setBlank();
    }
}
