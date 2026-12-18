package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties.Tool;
import cn.cordys.crm.aiagent.config.AiAgentSkillRemoteProperties.Type;
import cn.cordys.crm.aiagent.dto.AiAgentContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.apache.commons.io.input.BoundedInputStream;
import org.springframework.stereotype.Service;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** Read-only, server-registered tools. Neither the model nor SKILL.md can supply a destination or free text. */
@Service
public class AiAgentSkillRemoteTools {
    private static final int MAX_BYTES = 65_536;
    private static final int MAX_CHARS = 4_000;
    private static final String TRUNCATED = "…（结果已截断）";
    private static final String PROTOCOL = "2025-11-25";
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final AiAgentSkillRemoteProperties properties;
    private final AiAgentRequestCancellationService cancellation;

    public AiAgentSkillRemoteTools(AiAgentSkillRemoteProperties properties, AiAgentRequestCancellationService cancellation) {
        this.properties = properties;
        this.cancellation = cancellation;
    }

    public Map<String, String> catalog(AiAgentContext context) {
        var descriptions = new LinkedHashMap<String, String>();
        authorized(context).forEach((name, tool) -> descriptions.put(name, tool.getDescription()
                + "。参数均必填，值只能从以下字符串中选择：" + JSON.toJSONString(tool.getArguments())));
        return descriptions;
    }

    private Map<String, Tool> authorized(AiAgentContext context) {
        if (!properties.isEnabled() || context.getUserId() == null || context.getUserId().isBlank()) return Map.of();
        String source = context.getDatasourceId();
        if (source == null || source.isBlank()) source = AiAgentQueryKnowledgeService.CRM;
        var tools = new LinkedHashMap<String, Tool>();
        var duplicates = new HashSet<String>();
        for (Tool tool : properties.getTools()) {
            if (tool == null || !valid(tool) || !tool.getOrganizationId().equals(context.getOrganizationId())
                    || !tool.getDatasourceIds().contains(source)
                    || !tool.getUserIds().isEmpty() && !tool.getUserIds().contains(context.getUserId())) continue;
            if (tools.putIfAbsent(tool.getName(), tool) != null) duplicates.add(tool.getName());
        }
        duplicates.forEach(tools::remove);
        return tools;
    }

