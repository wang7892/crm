package cn.cordys.crm.aiagent.service;

import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Config;
import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Table;
import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Column;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;

@Component
public class AiAgentDatasourceConnections {
    static final int MAX_SQLSERVER_TABLES = 5000;
    private static final int MAX_POOLS = 32;
    private static final long POOL_EXPIRY_MILLIS = 10 * 60 * 1000L;
    private final Path root;
    private final Map<PoolKey, PoolEntry> pools = new LinkedHashMap<>(16, .75f, true);

    private record PoolKey(String id, String fingerprint) { }
    private record PoolEntry(HikariDataSource datasource, long accessedAt) { }
    record ConnectionSettings(String driver, String url, Properties properties) { }

    public AiAgentDatasourceConnections(@Value("${crm.ai-agent.datasource.storage-path:runtime/ai-agent/datasources}") String path) {
        root = Path.of(path).toAbsolutePath().normalize();
    }

    public Path filePath(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid file datasource id");
        return root.resolve(id);
    }

    public static void validate(Config c) {
        if (!Set.of("MYSQL", "POSTGRESQL", "ORACLE", "SQLSERVER", "FILE").contains(c.getType())) {
            throw new IllegalArgumentException("不支持的数据源类型");
        }
        if (c.getName() == null || c.getName().isBlank()) throw new IllegalArgumentException("请输入数据源名称");
        if ("FILE".equals(c.getType())) return;
        if (c.getHost() == null || !c.getHost().matches("[A-Za-z0-9][A-Za-z0-9.\\-]*")) {
            throw new IllegalArgumentException("主机仅支持 IPv4 或域名，不能填写 JDBC URL");
        }
        if (c.getPort() == null || c.getPort() < 1 || c.getPort() > 65535) throw new IllegalArgumentException("请输入有效端口");
        if (c.getDatabase() == null || !c.getDatabase().matches("[\\p{L}\\p{N}_.$-]{1,128}")) {
            throw new IllegalArgumentException("请输入数据库名（Oracle 为服务名），不能包含连接参数");
        }
        if (c.getUsername() == null || c.getUsername().isBlank()) throw new IllegalArgumentException("请输入数据库用户名");
        if (c.getSchema() != null && !c.getSchema().isBlank()
                && !("SQLSERVER".equals(c.getType()) ? safeIdentifier(c.getSchema()) : safeSchema(c.getSchema()))) {
            throw new IllegalArgumentException("请输入有效 Schema");
        }
        if (c.getTimeout() < 1 || c.getTimeout() > 300) throw new IllegalArgumentException("连接超时须为 1 至 300 秒");
        if (c.getPoolSize() < 1 || c.getPoolSize() > 50) throw new IllegalArgumentException("连接池大小须为 1 至 50");
        if ("SQLSERVER".equals(c.getType())) {
            validateSqlServerTls(c); extraProperties(c);
        }
    }

    public static String schema(Config c) {
        if ("MYSQL".equals(c.getType())) return c.getDatabase();
        if (c.getSchema() != null && !c.getSchema().isBlank()) return c.getSchema();
        return switch (c.getType()) {
            case "POSTGRESQL" -> "public";
            case "SQLSERVER" -> "dbo";
            case "ORACLE" -> c.getUsername().toUpperCase(Locale.ROOT);
            default -> "PUBLIC";
        };
    }

    public Connection open(Config c) throws SQLException {
        validate(c);
        ConnectionSettings settings = connectionSettings(c);
        if ("SQLSERVER".equals(c.getType())) return sqlServerPool(c, settings).getConnection();
        return directConnection(settings);
    }

