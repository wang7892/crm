package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.crm.aiagent.dto.datasource.AiAgentDatasource.Config;
import org.h2.jdbc.JdbcConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiAgentSqlServerDatasourceTest {
    @TempDir Path root;

    private Config config() {
        Config config = AiAgentDatasourceTest.database("SQLSERVER");
        config.setPort(1433); config.setSchema("erp_schema"); config.setPassword("secret");
        return config;
    }

    @Test void existingJsonGetsSqlBotDefaultsAndNormalDriverUsesConfiguredTimeout() {
        Config c = JSON.parseObject("{\"name\":\"DB\",\"type\":\"SQLSERVER\"}", Config.class);
        assertThat(c.getTimeout()).isEqualTo(30); assertThat(c.getPoolSize()).isEqualTo(5);
        assertThat(c.isLowVersion()).isFalse();
        c = config(); c.setTimeout(47);
        var settings = new AiAgentDatasourceConnections(root.toString()).connectionSettings(c);
        assertThat(settings.driver()).isEqualTo("com.microsoft.sqlserver.jdbc.SQLServerDriver");
        assertThat(settings.url()).isEqualTo("jdbc:sqlserver://localhost:1433");
        assertThat(settings.properties()).containsEntry("loginTimeout", "47").containsEntry("socketTimeout", "47000")
                .containsEntry("encrypt", "false").containsEntry("trustServerCertificate", "false");
    }

    @Test void legacyModeUsesTds70AndRejectsTlsWhichJtdsWouldSilentlyIgnore() throws Exception {
        String disabled = java.security.Security.getProperty("jdk.tls.disabledAlgorithms");
        Config c = config(); c.setLowVersion(true); c.setTimeout(12);
        var connections = new AiAgentDatasourceConnections(root.toString());
        var settings = connections.connectionSettings(c);
        assertThat(Class.forName(settings.driver()).getDeclaredConstructor().newInstance()).isInstanceOf(Driver.class);
        assertThat(settings.url()).isEqualTo("jdbc:jtds:sqlserver://localhost:1433/sales");
        assertThat(settings.properties()).containsEntry("tds", "7.0").containsEntry("loginTimeout", "12")
                .containsEntry("socketTimeout", "12").containsEntry("ssl", "off").containsEntry("useLOBs", "false");
        c.setSsl(true);
        assertThatThrownBy(() -> AiAgentDatasourceConnections.validate(c)).hasMessageContaining("不能同时启用 SSL / TLS");
        assertThatThrownBy(() -> connections.connectionSettings(c)).hasMessageContaining("不能同时启用 SSL / TLS");
        assertThatThrownBy(() -> connections.open(c)).hasMessageContaining("不能同时启用 SSL / TLS");
        assertThat(java.security.Security.getProperty("jdk.tls.disabledAlgorithms")).isEqualTo(disabled);
    }

    @Test void extraParametersAreParsedWithoutAllowingAuthenticationTargetOrSecurityOverrides() {
        Config c = config(); c.setExtraJdbc("applicationName=CRM Reader;sendStringParametersAsUnicode=false&packetSize=4096");
        var properties = AiAgentDatasourceConnections.extraProperties(c);
        assertThat(properties).containsEntry("applicationName", "CRM Reader")
                .containsEntry("sendStringParametersAsUnicode", "false").containsEntry("packetSize", "4096");
        c.setLowVersion(true);
        assertThat(AiAgentDatasourceConnections.extraProperties(c)).containsEntry("appName", "CRM Reader");
        for (String bad : List.of("password=leak", "user=admin", "databaseName=other", "serverName=evil", "encrypt=false",
                "trustServerCertificate=true", "socketTimeout=0", "tds=8.0", "socketFactoryClass=evil.Class",
                "applicationName=ok&appName=duplicate", "packetSize=999999999999", "appName=x&", "responseBuffering=full")) {
            c.setExtraJdbc(bad);
            assertThatThrownBy(() -> AiAgentDatasourceConnections.validate(c)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("leak").hasMessageNotContaining("evil");
        }
        c.setExtraJdbc(null); c.setTimeout(0);
        assertThatThrownBy(() -> AiAgentDatasourceConnections.validate(c)).hasMessageContaining("连接超时");
        c.setTimeout(30); c.setPoolSize(51);
        assertThatThrownBy(() -> AiAgentDatasourceConnections.validate(c)).hasMessageContaining("连接池");
    }

    @Test void poolReusesPhysicalConnectionEnforcesSizeAndKeepsUnsavedChangesUntilInvalidation() throws Exception {
        Config c = config(); c.setId("source"); c.setPoolSize(1); c.setTimeout(1);
        String url = "jdbc:h2:mem:pooled_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        var connections = new AiAgentDatasourceConnections(root.toString()) {
            @Override ConnectionSettings connectionSettings(Config config) {
                Properties properties = new Properties(); properties.setProperty("user", "sa");
                return new ConnectionSettings("org.h2.Driver", url, properties);
            }
        };
        try {
            JdbcConnection physical;
            try (Connection first = connections.open(c)) {
                physical = first.unwrap(JdbcConnection.class);
                assertThatThrownBy(() -> connections.open(c)).isInstanceOf(SQLTransientConnectionException.class);
            }
            try (Connection reused = connections.open(c)) {
                assertThat(reused.unwrap(JdbcConnection.class)).isSameAs(physical);
            }
            c.setPoolSize(2);
            JdbcConnection draftPhysical;
            try (Connection changed = connections.open(c)) {
                assertThat(changed.unwrap(JdbcConnection.class)).isNotSameAs(physical);
                assertThat(physical.isClosed()).isFalse();
                draftPhysical = changed.unwrap(JdbcConnection.class);
            }
            connections.invalidate(c.getId());
            assertThat(physical.isClosed()).isTrue();
            assertThat(draftPhysical.isClosed()).isTrue();
            try (Connection recreated = connections.open(c)) {
                assertThat(recreated.unwrap(JdbcConnection.class)).isNotSameAs(physical);
            }
        } finally { connections.close(); }
    }

    @Test void schemasAreFetchedBeforeTableInspectionAndUnsafeNamesAreExcluded() throws Exception {
        var connection = mock(Connection.class); var statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        var schemaRows = rows(List.of(Map.of("name", "sales"), Map.of("name", "dbo"), Map.of("name", "bad;name")));
        when(statement.executeQuery("SELECT name FROM sys.schemas ORDER BY name"))
                .thenReturn(schemaRows);
        var inspector = inspector(connection);
        Config c = config(); c.setSchema(null);
        assertThat(inspector.schemas(c)).containsExactly("dbo", "sales");
        verify(statement).setQueryTimeout(30); verify(connection).close();
        verify(connection, never()).getMetaData();
    }

    @Test void sqlServerInspectsMoreThan500TablesWithOneColumnFetchAndEscapedSchema() throws Exception {
        var connection = mock(Connection.class); var metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata); when(metadata.getSearchStringEscape()).thenReturn("\\");
        List<Map<String,String>> tables = new ArrayList<>(), columns = new ArrayList<>();
        for (int i = 0; i < 501; i++) {
            String table = "table_" + i;
            tables.add(Map.of("TABLE_NAME", table, "REMARKS", "table"));
            columns.add(Map.of("TABLE_NAME", table, "COLUMN_NAME", "id", "TYPE_NAME", "INT", "REMARKS", "field"));
        }
        var tableRows = rows(tables); var columnRows = rows(columns); var keyRows = rows(List.of());
        when(metadata.getTables(eq("sales"), eq("erp\\_schema"), eq("%"), any())).thenReturn(tableRows);
        when(metadata.getColumns("sales", "erp\\_schema", "%", "%")).thenReturn(columnRows);
        var keys = mock(PreparedStatement.class); when(connection.prepareStatement(anyString())).thenReturn(keys);
        when(keys.executeQuery()).thenReturn(keyRows);
        var result = inspector(connection).inspect(config());
        assertThat(result).hasSize(501); assertThat(result).allSatisfy(t -> assertThat(t.getColumns()).hasSize(1));
        verify(metadata, times(1)).getColumns("sales", "erp\\_schema", "%", "%");
        verify(keys).setString(1, "erp_schema"); verify(keys).setString(2, "erp_schema");
        verify(keys).setQueryTimeout(30);
    }

    @Test void excessiveTableCountFailsExplicitlyRatherThanReturningPartialMetadata() throws Exception {
        var connection = mock(Connection.class); var metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata); when(metadata.getSearchStringEscape()).thenReturn("\\");
        var tables = new ArrayList<Map<String,String>>();
        for (int i = 0; i < 5001; i++) tables.add(Map.of("TABLE_NAME", "table_" + i));
        var tableRows = rows(tables);
        when(metadata.getTables(any(), any(), any(), any())).thenReturn(tableRows);
        assertThatThrownBy(() -> inspector(connection).inspect(config())).hasMessageContaining("超过 5000");
        verify(metadata, never()).getColumns(any(), any(), any(), any()); verify(connection).close();
    }

    private AiAgentDatasourceConnections inspector(Connection connection) {
        return new AiAgentDatasourceConnections(root.toString()) {
            @Override public Connection open(Config config) { return connection; }
        };
    }

    private static ResultSet rows(List<Map<String,String>> rows) throws SQLException {
        ResultSet result = mock(ResultSet.class); AtomicInteger index = new AtomicInteger(-1);
        when(result.next()).thenAnswer(call -> index.incrementAndGet() < rows.size());
        when(result.getString(anyString())).thenAnswer(call -> rows.get(index.get()).get(call.getArgument(0)));
        when(result.getString(1)).thenAnswer(call -> rows.get(index.get()).get("name"));
        return result;
    }
}
