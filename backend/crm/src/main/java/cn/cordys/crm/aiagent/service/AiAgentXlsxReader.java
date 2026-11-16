package cn.cordys.crm.aiagent.service;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.model.StylesTable;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Reads stored XLSX values a row at a time, without evaluating formulas or following external links. */
final class AiAgentXlsxReader {
    private AiAgentXlsxReader() { }

    interface SheetHandler extends AutoCloseable {
        void row(List<Object> values) throws SQLException;
        void finish() throws SQLException;
        @Override void close() throws SQLException;
    }

    static void read(Path path, Function<String, SheetHandler> handlers) throws Exception {
        try (var pkg = OPCPackage.open(path.toFile(), PackageAccess.READ)) {
            var workbook = new XSSFReader(pkg);
            workbook.setUseReadOnlySharedStringsTable(true);
            boolean[] date1904 = {false};
            try (InputStream input = workbook.getWorkbookData()) {
                parse(input, new DefaultHandler() {
                    @Override public void startElement(String uri, String local, String name, Attributes attributes) {
                        if ("workbookPr".equals(local))
                            date1904[0] = "1".equals(attributes.getValue("date1904")) || "true".equals(attributes.getValue("date1904"));
                    }
                });
            }
            SharedStrings strings = workbook.getSharedStringsTable();
            StylesTable styles = workbook.getStylesTable();
            var sheets = (XSSFReader.SheetIterator) workbook.getSheetsData();
            int count = 0;
            while (sheets.hasNext()) {
                if (++count > 30) throw new IllegalArgumentException("Excel 最多支持 30 个工作表");
                try (InputStream input = sheets.next(); var handler = handlers.apply(sheets.getSheetName())) {
                    var columns = new Columns();
                    parse(input, columns);
                    try (InputStream rows = sheets.getSheetPart().getInputStream()) {
                        parse(rows, new Rows(strings, styles, date1904[0], columns.width, handler));
                    }
                    handler.finish();
                }
            }
        } catch (SAXException e) {
            if (e.getCause() instanceof SQLException failure) throw failure;
            throw e;
        }
    }

    private static void parse(InputStream input, DefaultHandler handler) throws Exception {
        var reader = XMLHelper.newXMLReader();
        reader.setContentHandler(handler);
        reader.parse(new InputSource(input));
    }

    /** Find the populated extent without trusting a potentially inflated worksheet dimension or a merged title. */
    private static final class Columns extends DefaultHandler {
        private int width;
        private int column;
        private boolean capture;
        private boolean populated;

        @Override public void startElement(String uri, String local, String name, Attributes attributes) {
            if ("row".equals(local)) column = -1;
            if ("c".equals(local)) {
                String reference = attributes.getValue("r");
                column = reference == null ? column + 1 : new CellReference(reference).getCol();
                populated = false;
            }
            capture = "v".equals(local) || "t".equals(local);
        }
        @Override public void characters(char[] text, int start, int length) {
            if (capture && length > 0) populated = true;
        }
        @Override public void endElement(String uri, String local, String name) {
            if ("v".equals(local) || "t".equals(local)) capture = false;
            if ("c".equals(local) && populated) {
                width = Math.max(width, column + 1);
                if (width > 256) throw new IllegalArgumentException("数据表最多支持 256 列");
            }
        }
    }

    private static final class Rows extends DefaultHandler {
        private final SharedStrings strings;
        private final StylesTable styles;
        private final boolean date1904;
        private final int width;
        private final SheetHandler handler;
        private final DataFormatter formatter = new DataFormatter(Locale.ROOT);
        private final StringBuilder value = new StringBuilder();
        private List<Object> row;
        private boolean header = true;
        private boolean inValue;
        private boolean inText;
        private String type;
        private int style;
        private int column;

        Rows(SharedStrings strings, StylesTable styles, boolean date1904, int width, SheetHandler handler) {
            this.strings = strings; this.styles = styles; this.date1904 = date1904; this.width = width; this.handler = handler;
        }

        @Override public void startElement(String uri, String local, String name, Attributes attributes) {
            if ("row".equals(local)) row = header ? new ArrayList<>(Collections.nCopies(width, null)) : new ArrayList<>();
            if ("c".equals(local)) {
                type = attributes.getValue("t");
                String index = attributes.getValue("s"); style = index == null ? -1 : Integer.parseInt(index);
                String reference = attributes.getValue("r");
                column = reference == null ? row.size() : new CellReference(reference).getCol();
                value.setLength(0);
            }
            inValue = "v".equals(local);
            inText = "t".equals(local) && "inlineStr".equals(type);
        }

        @Override public void characters(char[] text, int start, int length) {
            if (inValue || inText) value.append(text, start, length);
        }

        @Override public void endElement(String uri, String local, String name) throws SAXException {
            if ("v".equals(local)) inValue = false;
            if ("t".equals(local)) inText = false;
            if ("c".equals(local) && column < width) {
                while (row.size() <= column) row.add(null);
                row.set(column, cellValue());
            }
            if ("row".equals(local)) {
                try { handler.row(row); } catch (SQLException e) { throw new SAXException(e); }
                header = false;
            }
        }

        private Object cellValue() {
            String text = value.toString();
            if ("s".equals(type)) text = strings.getItemAt(Integer.parseInt(text)).getString();
            if ("s".equals(type) || "inlineStr".equals(type) || "str".equals(type))
                return header ? text : AiAgentTabularImportService.scalar(text);
            if (text.isEmpty()) return null;
            if ("b".equals(type)) return header ? ("1".equals(text) ? "TRUE" : "FALSE") : "1".equals(text);
            if ("e".equals(type)) return header ? text : Byte.toString(FormulaError.forString(text).getCode());
            if ("d".equals(type)) {
                if (header) return text;
                try { return LocalDateTime.parse(text); }
                catch (RuntimeException ignored) { return OffsetDateTime.parse(text).toLocalDateTime(); }
            }
            double number = Double.parseDouble(text);
            var cellStyle = style >= 0 && styles != null ? styles.getStyleAt(style) : null;
            if (header) return cellStyle == null ? formatter.formatRawCellContents(number, 0, "General")
                    : formatter.formatRawCellContents(number, cellStyle.getDataFormat(), cellStyle.getDataFormatString(), date1904);
            if (cellStyle != null && DateUtil.isADateFormat(cellStyle.getDataFormat(), cellStyle.getDataFormatString()))
                return DateUtil.getLocalDateTime(number, date1904);
            return BigDecimal.valueOf(number);
        }
    }
}