    ConnectionSettings connectionSettings(Config c) {
        Properties p = new Properties();
        p.setProperty("user", c.getUsername());
        p.setProperty("password", Objects.requireNonNullElse(c.getPassword(), ""));
        String server = c.getHost() + ":" + c.getPort();
        String url;
        String driver;
        switch (c.getType()) {
            case "MYSQL" -> {
                driver = "com.mysql.cj.jdbc.Driver";
                url = "jdbc:mysql://" + server + "/" + c.getDatabase();
                p.setProperty("connectTimeout", "10000"); p.setProperty("socketTimeout", "30000");
                p.setProperty("sslMode", c.isSsl() ? "VERIFY_IDENTITY" : "DISABLED");
                p.setProperty("allowLoadLocalInfile", "false"); p.setProperty("allowUrlInLocalInfile", "false");
                p.setProperty("allowMultiQueries", "false"); p.setProperty("autoDeserialize", "false");
                p.setProperty("allowPublicKeyRetrieval", "false");
            }
            case "POSTGRESQL" -> {
                driver = "org.postgresql.Driver";
                url = "jdbc:postgresql://" + server + "/" + c.getDatabase();
                p.setProperty("connectTimeout", "10"); p.setProperty("socketTimeout", "30");
                p.setProperty("sslmode", c.isSsl() ? "verify-full" : "disable");
                p.setProperty("currentSchema", schema(c));
            }
            case "SQLSERVER" -> {
                validateSqlServerTls(c);
                p.putAll(extraProperties(c));
                if (c.isLowVersion()) {
                    // SQLBot's legacy option uses TDS 7.0. jTDS supports this protocol without
                    // weakening the JVM-wide TLS policy used by all other integrations.
                    driver = "net.sourceforge.jtds.jdbc.Driver";
                    url = "jdbc:jtds:sqlserver://" + server + "/" + c.getDatabase();
                    p.setProperty("tds", "7.0");
                    p.setProperty("loginTimeout", String.valueOf(c.getTimeout()));
                    p.setProperty("socketTimeout", String.valueOf(c.getTimeout()));
                    p.setProperty("ssl", "off");
                    p.setProperty("useLOBs", "false");
                } else {
                    driver = "com.microsoft.sqlserver.jdbc.SQLServerDriver";
                    url = "jdbc:sqlserver://" + server;
                    p.setProperty("databaseName", c.getDatabase());
                    p.setProperty("loginTimeout", String.valueOf(c.getTimeout()));
                    p.setProperty("socketTimeout", String.valueOf(c.getTimeout() * 1000));
                    p.setProperty("encrypt", String.valueOf(c.isSsl()));
                    p.setProperty("trustServerCertificate", "false");
                }
            }
            case "ORACLE" -> {
                driver = "oracle.jdbc.OracleDriver";
                url = c.isSsl() ? "jdbc:oracle:thin:@tcps://" + server + "/" + c.getDatabase()
                        : "jdbc:oracle:thin:@//" + server + "/" + c.getDatabase();
                p.setProperty("oracle.net.CONNECT_TIMEOUT", "10000"); p.setProperty("oracle.jdbc.ReadTimeout", "30000");
                p.setProperty("oracle.net.ssl_server_dn_match", "true");
            }
            case "FILE" -> {
                driver = "org.h2.Driver";
                url = "jdbc:h2:file:" + filePath(c.getId()).toString().replace('\\', '/') + ";IFEXISTS=TRUE;DB_CLOSE_ON_EXIT=FALSE";
            }
            default -> throw new IllegalArgumentException("不支持的数据源类型");
        }
        return new ConnectionSettings(driver, url, p);
    }

    private Connection directConnection(ConnectionSettings settings) throws SQLException {
        try {
            Driver d = (Driver) Class.forName(settings.driver()).getDeclaredConstructor().newInstance();
            Connection connection = d.connect(settings.url(), settings.properties());
            if (connection == null) throw new SQLException("Driver rejected connection");
            return connection;
        } catch (SQLException e) { throw e; }
        catch (ReflectiveOperationException e) { throw new SQLException("Missing JDBC driver", e); }
    }

