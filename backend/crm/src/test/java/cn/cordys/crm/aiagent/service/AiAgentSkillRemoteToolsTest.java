package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties.Tool;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties.Type;
import cn.cordys.crm.aiagent.dto.AiAgentContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class AiAgentSkillRemoteToolsTest {
    private final AiAgentSkillRemoteProperties properties = new AiAgentSkillRemoteProperties();
    private final AiAgentRequestCancellationService cancellation = new AiAgentRequestCancellationService();
    private final AiAgentSkillRemoteTools tools = new AiAgentSkillRemoteTools(properties, cancellation);
    private final AiAgentContext context = new AiAgentContext();
    private final Tool tool = new Tool();
    private HttpServer server;

    @BeforeEach
    void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        tool.setType(Type.GET);
        tool.setName("fx-rate");
        tool.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rates");
        tool.setDescription("参考汇率");
        tool.setReadOnly(true);
        tool.setOrganizationId("100001");
        tool.setDatasourceIds(List.of("CRM"));
        tool.setBearerToken("private-test-token");
        properties.setEnabled(true);
        properties.setTools(List.of(tool));
        context.setOrganizationId("100001");
        context.setUserId("u1");
        context.setQueryQuestion("客户王先生的订单");
        context.setAnalysisData(Map.of("private", 123));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void bindsStringChoicesFromPropertiesAndDefaultsToDisabled() {
        var source = new MapConfigurationPropertySource(Map.of(
                "crm.ai-agent.skills.remote.tools[0].type", "GET",
                "crm.ai-agent.skills.remote.tools[0].datasource-ids", "CRM,d1",
                "crm.ai-agent.skills.remote.tools[0].read-only", "true",
                "crm.ai-agent.skills.remote.tools[0].arguments.currency", "USD,EUR"));
        var bound = new Binder(source).bind("crm.ai-agent.skills.remote", AiAgentSkillRemoteProperties.class).get();
        assertFalse(bound.isEnabled());
        Tool definition = bound.getTools().getFirst();
        assertTrue(definition.isReadOnly());
        assertEquals(List.of("CRM", "d1"), definition.getDatasourceIds());
        assertEquals(Map.of("currency", List.of("USD", "EUR")), definition.getArguments());
    }

    @Test
    void enforcesScopeDuringDiscoveryAndAgainAtInvocation() {
        tool.setUserIds(List.of("u1"));
        assertEquals(Set.of("fx-rate"), tools.catalog(context).keySet());
        properties.setEnabled(false);
        assertDenied();
        properties.setEnabled(true);
        context.setOrganizationId("another-org");
        assertDenied();
        context.setOrganizationId("100001");
        context.setDatasourceId("separate-data");
        assertDenied();
        context.setDatasourceId(null);
        context.setUserId("u2");
        assertDenied();
        context.setUserId("u1");
        tool.setReadOnly(false);
        assertDenied();
        tool.setReadOnly(true);
        properties.setTools(List.of(tool, tool));
        assertDenied();
        properties.setTools(List.of(tool));
        for (String invalid : List.of("file:///tmp/test", "http://example.org", "https://guest@example.org",
                "https://example.org/?q=123", "https://example.org/#dest")) {
            tool.setUrl(invalid);
            assertDenied();
        }
    }

    private void assertDenied() {
        assertTrue(tools.catalog(context).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
    }

    @Test
    void getSendsOnlyEnumeratedArgumentsAndNeverFollowsRedirects() {
        var requests = new CopyOnWriteArrayList<String>();
        tool.setArguments(Map.of("currency", List.of("USD", "HKD")));
        server.createContext("/rates", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("Authorization") + " "
                    + exchange.getRequestBody().readAllBytes().length);
            if (requests.size() == 1) {
                reply(exchange, 200, "application/json", "{\"rate\":7.4}");
            } else {
                exchange.getResponseHeaders().set("Location", "/private");
                reply(exchange, 302, "text/plain", "private-test-token");
            }
        });
        server.createContext("/private", exchange -> {
            requests.add("redirect");
            reply(exchange, 200, "text/plain", "secret");
        });
        var catalog = tools.catalog(context).get("fx-rate");
        assertTrue(catalog.contains("USD"));
        assertFalse(catalog.contains("private-test-token"));
        assertFalse(catalog.contains("127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of("currency", "客户王先生")));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of("currency", List.of("USD"))));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate",
                Map.of("currency", "USD", "url", "https://example.org")));
        assertTrue(requests.isEmpty());
        assertEquals("{\"rate\":7.4}", tools.call(context, "fx-rate", Map.of("currency", "USD")));
        assertEquals("GET /rates?currency=USD Bearer private-test-token 0", requests.getFirst());
        var failure = assertThrows(IllegalArgumentException.class,
                () -> tools.call(context, "fx-rate", Map.of("currency", "HKD")));
        assertFalse(failure.getMessage().contains("private-test-token"));
        assertNull(failure.getCause());
        assertEquals(2, requests.size());
    }

    @Test
    void limitsPayloadAndSuppressesReflectedCredential() {
        var count = new AtomicInteger();
        server.createContext("/rates", exchange -> reply(exchange, 200, "text/plain", switch (count.incrementAndGet()) {
            case 1 -> "x".repeat(4600);
            case 2 -> "x".repeat(65_537);
            default -> "Bearer private-test-token";
        }));
        String limited = tools.call(context, "fx-rate", Map.of());
        assertEquals(4000, limited.length());
        assertTrue(limited.endsWith("（结果已截断）"));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
    }

    @Test
    void initializesMcpAndReadsOnlyTheMatchingEventUsingServerSessionAndVersion() {
        tool.setType(Type.MCP);
        tool.setMcpTool("rates.lookup");
        tool.setArguments(Map.of("currency", List.of("USD")));
        var requests = new CopyOnWriteArrayList<String>();
        var sessions = new CopyOnWriteArrayList<String>();
        server.createContext("/rates", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            sessions.add(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("Mcp-Session-Id")
                    + " " + exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
            switch (requests.size()) {
                case 1 -> {
                    exchange.getResponseHeaders().add("Mcp-Session-Id", "session1");
                    reply(exchange, 200, "application/json", """
                            {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}}
                            """);
                }
                case 2 -> reply(exchange, 202, "text/plain", "");
                default -> reply(exchange, 200, "text/event-stream; charset=utf-8", """
                        : ping

                        data: {"jsonrpc":"2.0","method":"notifications/progress"}

                        event: message
                        data: {"jsonrpc":"2.0","id":2,"result":{"content":[
                        data: {"type":"text","text":"汇率 7.4"},{"type":"image","data":"skipped"}]}}

                        """);
            }
        });
        assertEquals("汇率 7.4", tools.call(context, "fx-rate", Map.of("currency", "USD")));
        assertEquals(List.of("POST null null", "POST session1 2025-06-18", "POST session1 2025-06-18"), sessions);
        assertEquals("initialize", JSON.parseToMap(requests.getFirst()).get("method"));
        var notice = JSON.parseToMap(requests.get(1));
        assertEquals("notifications/initialized", notice.get("method"));
        assertFalse(notice.containsKey("id"));
        assertEquals(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                "params", Map.of("name", "rates.lookup", "arguments", Map.of("currency", "USD"))),
                JSON.parseToMap(requests.getLast()));
        assertFalse(requests.toString().contains("客户"));
        assertFalse(requests.toString().contains("private"));
    }

    @Test
    void acceptsStructuredMcpResultAndRejectsFlaggedToolFailure() {
        tool.setType(Type.MCP);
        tool.setMcpTool("rates.lookup");
        var calls = new AtomicInteger();
        server.createContext("/rates", exchange -> {
            var method = JSON.parseToMap(new String(exchange.getRequestBody().readAllBytes(), UTF_8)).get("method");
            switch (method.toString()) {
                case "initialize" -> reply(exchange, 200, "application/json", """
                        {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}}}}
                        """);
                case "notifications/initialized" -> reply(exchange, 202, "text/plain", "");
                default -> reply(exchange, 200, "application/json", """
                        {"jsonrpc":"2.0","id":2,"result":{"isError":%s,"structuredContent":{"rate":7.4}}}
                        """.formatted(calls.getAndIncrement() > 0));
            }
        });
        assertEquals("{\"rate\":7.4}", tools.call(context, "fx-rate", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
        assertEquals(2, calls.get());
    }

    @Test
    void rejectsMcpErrorsWithoutExposingServerMessage() {
        tool.setType(Type.MCP);
        tool.setMcpTool("rates.lookup");
        server.createContext("/rates", exchange -> reply(exchange, 200, "application/json",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":123,\"message\":\"private info\"}}"));
        var error = assertThrows(IllegalArgumentException.class, () -> tools.call(context, "fx-rate", Map.of()));
        assertFalse(error.getMessage().contains("private"));
        assertNull(error.getCause());
    }

    @Test
    void cancellationClosesPendingBody() throws Exception {
        var waiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/rates", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("partial".getBytes(UTF_8));
            exchange.getResponseBody().flush();
            waiting.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        var task = new FutureTask<>(() -> {
            cancellation.register("request", "u1");
            try {
                return tools.call(context, "fx-rate", Map.of());
            } finally {
                cancellation.unregister("request");
            }
        });
        Thread.startVirtualThread(task);
        try {
            assertTrue(waiting.await(3, TimeUnit.SECONDS));
            assertTrue(cancellation.cancel("request", "u1"));
            var error = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS));
            assertInstanceOf(AiAgentRequestCancelledException.class, error.getCause());
        } finally {
            release.countDown();
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, String body) throws IOException {
        try (exchange) {
            var data = body.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(status, data.length == 0 ? -1 : data.length);
            exchange.getResponseBody().write(data);
        }
    }
}
