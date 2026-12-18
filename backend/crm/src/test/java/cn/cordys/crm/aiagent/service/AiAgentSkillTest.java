package cn.cordys.crm.aiagent.service;

import cn.cordys.crm.aiagent.dto.AiAgentContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class AiAgentSkillTest {
    private final AiAgentSkill orders = AiAgentSkill.parse("""
            ---
            name: orders
            description: >
              统计有效订单
            metadata:
              triggers: "订单金额,订单总数"
            ---
            只用已确认状态。
            """);

    private String resolve(String question, AiAgentSkill... skills) {
        var context = new AiAgentContext();
        context.setQueryQuestion(question);
        AiAgentSkill.apply(AiAgentSkill.fallback(List.of(skills), AiAgentSkill.invocation(question)), context, "匹配");
        return context.getSkillPrompt();
    }

    @Test void standardMarkdownAlsoSupportsBomCrLfAndExplicitCommands() {
        var sales = AiAgentSkill.parse("\uFEFF---\r\nname: sales\r\ndescription: 用于销售趋势分析\r\n---\r\n按月汇总。");
        assertThat(resolve("今年销售趋势怎么样", sales)).contains("按月汇总");
        assertThat(resolve("订单金额", sales, orders)).contains("已确认状态").doesNotContain("按月汇总");
        assertThat(resolve("$sales 订单金额", sales, orders)).contains("按月汇总").doesNotContain("已确认状态");
        assertThat(resolve("/orders 其他问题", sales, orders)).contains("已确认状态");
        assertThat(resolve("客户数", sales, orders)).isEmpty();
        assertThat(AiAgentSkill.question(" $orders   订单金额")).isEqualTo("订单金额");
        assertThat(AiAgentSkill.question("成交额 $100")).isEqualTo("成交额 $100");
        assertThatThrownBy(() -> resolve("$orders", orders)).hasMessageContaining("输入问题");
    }

    @Test void moreSpecificTriggersWinAndEqualMatchesRequireExplicitSelection() {
        var other = AiAgentSkill.parse("---\nname: other\ndescription: 金额\ntriggers: [订单金额, 本月订单金额]\n---\n按含税金额汇总。");
        assertThat(resolve("本月订单金额", orders, other)).contains("含税").doesNotContain("已确认状态");
        assertThatThrownBy(() -> resolve("订单金额", orders, other)).hasMessageContaining("多个");
        var manual = AiAgentSkill.parse("---\nname: manual\ndescription: 订单金额\ndisable-model-invocation: true\n---\n仅供手动使用。");
        assertThat(resolve("订单金额", manual)).isEmpty();
        assertThat(resolve("$manual 订单金额", manual)).contains("仅供手动");
    }

    @Test void rejectsMalformedAndOversizedSkillFiles() {
        for (String invalid : List.of("没有配置", "---\nname: ../path\ndescription: 销售\n---\n正文",
                "---\nname: foo\nname: bar\ndescription: 销售\n---\n正文",
                "---\nname: valid\ndescription: 订单\n---\n ", "---\nname: valid\n---\n正文",
                "---\nname: valid\ndescription: 订单\ntriggers: [1]\n---\n正文",
                "---\nname: valid\ndescription: 订单\n---\n" + "字".repeat(12000))) {
            assertThatThrownBy(() -> AiAgentSkill.parse(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void explicitTriggersOutweighDescriptionsAndManualFlagsCannotSilentlyFallBack() {
        var summary = AiAgentSkill.parse("---\nname: summary\ndescription: 订单金额\n---\n汇总全部订单");
        assertThat(resolve("订单金额", summary, orders)).contains("已确认状态").doesNotContain("汇总全部订单");
        var manual = AiAgentSkill.parse("---\nname: manual\ndescription: 订单金额\ndisable-model-invocation: 'true'\n---\n只供手动");
        assertThat(resolve("订单金额", manual)).isEmpty();
        assertThat(resolve("$manual　订单金额", manual)).contains("只供手动");
    }
}
