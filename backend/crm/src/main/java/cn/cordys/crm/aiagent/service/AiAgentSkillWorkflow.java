package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.crm.aiagent.dto.AiAgentContext;
import cn.cordys.crm.aiagent.dto.response.AiAgentChatResponse;
import cn.cordys.crm.aiagent.dto.response.AiAgentToolCallDTO;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** One bounded, request-local workflow. Every SQL step uses the same authorized chat route. */
@Service
public class AiAgentSkillWorkflow {
    private final AiAgentQueryKnowledgeService knowledge;
    private final AiAgentSkillPlanner planner;
    private final AiAgentSkillFiles files;
    private final AiAgentSkillRemoteTools remote;
    private final AiAgentSqlBotResultService results;
    private final AiAgentRequestCancellationService cancellation;

    public AiAgentSkillWorkflow(AiAgentQueryKnowledgeService knowledge, AiAgentSkillPlanner planner, AiAgentSkillFiles files,
                                AiAgentSkillRemoteTools remote, AiAgentSqlBotResultService results,
                                AiAgentRequestCancellationService cancellation) {
        this.knowledge = knowledge;
        this.planner = planner;
        this.files = files;
        this.remote = remote;
        this.results = results;
        this.cancellation = cancellation;
    }

    void prepareReview(AiAgentContext context) {
        planner.prepare(knowledge.availableSkills(context), context, true);
    }

    AiAgentChatResponse run(AiAgentContext context, BiFunction<String, AiAgentContext, AiAgentChatResponse> route) {
        var prepared = planner.prepare(knowledge.availableSkills(context), context, false);
        var plan = prepared.plan();
        for (var call : plan.calls()) {
            String data = invoke(context, "remote." + call.name(), "调用已授权工具 " + call.name(),
                    () -> remote.call(context, call.name(), call.arguments()));
            AiAgentSkillPlanner.append(context, "外部只读工具 " + call.name(), data);
        }
        for (String question : plan.lookups()) {
            var table = invoke(context, "crm.lookup", "执行辅助查询", () -> {
                var child = new AiAgentContext();
                BeanUtils.copyProperties(context, child);
                child.setQueryTraceId(UUID.randomUUID().toString());
                child.setQueryQuestion(question);
                child.setQueryError(null);
                child.setSkillLookup(true);
                child.setSkillPrompt(context.getSkillPrompt() + "\n本步仅解决当前辅助问题，最多 20 行。遵循已有业务口径，勿执行其他步骤。\n");
                child.setLimitRows(true);
                var lookup = route.apply(question, child);
                if (StringUtils.isNotBlank(lookup.getQueryError()) || lookup.getResultTable() == null)
                    throw new IllegalArgumentException("辅助查询未完成，已停止后续步骤。" + StringUtils.defaultString(lookup.getQueryError()));
                var data = lookup.getResultTable();
                if (data.getRows().isEmpty()) throw new IllegalArgumentException("辅助查询没有匹配数据，已停止后续步骤。");
                if (data.getRows().size() > 20 || lookup.getPageInfo() != null && lookup.getPageInfo().isHasMore()
                        || JSON.toJSONString(data).length() > 8000)
                    throw new IllegalArgumentException("辅助查询返回的数据过多，请缩小范围后重试。");
                return data;
            });
            AiAgentSkillPlanner.append(context, "已授权辅助查询结果", Map.of("question", question, "table", table));
        }
        cancellation.throwIfCancellationRequested();
        context.setSkillPostProcessing(plan.actions().size() > 1 || prepared.template() != null);
        var response = route.apply(AiAgentSkill.question(context.getQueryQuestion()), context);
        if (StringUtils.isNotBlank(response.getQueryError()) || response.getResultTable() == null) return response;
        if (plan.actions().contains("crm.analyze")) review(context, response, false);
        if (plan.actions().contains("crm.predict")) review(context, response, true);
        if (prepared.template() != null || plan.actions().contains("crm.export")) {
            prepareExport(context, prepared, response);
        }
        return response;
    }