    private synchronized HikariDataSource sqlServerPool(Config c, ConnectionSettings settings) throws SQLException {
        long now = System.currentTimeMillis();
        var expired = pools.entrySet().iterator();
        while (expired.hasNext()) {
            var entry = expired.next();
            if (now - entry.getValue().accessedAt() > POOL_EXPIRY_MILLIS) {
                entry.getValue().datasource().close(); expired.remove();
            }
        }
        PoolKey key = new PoolKey(Objects.requireNonNullElse(c.getId(), ""), fingerprint(c, settings));
        PoolEntry existing = pools.get(key);
        if (existing != null) {
            pools.put(key, new PoolEntry(existing.datasource(), now));
            return existing.datasource();
        }
        // Unsaved edits may coexist with the currently saved connection. Saving/deleting the
        // datasource invalidates every fingerprint for its id; cancelled edits expire naturally.
        while (pools.size() >= MAX_POOLS) {
            var oldest = pools.entrySet().iterator();
            oldest.next().getValue().datasource().close(); oldest.remove();
        }
        HikariDataSource datasource = new HikariDataSource();
        datasource.setPoolName("AiAgentSqlServer-" + UUID.randomUUID().toString().substring(0, 8));
        datasource.setJdbcUrl(settings.url());
        datasource.setDriverClassName(settings.driver());
        datasource.setDataSourceProperties(settings.properties());
        datasource.setMaximumPoolSize(c.getPoolSize());
        datasource.setMinimumIdle(0);
        datasource.setConnectionTimeout(c.getTimeout() * 1000L);
        datasource.setValidationTimeout(Math.min(5000L, c.getTimeout() * 1000L));
        datasource.setIdleTimeout(60000);
        datasource.setMaxLifetime(POOL_EXPIRY_MILLIS);
        datasource.setInitializationFailTimeout(-1);
        // jTDS predates Connection.isValid; use a bounded, read-only validation statement.
        if (c.isLowVersion()) datasource.setConnectionTestQuery("SELECT 1");
        pools.put(key, new PoolEntry(datasource, now));
        return datasource;
    }

