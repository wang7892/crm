package cn.cordys.crm.aiagent.service;

import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.*;
import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Table;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.sql.*;
import java.time.*;
import java.util.*;

@Service
public class AiAgentTabularImportService {
    private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;
    private final AiAgentDatasourceConnections connections;
    public AiAgentTabularImportService(AiAgentDatasourceConnections connections) { this.connections = connections; }

    record Imported(Config config, List<Table> tables) { }

    public Imported importFile(String id, String name, MultipartFile file, String encoding) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("请选择不超过 50MB 的 Excel/CSV 文件");
        }
        String filename = Objects.requireNonNullElse(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        if (!filename.endsWith(".csv") && !filename.endsWith(".xlsx") && !filename.endsWith(".xls"))
            throw new IllegalArgumentException("仅支持 .xlsx、.xls 和 .csv 文件");
        String password = UUID.randomUUID().toString();
        Config config = new Config(); config.setId(id); config.setName(name); config.setType("FILE");
        config.setUsername("agent_reader"); config.setPassword(password); config.setSchema("PUBLIC");
        String original = Objects.requireNonNullElse(file.getOriginalFilename(), "file");
        config.setDatabase(original.substring(0, Math.min(128, original.length())));
        List<Table> tables = new ArrayList<>();
        try {
            AiAgentDatasourceStorage.directory(connections.filePath(id).getParent());
            String url = "jdbc:h2:file:" + connections.filePath(id).toString().replace('\\', '/') + ";DB_CLOSE_ON_EXIT=FALSE";
            try (Connection db = DriverManager.getConnection(url, "sa", "")) {
                db.setAutoCommit(false);
                if (filename.endsWith(".xlsx")) {
                    // A file-backed package and SAX rows avoid retaining the workbook and all its cells in memory.
                    var temporary = Files.createTempFile(connections.filePath(id).getParent(), "import-", ".xlsx");
                    try {
                        AiAgentDatasourceStorage.ownerOnly(temporary);
                        file.transferTo(temporary);
                        AiAgentXlsxReader.read(temporary, title -> new SheetWriter(db, title, tables));
                    } finally { Files.deleteIfExists(temporary); }
                } else try (InputStream input = file.getInputStream()) {
                    if (filename.endsWith(".csv")) importCsv(db, input, encoding, tables);
                    else importExcel(db, input, tables);
                }
                if (tables.isEmpty()) throw new IllegalArgumentException("文件中没有包含表头的数据表");
                try (Statement statement = db.createStatement()) {
                    statement.execute("CREATE USER agent_reader PASSWORD '" + password + "'");
                    for (Table table : tables) statement.execute("GRANT SELECT ON \"" + table.getName() + "\" TO agent_reader");
                    statement.execute("ALTER USER sa SET PASSWORD '" + UUID.randomUUID() + "'");
                }
                db.commit();
            }
            AiAgentDatasourceStorage.ownerOnly(connections.filePath(id).resolveSibling(id + ".mv.db"));
            return new Imported(config, tables);
        } catch (Exception e) {
            deleteFile(id);
            if (e instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalArgumentException("文件导入失败，请检查表头、数值范围和文件内容", e);
        }
    }

    private void importExcel(Connection db, InputStream input, List<Table> tables) throws IOException, SQLException {
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        try (Workbook workbook = WorkbookFactory.create(input)) {
            if (workbook.getNumberOfSheets() > 30) throw new IllegalArgumentException("Excel 最多支持 30 个工作表");
            for (Sheet sheet : workbook) {
                Row header = sheet.getRow(sheet.getFirstRowNum());
                if (header == null || header.getLastCellNum() <= 0) continue;
                int width = header.getLastCellNum();
                // A merged title can occupy only column A even though later rows contain the complete table.
                for (Row row : sheet) for (Cell cell : row)
                    if (cell.getCellType() != CellType.BLANK) width = Math.max(width, cell.getColumnIndex() + 1);
                if (width > 256) throw new IllegalArgumentException("数据表最多支持 256 列");
                List<Object> headers = new ArrayList<>();
                for (int i = 0; i < width; i++) headers.add(formatter.formatCellValue(header.getCell(i)));
                try (var writer = new SheetWriter(db, sheet.getSheetName(), tables)) {
                    writer.row(headers);
                    for (Row row : sheet) {
                        if (row.getRowNum() <= header.getRowNum()) continue;
                        List<Object> values = new ArrayList<>();
                        for (int i = 0; i < width; i++) values.add(excelValue(row.getCell(i)));
                        writer.row(values);
                    }
                    writer.finish();
                }
            }
        }
    }

    private Object excelValue(Cell cell) {
        if (cell == null) return null;
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        // Use cached formula values only; never evaluate formulas, links or external data.
        return switch (type) {
            case NUMERIC -> DateUtil.isCellDateFormatted(cell) ? cell.getLocalDateTimeCellValue() : BigDecimal.valueOf(cell.getNumericCellValue());
            case BOOLEAN -> cell.getBooleanCellValue();
            case STRING -> scalar(cell.getStringCellValue());
            case ERROR -> cell.getErrorCellValue() + "";
            default -> null;
        };
    }

    private void importCsv(Connection db, InputStream input, String encoding, List<Table> tables) throws IOException, SQLException {
        if (!Set.of("UTF-8", "GB18030").contains(encoding)) throw new IllegalArgumentException("不支持的 CSV 编码");
        try (Reader reader = new InputStreamReader(input, Charset.forName(encoding));
             CSVParser parser = CSVFormat.RFC4180.builder().setIgnoreEmptyLines(true).get().parse(reader);
             var writer = new SheetWriter(db, "CSV", tables)) {
            int width = -1;
            for (var record : parser) {
                if (width >= 0 && record.size() != width)
                    throw new IllegalArgumentException("CSV 行列数与表头不一致，行号：" + record.getRecordNumber());
                List<Object> values = new ArrayList<>();
                for (String value : record) values.add(width < 0 ? value.replace("\uFEFF", "") : scalar(value));
                writer.row(values);
                if (width < 0) width = record.size();
            }
            if (width < 0) throw new IllegalArgumentException("CSV 文件没有表头");
            writer.finish();
        }
    }

    static Object scalar(String text) {
        if (text == null || text.isBlank()) return null;
        String trimmed = text.trim();
        if (text.length() > 8000) throw new IllegalArgumentException("单个单元格最多支持 8000 个字符");
        // Preserve identifiers such as 00123 and phone numbers as text.
        if (trimmed.matches("-?(?:0|[1-9][0-9]{0,14})(?:\\.[0-9]{1,12})?")) return new BigDecimal(trimmed);
        if (Set.of("true", "false").contains(trimmed.toLowerCase(Locale.ROOT))) return Boolean.valueOf(trimmed);
        try { if (trimmed.matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDate.parse(trimmed); } catch (RuntimeException ignored) { }
        try { if (trimmed.matches("\\d{4}-\\d{2}-\\d{2}[ T].*")) return LocalDateTime.parse(trimmed.replace(' ', 'T')); } catch (RuntimeException ignored) { }
        return text;
    }

    /** Streams rows to a private, unpublished database and infers types over the entire sheet. */
    private static final class SheetWriter implements AiAgentXlsxReader.SheetHandler {
        private final Connection db;
        private final String title;
        private final List<Table> tables;
        private final List<Set<String>> types = new ArrayList<>();
        private boolean headerRead;
        private Table table;
        private PreparedStatement insert;
        private int batch;

        SheetWriter(Connection db, String title, List<Table> tables) { this.db = db; this.title = title; this.tables = tables; }

        @Override public void row(List<Object> values) throws SQLException {
            if (!headerRead) {
                headerRead = true;
                if (values.isEmpty()) return;
                createTable(values);
                return;
            }
            if (table == null || values.stream().allMatch(Objects::isNull)) return;
            for (int i = 0; i < types.size(); i++) {
                Object value = i < values.size() ? values.get(i) : null;
                if (value != null) types.get(i).add(valueType(value));
                insert.setString(i + 1, value == null ? null : value.toString());
            }
            insert.addBatch();
            if (++batch >= 500) flush();
        }

        private void createTable(List<Object> headers) throws SQLException {
            if (headers.size() > 256) throw new IllegalArgumentException("数据表最多支持 256 列");
            table = new Table(); table.setName("table_" + (tables.size() + 1)); table.setComment(title);
            Set<String> names = new HashSet<>();
            for (int i = 0; i < headers.size(); i++) {
                String header = Objects.toString(headers.get(i), "").trim();
                // Match SQLBot/pandas: a missing label gets a name without shifting or dropping its data column.
                if (header.isBlank()) header = "Unnamed: " + i;
                String name = header.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") ? header.toLowerCase(Locale.ROOT) : "col_" + (i + 1);
                if (!names.add(name)) { name = "col_" + (i + 1) + "_dup"; names.add(name); }
                Column column = new Column(); column.setName(name); column.setComment(header); column.setType("VARCHAR(8000)");
                table.getColumns().add(column); types.add(new HashSet<>());
            }
            String definitions = table.getColumns().stream().map(c -> "\"" + c.getName() + "\" VARCHAR(8000)").collect(java.util.stream.Collectors.joining(","));
            try (Statement statement = db.createStatement()) { statement.execute("CREATE TABLE \"" + table.getName() + "\" (" + definitions + ")"); }
            insert = db.prepareStatement("INSERT INTO \"" + table.getName() + "\" VALUES ("
                    + String.join(",", Collections.nCopies(types.size(), "?")) + ")");
        }

        private void flush() throws SQLException {
            if (batch == 0) return;
            insert.executeBatch(); insert.clearBatch(); batch = 0;
            // Registration happens only after every sheet succeeds; failure deletes the complete private file.
            db.commit();
        }

        @Override public void finish() throws SQLException {
            if (table == null) return;
            flush();
            try (Statement statement = db.createStatement()) {
                for (int i = 0; i < types.size(); i++) {
                    String type = columnType(types.get(i));
                    Column column = table.getColumns().get(i);
                    if (!type.startsWith("VARCHAR"))
                        statement.execute("ALTER TABLE \"" + table.getName() + "\" ALTER COLUMN \"" + column.getName() + "\" " + type);
                    column.setType(type);
                }
            }
            tables.add(table);
        }

        @Override public void close() throws SQLException { if (insert != null) insert.close(); }

        private static String valueType(Object value) {
            return value instanceof BigDecimal ? "DECIMAL(38,12)" : value instanceof Boolean ? "BOOLEAN"
                    : value instanceof LocalDateTime ? "TIMESTAMP" : value instanceof LocalDate ? "DATE" : "VARCHAR(8000)";
        }
        private static String columnType(Set<String> types) {
            if (types.size() == 1) return types.iterator().next();
            if (types.equals(Set.of("DATE", "TIMESTAMP"))) return "TIMESTAMP";
            return "VARCHAR(8000)";
        }
    }

    public void deleteFile(String id) {
        try {
            Files.deleteIfExists(connections.filePath(id).resolveSibling(id + ".mv.db"));
            Files.deleteIfExists(connections.filePath(id).resolveSibling(id + ".trace.db"));
        } catch (IOException e) { throw new IllegalStateException("无法删除数据源文件，请检查存储目录权限", e); }
    }
}