    private static boolean valid(Tool tool) {
        if (!tool.isReadOnly() || tool.getType() == null || tool.getName() == null
                || !tool.getName().matches("[a-z][a-z0-9_-]{0,63}")
                || tool.getDescription() == null || tool.getDescription().isBlank() || tool.getDescription().length() > 512
                || tool.getOrganizationId() == null || tool.getOrganizationId().isBlank() || tool.getUrl() == null
                || tool.getArguments().size() > 8 || JSON.toJSONString(tool.getArguments()).length() > 1024) return false;
        if (tool.getType() == Type.MCP && (tool.getMcpTool() == null
                || !tool.getMcpTool().matches("[a-zA-Z0-9_.-]{1,128}"))) return false;
        for (var entry : tool.getArguments().entrySet()) {
            if (!entry.getKey().matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}") || entry.getValue().isEmpty()
                    || entry.getValue().stream().anyMatch(value -> value == null
                    || !value.matches("[\\p{L}\\p{N} _.+-]{1,64}") || value.isBlank())) return false;
        }
        try {
            URI url = URI.create(tool.getUrl());
            // Allow cleartext only for a local adapter. Never derive a path or authority from arguments.
            return url.getHost() != null && url.getUserInfo() == null && url.getRawQuery() == null
                    && url.getFragment() == null && ("https".equals(url.getScheme())
                    || "http".equals(url.getScheme()) && Set.of("127.0.0.1", "[::1]").contains(url.getHost()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public String call(AiAgentContext context, String name, Map<String, Object> arguments) {
        cancellation.throwIfCancellationRequested();
        Tool tool = name == null ? null : authorized(context).get(name);
        if (tool == null) throw new IllegalArgumentException("当前没有可用的该外部工具。");
        if (arguments == null || !arguments.keySet().equals(tool.getArguments().keySet()))
            throw new IllegalArgumentException("外部工具参数与登记不符。");
        var values = new LinkedHashMap<String, String>();
        tool.getArguments().forEach((key, allowed) -> {
            if (!(arguments.get(key) instanceof String value) || !allowed.contains(value))
                throw new IllegalArgumentException("外部工具仅接受已登记的参数值。");
            values.put(key, value);
        });

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        try {
            String result;
            if (tool.getType() == Type.GET) {
                var query = new StringJoiner("&", "?", "").setEmptyValue("");
                values.forEach((key, value) -> query.add(key + "=" + URLEncoder.encode(value, UTF_8)));
                var request = HttpRequest.newBuilder(URI.create(tool.getUrl() + query)).GET()
                        .header("Accept", "application/json, text/plain");
                result = send(tool, request, deadline, null).body();
            } else {
                result = mcp(tool, values, deadline);
            }
            if (result.isBlank() || tool.getBearerToken() != null && !tool.getBearerToken().isBlank()
                    && result.contains(tool.getBearerToken())) throw new IOException();
            if (result.length() <= MAX_CHARS) return result;
            int end = MAX_CHARS - TRUNCATED.length();
            if (Character.isHighSurrogate(result.charAt(end - 1))) end--;
            return result.substring(0, end) + TRUNCATED;
        } catch (AiAgentRequestCancelledException cancelled) {
            throw cancelled;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AiAgentRequestCancelledException();
        } catch (IOException | ExecutionException | TimeoutException | RuntimeException failed) {
            cancellation.throwIfCancellationRequested();
            // Do not log or propagate response, URL, authorization, arguments or MCP errors.
            throw new IllegalArgumentException("外部工具调用失败、超时或返回内容不符合要求。");
        }
    }

    private String mcp(Tool tool, Map<String, String> arguments, long deadline)
            throws IOException, ExecutionException, TimeoutException, InterruptedException {
        var init = rpc(tool, deadline, null, null, 1, "initialize", Map.of("protocolVersion", PROTOCOL,
                "capabilities", Map.of(), "clientInfo", Map.of("name", "CordysCRM", "version", "1.6")));
        JsonNode server = rpcResult(init.body(), 1);
        String version = server.path("protocolVersion").asText();
        if (!Set.of(PROTOCOL, "2025-06-18", "2025-03-26").contains(version)
                || !server.path("capabilities").path("tools").isObject()) throw new IOException();
        String session = init.session();
        if (session != null && !session.matches("[!-~]{1,512}")) throw new IOException();
        rpc(tool, deadline, version, session, null, "notifications/initialized", Map.of());
        var response = rpc(tool, deadline, version, session, 2, "tools/call",
                Map.of("name", tool.getMcpTool(), "arguments", arguments));
        JsonNode result = rpcResult(response.body(), 2);
        if (result.path("isError").asBoolean()) throw new IOException();
        if (result.path("structuredContent").isObject()) return result.get("structuredContent").toString();
        var text = new StringJoiner("\n");
        for (var block : result.path("content")) {
            if ("text".equals(block.path("type").asText()) && block.path("text").isTextual())
                text.add(block.get("text").asText());
        }
        return text.toString();
    }

    private Reply rpc(Tool tool, long deadline, String version, String session, Integer id,
                      String method, Map<String, ?> params)
            throws IOException, ExecutionException, TimeoutException, InterruptedException {
        var message = new LinkedHashMap<String, Object>();
        message.put("jsonrpc", "2.0");
        if (id != null) message.put("id", id);
        message.put("method", method);
        message.put("params", params);
        var request = HttpRequest.newBuilder(URI.create(tool.getUrl()))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(message)));
        if (session != null) request.header("Mcp-Session-Id", session);
        if (version != null) request.header("MCP-Protocol-Version", version);
        return send(tool, request, deadline, id);
    }

    private static JsonNode rpcResult(String body, int id) throws IOException {
        JsonNode reply = MAPPER.readTree(body);
        if (!"2.0".equals(reply.path("jsonrpc").asText()) || !reply.path("id").isInt()
                || reply.get("id").asInt() != id || reply.has("error") || !reply.path("result").isObject())
            throw new IOException();
        return reply.get("result");
    }

    private record Reply(String body, String session) { }

    private Reply send(Tool tool, HttpRequest.Builder request, long deadline, Integer rpcId)
            throws IOException, ExecutionException, TimeoutException, InterruptedException {
        cancellation.throwIfCancellationRequested();
        if (tool.getBearerToken() != null && !tool.getBearerToken().isBlank())
            request.header("Authorization", "Bearer " + tool.getBearerToken());
        request.timeout(Duration.ofNanos(deadline - System.nanoTime()));
        var future = cancellation.trackLlmRequest(client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream()));
        HttpResponse<InputStream> response;
        try {
            response = future.get(deadline - System.nanoTime(), NANOSECONDS);
        } finally {
            if (!future.isDone()) future.cancel(true);
            cancellation.clearLlmRequest(future);
        }
        // HTTP timeouts only guard response headers with ofInputStream. Bound stalled bodies and SSE streams too.
        try (InputStream body = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IOException();
            if (tool.getType() == Type.MCP && rpcId == null) return new Reply("", null);
            cancellation.trackStream(body);
            var read = new FutureTask<>(() -> readBody(response, rpcId));
            Thread.startVirtualThread(read);
            try {
                String text = read.get(deadline - System.nanoTime(), NANOSECONDS);
                cancellation.throwIfCancellationRequested();
                return new Reply(text, response.headers().firstValue("Mcp-Session-Id").orElse(null));
            } finally {
                read.cancel(true);
                cancellation.clearStream(body);
            }
        }
    }

    private static String readBody(HttpResponse<InputStream> response, Integer rpcId) throws IOException {
        String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
        if (rpcId == null || !"text/event-stream".equalsIgnoreCase(type)) {
            byte[] bytes = response.body().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException();
            return UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        }
        // A server can emit progress before the RPC response and may keep the stream open afterwards.
        var bounded = BoundedInputStream.builder().setInputStream(response.body()).setMaxCount(MAX_BYTES).get();
        var reader = new BufferedReader(new InputStreamReader(bounded, UTF_8));
        var data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) data.append(line.substring(5).stripLeading()).append('\n');
            if (line.isEmpty() && !data.isEmpty()) {
                if (MAPPER.readTree(data.toString()).path("id").asInt() == rpcId) return data.toString();
                data.setLength(0);
            }
        }
        throw new IOException();
    }
}
