package cn.cordys.crm.aiagent.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Only the server administrator can register destinations and allowed outbound values. */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "crm.ai-agent.skills.remote", ignoreUnknownFields = false)
public class AiAgentSkillRemoteProperties {
    private boolean enabled;
    private List<Tool> tools = List.of();

    public enum Type { GET, MCP }

    @Getter
    @Setter
    public static class Tool {
        private String name;
        private String description;
        private String organizationId;
        private List<String> datasourceIds = List.of();
        private List<String> userIds = List.of();
        private Type type;
        private String url;
        private String bearerToken;
        private String mcpTool;
        private boolean readOnly;
        private Map<String, List<String>> arguments = Map.of();
    }
}
