package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.context.OrganizationContext;
import cn.cordys.crm.aiagent.dto.AiAgentContext;
import cn.cordys.crm.aiagent.dto.response.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiAgentSkillWorkflowTest {
    @TempDir Path root;
    private final AiAgentContext context = new AiAgentContext();
    private final AiAgentQueryKnowledgeService knowledge = mock(AiAgentQueryKnowledgeService.class);
    private final AiAgentLlmClient llm = mock(AiAgentLlmClient.class);
    private final AiAgentSkillRemoteTools remote = mock(AiAgentSkillRemoteTools.class);
    private final AiAgentSqlBotResultService results = mock(AiAgentSqlBotResultService.class);
    private AiAgentSkillWorkflow workflow;
    private AiAgentSkillFiles files;
    private AiAgentSkill orders;
    private static final String TEMPLATE = "orders/assets/月报.xlsx";
    private static final String PLAN = """
            {"references":["orders/references/口径/确认.md"],"calls":[{"name":"rate","arguments":{"currency":"USD"}}],
            "lookups":["先查客户排名"],"actions":["crm.query","crm.analyze","crm.predict","crm.export"],
            "template":"orders/assets/月报.xlsx"}
            """;

    @BeforeEach void setUp() throws IOException {
        context.setOrganizationId(OrganizationContext.DEFAULT_ORGANIZATION_ID);
        context.setUserId("reader");
        context.setLlmProvider("selected");
        context.setDatasourceId("custom");
        context.setQueryQuestion("哪几家单位买得最多，分析月度变化并预测，按汇率导出月报");
        files = new AiAgentSkillFiles(root.toString(), "");
        var planner = new AiAgentSkillPlanner(llm, files, remote);
        workflow = new AiAgentSkillWorkflow(knowledge, planner, files, remote, results, new AiAgentRequestCancellationService());
        orders = skill("orders", "成交额", "使用订单口径", "tools: [rate]", "orders--db");
        var clients = skill("clients", "客户", "使用开票主体", "", "clients");
        var hidden = skill("staff", "手动技能", "仅供手动", "disable-model-invocation: true", "staff");
        when(knowledge.availableSkills(context)).thenReturn(List.of(orders, clients, hidden));
        when(remote.catalog(context)).thenReturn(Map.of("rate", "当日参考汇率", "private-tool", "其他资料"));
        Files.writeString(Files.createDirectories(root.resolve("orders--db/references/口径")).resolve("确认.md"), "确认状态才计入");
        Files.writeString(root.resolve("orders--db/references/其他.txt"), "非本次资料");
        Files.writeString(Files.createDirectories(root.resolve("orders--db/scripts")).resolve("ignored.py"), "SENTINEL_SCRIPT_IGNORED");
        Files.createDirectories(root.resolve("orders--db/assets"));
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(root.resolve("orders--db/assets/月报.xlsx"))) {
            workbook.createSheet("月报").createRow(2).createCell(1).setCellValue("{{result}}");
            workbook.write(out);
        }
    }

    private AiAgentSkill skill(String name, String description, String instructions, String header, String folder) throws IOException {
        String source = "---\nname: " + name + "\ndescription: " + description + "\n" + header + "\n---\n" + instructions;
        Files.writeString(Files.createDirectories(root.resolve(folder)).resolve("SKILL.md"), source);
        return AiAgentSkill.parse(source, folder);
    }

    private AiAgentChatResponse result(int n) {
        var response = new AiAgentChatResponse();
        response.setAnswer("已完成");
        var table = new AiAgentResultTable();
        table.setColumns(List.of(new AiAgentResultTable.Column("amount", "总额", "number")));
        table.setRows(List.of(Map.of("amount", n)));
        response.setResultTable(table);
        return response;
    }

    @Test void scopedCatalogToRealWorkbookWithOnlySelectedResourcesAndOrderedTools() throws IOException {
        when(llm.chat(anyString(), anyString(), eq("selected"))).thenReturn("{\"skills\":[\"clients\",\"orders\"]}", PLAN);
        when(remote.call(context, "rate", Map.of("currency","USD"))).thenReturn("本日汇率7.3");
        var analysis = new AiAgentChatResponse();
        analysis.setAnswer("月度变化明显");
        var prediction = new AiAgentChatResponse();
        prediction.setAnswer("预测两期");
        prediction.setPredictionTable(result(30).getResultTable());
        when(results.analyze(any(), same(context), eq(false))).thenReturn(analysis);
        when(results.analyze(any(), same(context), eq(true))).thenReturn(prediction);
        var seen = new ArrayList<String>();
        AiAgentChatResponse response;
        try (var progress = AiAgentProgress.open(null)) {
            response = workflow.run(context, (q, c) -> {
                seen.add(q);
                assertThat(c.getDatasourceId()).isEqualTo("custom");
                assertThat(c.getUserId()).isEqualTo("reader");
                assertThat(c.getSkillPrompt()).contains("使用订单口径","使用开票主体","确认状态才计入","本日汇率7.3")
                        .doesNotContain("非本次资料","仅供手动","SENTINEL_SCRIPT_IGNORED");
                if (c.isSkillLookup()) {
                    assertThat(c).isNotSameAs(context);
                    return result(42);
                }
                assertThat(c).isSameAs(context);
                assertThat(c.getSkillPrompt()).contains("42", "先查客户排名");
                return result(23);
            });
            assertThat(JSON.toJSONString(AiAgentProgress.finish(false))).doesNotContain("确认状态才计入", "本日汇率7.3");
        }
        verify(llm).chat(contains("技能目录"), argThat(s -> s.contains("成交额")
                && !s.contains("使用订单口径") && !s.contains("手动技能")), eq("selected"));
        verify(llm).chat(contains("问数规划器"), argThat(s -> s.contains("使用订单口径") && s.contains("其他.txt")
                && !s.contains("private-tool") && !s.contains("非本次资料") && !s.contains("ignored.py")), eq("selected"));
        assertThat(seen).containsExactly("先查客户排名", context.getQueryQuestion());
        assertThat(response.getAnswer()).contains("月度变化明显", "预测两期");
        assertThat(response.getPredictionTable()).isNotNull();
        assertThat(response.getSkillTemplate()).isEqualTo(TEMPLATE);
        assertThat(context.getSkillToolLogs()).extracting(AiAgentToolCallDTO::getName)
                .containsExactly("remote.rate", "crm.lookup", "crm.analyze", "crm.predict", "crm.export");
        var snapshot = JSON.parseObject(JSON.toJSONString(response), AiAgentChatResponse.class);
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(workflow.export(context, snapshot)))) {
            assertThat(workbook.getSheet("月报").getRow(3).getCell(1).getNumericCellValue()).isEqualTo(23);
            assertThat(workbook.getSheet("预测数据")).isNotNull();
        }
        Files.writeString(root.resolve("orders--db/assets/月报.xlsx"), "edited");
        assertThatThrownBy(() -> workflow.export(context, snapshot)).hasMessageContaining("模板已变化");
        when(knowledge.availableSkills(context)).thenReturn(List.of());
        assertThatThrownBy(() -> workflow.export(context, snapshot)).hasMessageContaining("没有启用");
    }

    @Test void shippedMonthlyWorkbookCanBeFilledWithActualAndPredictedRows() throws Exception {
        Path example = Path.of("../../docs/skills/sales-trend");
        if (Files.notExists(example)) return; // Docker build context excludes documentation.
        var skill = AiAgentSkill.parse(Files.readString(example.resolve("SKILL.md")));
        assertThat(skill.instructions()).contains("references/monthly.md", "assets/monthly.xlsx");
        var data = result(120);
        data.setQueryQuestion("查月报");
        data.setPredictionTable(result(150).getResultTable());
        byte[] bytes = AiAgentSkillReport.render(data, Files.readAllBytes(example.resolve("assets/monthly.xlsx")));
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(book.getSheetAt(0).getRow(1).getCell(0).getStringCellValue()).contains("查月报");
            assertThat(book.getSheetAt(0).getRow(5).getCell(0).getNumericCellValue()).isEqualTo(120);
            assertThat(book.getSheetAt(1).getRow(5).getCell(0).getNumericCellValue()).isEqualTo(150);
        }
    }

    @Test void reviewIsReadOnlyEvenIfTheModelProposesAPlan() {
        context.setQueryQuestion("$orders /staff 分析");
        when(llm.chat(anyString(), anyString(), any())).thenReturn(PLAN);
        workflow.prepareReview(context);
        assertThat(context.getSkillPrompt()).contains("仅供手动", "使用订单口径");
        verifyNoInteractions(remote, results);
    }

    @Test void manualInvocationIsAtomicOrderedAndDeduplicated() {
        context.setQueryQuestion("$orders /staff $orders  今年业绩");
        assertThat(AiAgentSkill.question(context.getQueryQuestion())).isEqualTo("今年业绩");
        workflow.run(context, (q, c) -> {
            assertThat(q).isEqualTo("今年业绩");
            assertThat(c.getSkillPrompt()).containsOnlyOnce("使用订单口径").contains("仅供手动");
            return result(12);
        });
        verify(llm, times(1)).chat(contains("问数规划器"), anyString(), any());
        context.setQueryQuestion("$orders $missing 本月销售");
        assertThatThrownBy(() -> workflow.run(context, (q, c) -> fail("不应执行"))).hasMessageContaining("没有启用");
        context.setQueryQuestion("$a $b $c $d $e $f 分析");
        assertThatThrownBy(() -> workflow.run(context, (q, c) -> fail("不应执行"))).hasMessageContaining("最多");
    }

    @Test void invalidOrManualOnlyModelChoiceFallsBackWithoutEscalation() {
        when(llm.chat(anyString(), anyString(), any())).thenReturn("{\"skills\":[\"staff\"]}", "bad json");
        workflow.run(context, (q, c) -> {
            assertThat(c.getSkillPrompt()).isEmpty();
            return result(5);
        });
        context.setQueryQuestion("按月的成交额");
        workflow.run(context, (q, c) -> {
            assertThat(c.getSkillPrompt()).contains("使用订单口径").doesNotContain("仅供手动");
            return result(5);
        });
        verifyNoInteractions(results);
    }

    @Test void rejectsInvalidPlansBeforeAnyToolRuns() {
        context.setQueryQuestion("$orders 本月金额");
        for (String invalid : List.of(PLAN.replace("rate", "private-tool"), PLAN.replace("确认.md", "../确认.md"),
                PLAN.replace("crm.predict", "crm.delete"), PLAN.replace("先查客户排名", "/staff 所有客户"),
                PLAN.replace("月报.xlsx", "../other/assets/private.xlsx"))) {
            when(llm.chat(anyString(), anyString(), any())).thenReturn(invalid);
            var response = workflow.run(context, (q, c) -> {
                assertThat(c.isSkillLookup()).isFalse();
                assertThat(c.getSkillPrompt()).doesNotContain("确认状态才计入");
                return result(1);
            });
            assertThat(response.getSkillTemplate()).isNull();
        }
        verify(remote, never()).call(any(), any(), any());
        verifyNoInteractions(results);
    }

    @Test void noMainQueryIfDependencyFailsOrHasPartialData() {
        context.setQueryQuestion("$orders 本月金额");
        when(llm.chat(anyString(), anyString(), any())).thenReturn(PLAN);
        when(remote.call(any(), any(), any())).thenReturn("rate").thenThrow(new IllegalArgumentException("工具失败"));
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> workflow.run(context, (q, c) -> {
            calls.incrementAndGet();
            var data = result(23);
            var page = new AiAgentPageInfo();
            page.setHasMore(true);
            data.setPageInfo(page);
            return data;
        })).hasMessageContaining("过多");
        assertThat(calls.get()).isOne();
        assertThatThrownBy(() -> workflow.run(context, (q, c) -> fail("不能执行"))).hasMessageContaining("工具失败");
        assertThat(context.getSkillToolLogs().getLast().getStatus()).isEqualTo("FAILED");
        verifyNoInteractions(results);
    }

    @Test void cancellationNeverFallsBack() {
        when(llm.chat(anyString(), anyString(), any())).thenThrow(new AiAgentRequestCancelledException());
        assertThatThrownBy(() -> workflow.run(context, (q, c) -> fail("不应执行")))
                .isInstanceOf(AiAgentRequestCancelledException.class);
        verifyNoInteractions(remote, results);
    }

    @Test void resourcesCannotEscapeTheActualBoundFolderOrOrganization() throws IOException {
        var org = context.getOrganizationId();
        var folder = orders.folder();
        for (String path : List.of("references/../SKILL.md", "assets/../月报.xlsx", "/references/other.md",
                "references/other.md:stream.md", "references/..\\secret.md", "scripts/ignored.py", "references//x.md")) {
            assertThatThrownBy(() -> files.resource(org, folder, path)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> files.resource("other", folder, "references/其他.txt")).isInstanceOf(IllegalArgumentException.class);
        Path file = root.resolve(folder).resolve("references/其他.txt");
        Files.writeString(file, "x".repeat(12001));
        assertThatThrownBy(() -> files.reference(org, folder, "references/其他.txt")).hasMessageContaining("12000");
        Files.write(file, new byte[]{(byte) 0xc3});
        assertThatThrownBy(() -> files.reference(org, folder, "references/其他.txt")).hasMessageContaining("UTF-8");
    }
}