    private void review(AiAgentContext context, AiAgentChatResponse response, boolean predict) {
        String operation = predict ? "预测" : "分析";
        try {
            var review = invoke(context, predict ? "crm.predict" : "crm.analyze", operation + "主查询结果", () -> {
                var answer = results.analyze(response, context, predict);
                if (predict && answer.getPredictionTable() == null) throw new IllegalArgumentException("预测结果无效");
                return answer;
            });
            response.setAnswer(response.getAnswer() + "\n\n" + review.getAnswer());
            response.getWarnings().addAll(review.getWarnings());
            if (predict) {
                response.setPredictionTable(review.getPredictionTable());
                if (!review.getCharts().isEmpty()) response.setCharts(review.getCharts());
            }
        } catch (AiAgentRequestCancelledException e) { throw e; }
          catch (RuntimeException e) {
            response.getWarnings().add("未能完成" + operation + "，已保留原始查询结果。");
        }
    }

    private void prepareExport(AiAgentContext context, AiAgentSkillPlanner.Prepared prepared, AiAgentChatResponse response) {
        var template = prepared.template();
        AiAgentProgress.stage("skill_report", template == null ? "准备标准 Excel 报表" : "检查 Excel 模板 " + prepared.plan().template());
        try {
            invoke(context, "crm.export", "准备 Excel 导出", () -> {
                if (template != null) {
                    byte[] bytes = files.resource(context.getOrganizationId(), template.folder(), template.path());
                    // Check the actual table shape and workbook now. Persist only the selected key and digest.
                    AiAgentSkillReport.render(response, bytes);
                    response.setSkillTemplate(prepared.plan().template());
                    response.setSkillTemplateHash(DigestUtils.sha256Hex(bytes));
                }
                return true;
            });
            AiAgentProgress.completeCurrent(template == null ? "可导出标准 Excel 报表"
                    : "可按模板导出 " + prepared.plan().template(), List.of());
        } catch (AiAgentRequestCancelledException e) { throw e; }
          catch (RuntimeException e) {
            response.getWarnings().add("未能套用 Excel 模板，可使用标准格式导出。请检查模板内容和数据量。");
        }
    }

    byte[] export(AiAgentContext context, AiAgentChatResponse response) {
        // This key comes only from the server-owned, permission-checked response snapshot.
        String template = response.getSkillTemplate();
        if (StringUtils.isBlank(template)) return AiAgentSkillReport.render(response, null);
        String[] key = template.split("/", 2);
        if (key.length != 2 || !key[1].startsWith("assets/")) throw new IllegalArgumentException("无效报表模板");
        var skill = AiAgentSkill.resolve(knowledge.availableSkills(context), List.of(key[0])).getFirst();
        byte[] bytes = files.resource(context.getOrganizationId(), skill.folder(), key[1]);
        if (!DigestUtils.sha256Hex(bytes).equals(response.getSkillTemplateHash()))
            throw new IllegalArgumentException("报表模板已变化，请重新查询后导出。");
        return AiAgentSkillReport.render(response, bytes);
    }

    private <T> T invoke(AiAgentContext context, String name, String label, Supplier<T> operation) {
        cancellation.throwIfCancellationRequested();
        long start = System.nanoTime();
        if (!"crm.export".equals(name)) AiAgentProgress.stage("skill_tool", label);
        var log = new AiAgentToolCallDTO();
        log.setName(name);
        log.setEvidenceId("ev_skill_" + context.getSkillToolLogs().size());
        log.setSummary(label);
        log.setStatus("FAILED");
        try {
            T result = operation.get();
            log.setStatus("SUCCESS");
            return result;
        } finally {
            if ("FAILED".equals(log.getStatus())) AiAgentProgress.failCurrent();
            log.setDurationMs((System.nanoTime() - start) / 1_000_000);
            context.getSkillToolLogs().add(log);
        }
    }
}