    private static String fingerprint(Config c, ConnectionSettings settings) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(settings.driver(), settings.url(), String.valueOf(c.getPoolSize()),
                    String.valueOf(c.getTimeout()))) updateDigest(digest, value);
            settings.properties().stringPropertyNames().stream().sorted().forEach(name -> {
                updateDigest(digest, name); updateDigest(digest, settings.properties().getProperty(name));
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }

    private static void updateDigest(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
    }

    public synchronized void invalidate(String id) {
        if (id == null) return;
        var entries = pools.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (id.equals(entry.getKey().id())) { entry.getValue().datasource().close(); entries.remove(); }
        }
    }

    @PreDestroy
    public synchronized void close() {
        pools.values().forEach(p -> p.datasource().close()); pools.clear();
    }

    /** Additional parameters never override the connection target, authentication or TLS policy. */
    static Properties extraProperties(Config c) {
        Properties result = new Properties();
        String value = c.getExtraJdbc();
        if (value == null || value.isBlank()) return result;
        if (value.length() > 2048) throw new IllegalArgumentException("额外连接配置最多 2048 字符");
        Set<String> seen = new HashSet<>();
        for (String part : value.split("[;&]", -1)) {
            String[] pair = part.strip().split("=", 2);
            if (pair.length != 2 || pair[0].isBlank() || pair[1].isBlank())
                throw new IllegalArgumentException("额外连接配置格式为 key=value，多项用分号或 & 分隔");
            String key = pair[0].strip().toLowerCase(Locale.ROOT), option = pair[1].strip();
            if (!seen.add(key) || option.chars().anyMatch(ch -> ch < 32 || ch == 127))
                throw new IllegalArgumentException("额外连接配置包含重复或无效参数");
            String property;
            switch (key) {
                case "applicationname", "appname" -> {
                    if (!option.matches("[\\p{L}\\p{N} _.()/-]{1,128}")) throw invalidExtra();
                    property = c.isLowVersion() ? "appName" : "applicationName";
                }
                case "sendstringparametersasunicode" -> {
                    if (!Set.of("true", "false").contains(option.toLowerCase(Locale.ROOT))) throw invalidExtra();
                    option = option.toLowerCase(Locale.ROOT); property = "sendStringParametersAsUnicode";
                }
                case "packetsize" -> {
                    if (!option.matches("[0-9]{3,5}") || Integer.parseInt(option) < 512 || Integer.parseInt(option) > 32767) throw invalidExtra();
                    property = "packetSize";
                }
                case "responsebuffering" -> {
                    if (c.isLowVersion() || !Set.of("adaptive", "full").contains(option)) throw invalidExtra();
                    property = "responseBuffering";
                }
                case "selectmethod" -> {
                    if (c.isLowVersion() || !Set.of("direct", "cursor").contains(option)) throw invalidExtra();
                    property = "selectMethod";
                }
                case "charset" -> {
                    if (!c.isLowVersion() || !Set.of("UTF-8", "GBK", "GB18030", "ISO-8859-1", "windows-1252").contains(option)) throw invalidExtra();
                    property = "charset";
                }
                default -> throw invalidExtra();
            }
            if (result.containsKey(property)) throw new IllegalArgumentException("额外连接配置包含重复参数");
            result.setProperty(property, option);
        }
        return result;
    }

    private static IllegalArgumentException invalidExtra() {
        return new IllegalArgumentException("额外连接配置参数不支持或值无效，请使用应用名称、Unicode、数据包等受支持的参数");
    }

    private static void validateSqlServerTls(Config c) {
        // jTDS only negotiates TLS with TDS 8.0; TDS 7.0 silently ignores its ssl property.
        if (c.isLowVersion() && c.isSsl())
            throw new IllegalArgumentException("兼容低版本不能同时启用 SSL / TLS，请关闭兼容低版本后使用加密连接");
    }

    public List<String> schemas(Config c) throws SQLException {
        try (Connection connection = open(c)) {
            SortedSet<String> schemas = new TreeSet<>();
            if ("SQLSERVER".equals(c.getType())) {
                try (Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(c.getTimeout());
                    try (ResultSet rows = statement.executeQuery("SELECT name FROM sys.schemas ORDER BY name")) {
                        while (rows.next()) { String name = rows.getString(1); if (safeIdentifier(name)) schemas.add(name); }
                    }
                }
            } else {
                try (ResultSet rows = connection.getMetaData().getSchemas()) {
                    while (rows.next()) { String name = rows.getString("TABLE_SCHEM"); if (safeSchema(name)) schemas.add(name); }
                }
            }
            return new ArrayList<>(schemas);
        }
    }

    private static boolean safeSchema(String name) { return name != null && name.matches("[\\p{L}\\p{N}_$]{1,128}"); }

    public List<Table> inspect(Config c) throws SQLException {
        try (Connection connection = open(c)) {
            DatabaseMetaData meta = connection.getMetaData();
            String catalog = Set.of("MYSQL", "SQLSERVER").contains(c.getType()) ? c.getDatabase() : null;
            String schema = "MYSQL".equals(c.getType()) ? null : schema(c);
            String currentCatalog = catalog == null ? connection.getCatalog() : catalog;
            if ("SQLSERVER".equals(c.getType())) return inspectSqlServer(c, connection, meta, catalog, schema);
            List<Table> tables = new ArrayList<>();
            try (ResultSet rows = meta.getTables(catalog, escaped(meta, schema), "%", new String[]{"TABLE", "VIEW"})) {
                while (rows.next()) {
                    if (tables.size() >= 500) throw new IllegalArgumentException("当前库超过 500 张表，请缩小 Schema 范围");
                    String name = rows.getString("TABLE_NAME");
                    if (!safeIdentifier(name)) continue;
                    Table table = new Table(); table.setName(name); table.setComment(trim(rows.getString("REMARKS")));
                    try (ResultSet columns = meta.getColumns(catalog, escaped(meta, schema), escaped(meta, name), "%")) {
                        while (columns.next()) {
                            if (table.getColumns().size() >= 256) throw new IllegalArgumentException("表字段超过 256 列，请缩小查询视图");
                            Column column = new Column(); column.setName(columns.getString("COLUMN_NAME"));
                            column.setType(columns.getString("TYPE_NAME")); column.setComment(trim(columns.getString("REMARKS")));
                            table.getColumns().add(column);
                        }
                    }
                    if (!table.getColumns().isEmpty()) tables.add(table);
                }
            }
            tables.sort(Comparator.comparing(Table::getName));
            for (Table table : tables) {
                try (ResultSet keys = meta.getImportedKeys(catalog, schema, table.getName())) {
                    while (keys.next() && table.getRelations().size() < 100) {
                        String target = keys.getString("PKTABLE_NAME");
                        String targetCatalog = keys.getString("PKTABLE_CAT");
                        if (currentCatalog != null && targetCatalog != null && !java.util.Objects.equals(currentCatalog, targetCatalog)
                                || !java.util.Objects.equals(schema, keys.getString("PKTABLE_SCHEM"))
                                || tables.stream().noneMatch(t -> t.getName().equals(target))) continue;
                        var relation = new cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Relation();
                        relation.setSourceTable(table.getName()); relation.setSourceColumn(keys.getString("FKCOLUMN_NAME"));
                        relation.setTargetTable(target); relation.setTargetColumn(keys.getString("PKCOLUMN_NAME"));
                        table.getRelations().add(relation);
                    }
                } catch (java.sql.SQLFeatureNotSupportedException ignored) {
                    // Some views/drivers do not expose foreign keys; manual relationships remain available.
                }
            }
            return tables;
        }
    }

    private List<Table> inspectSqlServer(Config c, Connection connection, DatabaseMetaData meta,
                                         String catalog, String schema) throws SQLException {
        Map<String, Table> tables = new TreeMap<>();
        try (ResultSet rows = meta.getTables(catalog, escaped(meta, schema), "%", new String[]{"TABLE", "VIEW"})) {
            while (rows.next()) {
                String name = rows.getString("TABLE_NAME");
                if (!safeIdentifier(name)) continue;
                if (tables.size() >= MAX_SQLSERVER_TABLES)
                    throw new IllegalArgumentException("当前 Schema 超过 5000 张表，请选择范围更小的 Schema 或创建查询视图");
                Table table = new Table(); table.setName(name); table.setComment(trim(rows.getString("REMARKS")));
                tables.put(name, table);
            }
        }
        // One metadata request for the chosen schema, instead of a network round trip per table.
        try (ResultSet columns = meta.getColumns(catalog, escaped(meta, schema), "%", "%")) {
            while (columns.next()) {
                Table table = tables.get(columns.getString("TABLE_NAME"));
                if (table == null) continue;
                if (table.getColumns().size() >= 256)
                    throw new IllegalArgumentException("表字段超过 256 列，请缩小查询视图");
                Column column = new Column(); column.setName(columns.getString("COLUMN_NAME"));
                column.setType(columns.getString("TYPE_NAME")); column.setComment(trim(columns.getString("REMARKS")));
                table.getColumns().add(column);
            }
        }
        tables.values().removeIf(table -> table.getColumns().isEmpty());
        // sys catalogs stay within the connected database. Both ends must belong to the selected schema.
        String foreignKeys = "SELECT st.name AS source_table, sc.name AS source_column, "
                + "tt.name AS target_table, tc.name AS target_column "
                + "FROM sys.foreign_key_columns fk "
                + "JOIN sys.tables st ON st.object_id = fk.parent_object_id "
                + "JOIN sys.columns sc ON sc.object_id = fk.parent_object_id AND sc.column_id = fk.parent_column_id "
                + "JOIN sys.tables tt ON tt.object_id = fk.referenced_object_id "
                + "JOIN sys.columns tc ON tc.object_id = fk.referenced_object_id AND tc.column_id = fk.referenced_column_id "
                + "WHERE st.schema_id = SCHEMA_ID(?) AND tt.schema_id = SCHEMA_ID(?) "
                + "ORDER BY st.name, fk.constraint_object_id, fk.constraint_column_id";
        try (PreparedStatement statement = connection.prepareStatement(foreignKeys)) {
            statement.setString(1, schema); statement.setString(2, schema); statement.setQueryTimeout(c.getTimeout());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Table source = tables.get(rows.getString("source_table"));
                    String target = rows.getString("target_table");
                    if (source == null || !tables.containsKey(target) || source.getRelations().size() >= 100) continue;
                    var relation = new cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Relation();
                    relation.setSourceTable(source.getName()); relation.setSourceColumn(rows.getString("source_column"));
                    relation.setTargetTable(target); relation.setTargetColumn(rows.getString("target_column"));
                    source.getRelations().add(relation);
                }
            }
        }
        return new ArrayList<>(tables.values());
    }

    static boolean safeIdentifier(String name) { return name != null && name.matches("[\\p{L}\\p{N}_$ -]{1,128}"); }
    private static String trim(String value) { return value == null ? "" : value.substring(0, Math.min(value.length(), 400)); }
    private static String escaped(DatabaseMetaData m, String s) throws SQLException {
        if (s == null) return null;
        String escape = m.getSearchStringEscape();
        return s.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }
}
