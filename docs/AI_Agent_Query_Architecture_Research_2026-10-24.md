**CordysCRM-1.6.0 问数智能体：代码现状、改进方向与论文调研**

调研日期：2026-10-24。范围是当前工作区的 CordysCRM-1.6.0，包括尚未提交的数据源导入相关代码。本文依据实际生产代码调用链，并用文档、配置和测试源码交叉核对；未启动应用、未调用真实模型或业务数据库、未运行测试。因此，本文描述代码具备的能力，不提供未经测量的线上准确率、性能或部署成功结论。除本报告外未修改项目文件。

当前方案可以概括为：**SQLBot 风格的提示词与检索流程 + CRM 自研 Java 编排 + LLM Text-to-SQL + AST 权限编译执行 + 结果可视化**。它属于固定工作流编排型问数 Agent。核心业务服务在 CRM 内实现，模板借鉴 SQLBot；此主链路并不要求调用独立 SQLBot 服务。仓库另有第三方 SQLBot 集成，不应与自研 `/ai-agent` 路径混为一谈。

一个尤其重要的版本差异是：普通问数已统一由模型直接生成 SQL。旧 DSL、查询规划器和受控语义规则类仍存在，但它们不等于当前运行链路；旧方案文档中的自动纠错、置信度拦截、业务语义检查也不能直接写成现状。

直接证据是 [AiAgentChatService.java:100](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentChatService.java:100)、[LlmAiAgentQuestionParser.java:35](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/LlmAiAgentQuestionParser.java:35) 和 [当前 Text-to-SQL 说明](E:/CRM/CordysCRM-1.6.0/docs/AI_Agent_Text_To_SQL.md:3)。[模板装载服务](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentSqlBotPrompts.java:13) 说明了 SQLBot 模板来源。

实际主流程如下。图中的语义知识目前主要作为模型参考；执行层强制检查的是 SQL 结构与访问边界。

```mermaid
flowchart TD
    A[用户问题、所选数据源、近期对话] --> B[模型提取关键词]
    B --> C[术语同义词扩展]
    C --> D[关键词与向量混合选表、补齐关联表]
    D --> E[检索业务术语与 SQL 示例]
    E --> F[读取授权范围内的少量真实样例]
    F --> G[表结构、方言、知识、历史组成提示词]
    G --> H[模型生成 SQL]
    H --> I[AST 只读校验与数据源边界检查]
    I --> J[内置 CRM 注入行权限、字段脱敏与绑定参数]
    J --> K[JDBC 执行，返回真实结果表]
    K --> L[模型生成图表配置与推荐追问]
    K --> M[用户触发分析、预测或导出]
    I --> N[失败保存错误与原 SQL]
    N --> O[用户重新生成或继续追问]
    O --> G
```

自定义数据源在执行前走另一条校验路径：限定选中的表和 namespace，使用数据源账号及只读连接/事务执行；不会自动套用 CRM 客户、合同、订单的行级授权规则。

各环节的实现和边界可以按下表理解。

| 环节 | 当前实现 | 需要准确理解的边界 |
|---|---|---|
| 技术栈 | Java 21、Spring Boot 3.5.11、MyBatis、Spring JDBC、JSQLParser 4.7；Vue、Naive UI/Vant、ECharts | 编排由 Java 服务直接实现，不能称为 LangChain/LangGraph 架构 |
| 用户与会话 | 用户、组织、权限上下文；服务器保存消息、SQL、结果、错误和调用日志 | SQL 历史约最近 3 轮，并受字符预算约束；没有复杂长期任务记忆 |
| 模型接入 | Java HTTP Client；兼容 Chat Completions/Responses；多供应商、调用重试与流式响应 | 网络重试/供应商切换和 SQL 语义自修复是两种能力，后者未在主链路实现 |
| 内置 Schema | 13 个逻辑实体：客户、用户、合同、订单、跟进、企微、邮件、外部合同及时间轴等；字段有标签、类型、别名、描述、敏感标记 | 提供的是允许查询的逻辑表，不是把整个物理数据库全部交给模型 |
| 选表 | LLM 提取关键词；术语同义词扩展；0.4×向量相似度+0.6×关键词分；保留显式命名表，补到 10 个召回位置；BFS 补桥接表 | 最终可能超过 10 表；无向量且词法完全未命中时会保留全部表；目前没有关联基数/聚合粒度推理 |
| 问数知识 | TERM 术语和 SQL_EXAMPLE 案例；按组织、启用状态、数据源过滤；关键词与可选向量召回取并集 | 不是所有知识检索都使用选表的 0.4/0.6 公式；没有独立 reranker 或 RRF |
| 真实样例 | 每表最多 3 行、前 10 个可查询字段；文本截断至 100 字符；总样例约 16000 字符 | 通用样例，不是按问题搜索客户名、产品名、枚举值的 value linking |
| SQL 生成 | 表结构、关系、术语、案例、样例、当前方言及历史输入模型；输出 success/sql/chart-type 等 JSON 字段 | 模型可以声明不支持或需要澄清；没有系统性的歧义检测和置信度校准 |
| SQL 校验 | 单条 SELECT、表/函数白名单；限制写入、锁、变量、递归 CTE 等；支持部分 CTE、UNION、子查询及窗口函数 | 合法且可执行不等于业务含义正确；也不支持所有数据库原生 SQL 语法 |
| 内置 CRM 权限 | AST 中每个底表改写成带授权条件的派生表；再执行；电话/邮箱在派生关系内脱敏；值使用绑定参数 | 比字符串追加 WHERE 更有约束力；此次未审计线上账号权限，不能据此宣称绝无越权可能 |
| 执行与分页 | 查询超时、结果大小约束、结构化列元数据与真实数据行；默认展示分页 1000 行；继续查看复用已保存 SQL | limitRows=false 可关闭传输行数限制；导出的是已保存结果，并非隐式重新查询全部数据 |
| 多数据源 | MySQL、PostgreSQL、Oracle、SQL Server、Excel/CSV；文件导入本地 H2；支持表注释和关系配置 | 支持多种连接不等于跨物理连接的联邦 JOIN |
| 图表与分析 | 模型生成字段映射，图表数值来自真实查询行；显式分析使用已保存结果和适用术语 | 图表失败保留表格；分析不会自动补查；当前结果窗口不一定能回答全量业务问题 |
| 预测 | 模型生成未来数值 JSON；服务端校验字段、数值类型和行数，历史与预测区分展示 | 未见统计模型、滚动回测、预测误差或区间估计；不能等同于已验证的时序预测系统 |
| 交互与可观测性 | SSE 流式事件、停止请求、SQL 查看、执行阶段、耗时、Token、推荐追问、Web/移动端共享组件 | 过程追踪有助于定位错误，但不是结论正确性的证明；底部统计排除了独立推荐追问调用 |

知识检索还需要区分“配置默认值”和“本地配置”。Java 类和安装模板默认关闭 embedding；当前根配置已打开，并指定 `bge-m3`，SQL 和 LLM 开关也已打开。这只能确认配置文件现状，服务是否实际加载、向量服务是否可达仍需运行验证。为避免传播连接信息，报告不摘录地址和凭据。

实现中没有专用向量数据库：知识向量存在关系表 `embedding_json`，Java 读取后逐条计算余弦相似度；表结构向量使用内存缓存。知识默认 Top5、相似度阈值 0.4，知识上下文上限默认 24000 字符、至多 100 条，组织知识容量上限 2000 条。这样的规模下未必需要立即更换向量数据库；应先测检索质量和延迟。

术语、同义词分别向量化；SQL 示例主要对示例问题向量化。现行 parser 传给知识检索的是提取后的关键词，未必保留完整问题中“没有、至少、分别、每月”等关系语义。改用“原问题+关键词+已确认业务约束”检索案例，是一个可以直接做 A/B 实验的改动。

旧语义规则系统有抽取、审核、发布、有效期和冲突检查等实现，但当前检索/上下文构建调用主要在旧知识库的检索测试路径中；`AiAgentSemanticPlanGuard` 没有接入现行普通问数。另一个容易误判的地方是：`AiAgentSemanticSchemaService.schemaPrompt()` 里存在旧的全局业务规则，现行生成 SQL 使用 `sqlSchemaPrompt()`，不能把前者整段规则视为正在生效。

这些细节的代码定位如下，便于后续开发时直接追踪。

| 关注内容 | 代码证据 |
|---|---|
| 选表评分与保留策略 | [AiAgentTableSelectionService.java:25](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentTableSelectionService.java:25) |
| 关系图 BFS 补桥表 | [AiAgentTableSelectionService.java:166](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentTableSelectionService.java:166) |
| 术语与 SQL 示例检索 | [AiAgentQueryKnowledgeService.java:97](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentQueryKnowledgeService.java:97) |
| 知识入模与示例校验 | [AiAgentQueryKnowledgeService.java:211](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentQueryKnowledgeService.java:211) |
| 向量接口与索引维护 | [AiAgentQueryKnowledgeEmbedding.java:39](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentQueryKnowledgeEmbedding.java:39)、[AiAgentQueryKnowledgeIndexWorker.java:24](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentQueryKnowledgeIndexWorker.java:24) |
| 当前逻辑 Schema | [AiAgentSemanticSchemaService.java:138](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentSemanticSchemaService.java:138) |
| 旧语义规则检索测试入口 | [AiAgentKnowledgeService.java:352](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentKnowledgeService.java:352) |
| 授权样例读取 | [AiAgentSampleDataService.java:19](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentSampleDataService.java:19) |
| SQL 语法与只读约束 | [AiAgentSqlParser.java:49](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentSqlParser.java:49) |
| AST 权限改写与脱敏 | [AiAgentTextSqlCompiler.java:39](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentTextSqlCompiler.java:39) |
| 权限分支 | [AiAgentQueryPermissionService.java:22](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentQueryPermissionService.java:22) |
| 自定义数据源执行 | [AiAgentDatasourceQueryService.java:19](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentDatasourceQueryService.java:19) |
| 文件导入 | [AiAgentTabularImportService.java:26](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentTabularImportService.java:26) |
| 多轮历史、权限/数据源指纹 | [AiAgentConversationService.java:27](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentConversationService.java:27) |
| 结果权限复核与反馈持久化 | [AiAgentAuditService.java:116](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentAuditService.java:116) |
| 图表、分析、预测 | [AiAgentSqlBotResultService.java:25](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/service/AiAgentSqlBotResultService.java:25) |
| 流式事件与停止请求 | [AiAgentChatController.java:66](E:/CRM/CordysCRM-1.6.0/backend/crm/src/main/java/cn/cordys/crm/aiagent/controller/AiAgentChatController.java:66) |
| 前端实际发送及结果操作 | [index.vue:1282](E:/CRM/CordysCRM-1.6.0/frontend/packages/web/src/views/agent/index.vue:1282) |
| 七阶段执行展示与用量统计 | [aiAgentExecution.ts:50](E:/CRM/CordysCRM-1.6.0/frontend/packages/lib-shared/utils/aiAgentExecution.ts:50) |

接下来最值得投入的是业务语义正确性。现有代码已经建立了 SQL 生成、执行和可视化闭环，主要缺口是：**SQL 可以通过权限和语法校验，但统计口径仍可能错误。**例如订单数量不能简单等于加工明细行数；合同与时间轴一对多关联可能重复累计金额；不同币种和单位不能直接加总；“本月未发货”涉及下单日期、应交日期和实际发货日期的选择，而且日期缺失不能直接证明事实未发生。

建议按以下顺序推进。表中属于可研究的方向，并非已经证明的新颖学术贡献。

| 优先级与方向 | 具体实现切入点 | 验证方式与已有工作对照 |
|---|---|---|
| P0：建立企业问数评测集 | 冻结当前系统为基线，整理真实问题、业务口径、标准 SQL/结果、权限和多轮上下文 | 同时衡量可执行率、结果正确率、业务口径正确率、错误直接回答率、越权率、P95 和完整调用成本；参考 BIRD、Spider 2.0、EntSQL |
| P1：可验证的指标契约 | 定义指标来源、实体粒度、去重键、时间字段、单位/币种、业务角色、适用组织及生效版本；对生成 SQL 的 AST 做语义检查 | 比较仅提示词、普通 RAG、契约提示但无验证、完整 AST 验证；参考 Bounded Semantic Planning 和 Test Suites |
| P1：主动澄清与对话约束状态 | 对“销售额”“业绩”“本月未发货”等生成可能解释，保留已确认指标和时间口径，优先问一个最影响答案的问题 | 比较不澄清、固定追问、全部追问、按信息收益选择追问；测任务成功率、误答率、平均轮数；参考 AmbiQT、BIRD-INTERACT |
| P2：结构、字段值与案例联合检索 | 保留现有混合选表；加入完整问题检索、字段级裁剪、权限内客户/产品/状态值检索、关联基数和路径打分、问题定向样例 | 测表/字段/关系路径 Recall@K、值匹配准确率、最终问数正确率和 Token；参考 CHESS、CSR-RAG、DAIL-SQL |
| P2：有限预算纠错与候选验证 | 错误分为语法、方言、缺字段、权限、口径；语法/方言等可修复错误最多重试 1–2 次；复杂问题才生成多个候选 | 每次候选仍走相同 AST/权限流程；不把空结果自动判错，不靠扩大权限纠错；比较新增成功率与成本；参考 DIN-SQL、CHASE-SQL、MAC-SQL |
| P2：证据约束的分析 | 总计、比例、同比等由 SQL 或确定性代码计算；每条结论记录字段、公式、时间、数据来源和覆盖范围；需要补查时明确生成查询计划 | 测数字一致率、证据覆盖率、部分结果被误当总体的比例；避免把相关性写成因果关系 |
| P3：经验证的知识反馈闭环 | 用户纠错产生候选术语/示例，经审核、回归测试、版本管理后生效；Schema、权限和指标版本变化时检测失效 | 重点防旧问题退化和不同组织口径污染；参考 GenEdit、GATE；当前反馈持久化本身不等于持续学习闭环 |
| P3：可验证预测 | 先明确序列频率、缺失周期和业务口径；数值交给统计/时序模型，做滚动回测、误差和预测区间；LLM 负责解释 | 与季节性朴素预测、传统模型和当前 LLM 直接预测比较；属于可靠性工程改进，另需新方法才能构成研究创新 |

其中最适合这个 CRM 项目的研究主题是：**面向企业 CRM 的业务语义与权限约束联合验证问数方法**。输入不仅是问题和 Schema，还包括有版本的指标定义、用户权限和已确认对话约束；输出不仅是 SQL，还包括所用口径、执行结果及可复核证据。

一个具体实施例是“今年各客户采购金额前十”。系统先解析指标为合同采购金额，明确日期字段和币种，再确认按客户聚合的粒度。如果 SQL 加入订单时间轴导致一份合同匹配多行，则验证器要求先按正确粒度聚合或去重；如果混用多种币种，则按币种分组或请求明确汇率规则。授权仍由已有执行层强制处理。最终答案同时给出日期、币种、排名范围和指标定义。这样的增量应接入当前 Text-to-SQL 链路，不能简单把旧 DSL 类重新接回就认为已经解决。

“用 RAG”“采用多智能体”“加入关系图”“失败重试”“自动吸收反馈”都已有大量研究，部分也已经在当前项目中实现。可能形成研究价值的是：如何把权限范围、业务粒度、口径有效期和对话歧义组合成可检验机制，并在真实 CRM 场景下证明收益；新颖性仍须进一步系统查重和实验确认。

评测建议从约 400 个经业务人员确认的问题开始，以下是建设目标而非现有数据：80 个单表问题、100 个关联与聚合问题、60 个时间/单位/币种问题、60 个多轮问题、50 个歧义问题、50 个权限或不支持问题。训练/示例池与测试集按业务模板、指标或表结构隔离，不能把同一 SQL 的不同中文改写随机分到两边。

仅看 SQL 字符串一致或当前数据库的单次执行结果都不够。可以在脱敏测试库构造以下扰动：同一订单增加一条时间轴记录，订单数应保持；加入当前用户无权访问的记录，授权结果应保持；增加不同币种，合计口径必须处理币种；增加时间窗口边界记录，结果应遵守明确的开闭区间。并非所有任务都满足这些不变量，应按已批准指标定义生成测试。该思路借鉴 Test Suite Accuracy 和鲁棒性评测，不应称为形式化正确性证明。

最有说服力的实验是固定模型、数据、可用业务知识和调用预算，再逐项增加原问题检索、值链接、指标契约、语义验证和主动澄清。特别要区分“给了更多正确知识”带来的收益和“新检索/验证方法”本身的收益。已有的安全、权限、分页、知识索引回归测试可以继续复用，但不能代替真实模型端到端测量。

论文已核对 arXiv 官方页面的标题、摘要及首版时间。下表年份按首次预印本年份；2026 年条目标为新预印本，不据此声称会议录用或结论成熟。它们是与项目相关的代表性文献，并非截至调研日的穷尽清单。

| 阅读顺序 | 论文与年份 | 研究重点 | 对本项目的用途 |
|---|---|---|---|
| 1 | [Text-to-SQL for Enterprise Data Analytics](https://arxiv.org/abs/2507.14372)，2025 | LinkedIn 企业问数；数据库元数据、历史 SQL、文档和代码的知识组织、检索与多轮交互 | 对照整体企业架构和上下文来源 |
| 2 | [GenEdit: Compounding Operators and Continuous Improvement to Tackle Text-to-SQL in the Enterprise](https://arxiv.org/abs/2503.21602)，2025 | 企业知识、SQL 片段检索、分解生成与经过验证的反馈更新 | 建立用户纠错到知识发布的闭环 |
| 3 | [CHESS: Contextual Harnessing for Efficient SQL Synthesis](https://arxiv.org/abs/2405.16755)，2024 | 信息检索、Schema 筛选、候选生成、自然语言单元测试 | 优化选表、字段裁剪、值检索与候选验证；其中 LLM 参与的验证不等于确定性证明 |
| 4 | [Can LLM Already Serve as A Database Interface? A BIg Bench for Large-Scale Database Grounded Text-to-SQLs](https://arxiv.org/abs/2305.03111)，2023，BIRD | 真实数据库值、脏数据、外部知识及执行效率 | 企业问数执行评测基础 |
| 5 | [Spider 2.0: Evaluating Language Models on Real-World Enterprise Text-to-SQL Workflows](https://arxiv.org/abs/2411.07763)，2024 | 企业 SQL 工作流、大 Schema、多方言、多步骤任务 | 从单条 SQL 升级到完整任务评测；首版为 2024 |
| 6 | [Bounded Semantic Planning and Deterministic Compilation for Reliable Enterprise Text-to-SQL](https://arxiv.org/abs/2608.16663)，2026，新预印本 | 有边界的语义规划、角色条件、聚合粒度和确定性 SQL 编译 | 指标契约/受控规划的直接已有工作；不能将类似路线宣称全新 |
| 7 | [EntSQL: A Benchmark for Grounding Text-to-SQL in Long-Context Enterprise Knowledge](https://arxiv.org/abs/2606.03363)，2026，新预印本 | 私有指标、报表习惯、组织规则及中英文企业语义知识 | 评测知识库是否真正改善业务口径 |
| 8 | [BIRD-INTERACT: Re-imagining Text-to-SQL Evaluation for Large Language Models via Lens of Dynamic Interactions](https://arxiv.org/abs/2510.05318)，2025 | 多轮动态交互、主动澄清、知识检索、错误恢复 | 评测追问收益和任务成功；其任务涉及 CRUD，本项目可只采用只读子集 |
| 9 | [Semantic Evaluation for Text-to-SQL with Distilled Test Suites](https://arxiv.org/abs/2010.02840)，2020 | 多数据库测试套件衡量 SQL 语义，即 Test Suite Accuracy | 防止错误 SQL 在单个数据快照上偶然答对 |
| 10 | [Benchmarking and Improving Text-to-SQL Generation under Ambiguity](https://arxiv.org/abs/2310.13659)，2023，AmbiQT / LogicalBeam | 同一问题多个合理解释、字段和关联路径歧义 | 业务术语和时间口径的候选解释与澄清 |
| 11 | [DIN-SQL: Decomposed In-Context Learning of Text-to-SQL with Self-Correction](https://arxiv.org/abs/2304.11015)，2023 | 分解生成与自我修正 | SQL 拆解、错误反馈和有预算纠错基线 |
| 12 | [Text-to-SQL Empowered by Large Language Models: A Benchmark Evaluation](https://arxiv.org/abs/2308.15363)，2023，DAIL-SQL | 问题表示、示例选择、示例组织和 Token 效率 | 改进已有案例检索与提示词；DAIL-SQL 是方法名 |
| 13 | [CHASE-SQL: Multi-Path Reasoning and Preference Optimized Candidate Selection in Text-to-SQL](https://arxiv.org/abs/2410.01943)，2024 | 多路径生成候选 SQL、偏好选择器 | 复杂问题按需启用多候选，测质量与成本 |
| 14 | [CSR-RAG: An Efficient Retrieval System for Text-to-SQL on the Enterprise Scale](https://arxiv.org/abs/2601.06564)，2026，新预印本 | 上下文、结构及关系信息联合检索 | 升级当前表级混合召回和 BFS 补表 |
| 15 | [Dr.Spider: A Diagnostic Evaluation Benchmark towards Text-to-SQL Robustness](https://arxiv.org/abs/2301.08881)，2023 | 数据库、自然语言和 SQL 的多类扰动 | 测中文改写、别名、Schema 变化下的稳定性 |
| 16 | [PICARD: Parsing Incrementally for Constrained Auto-Regressive Decoding from Language Models](https://arxiv.org/abs/2109.05093)，2021 | 解码期间增量解析、限制非法 Token | 约束生成基础；区别于当前生成后的 AST 校验，普通远程模型接口不一定开放这种控制 |
| 17 | [MAC-SQL: A Multi-Agent Collaborative Framework for Text-to-SQL](https://arxiv.org/abs/2312.11242)，2023 | 分解、Schema 选择与修复代理协作 | 多代理职责设计基线；首次预印本为 2023 |
| 18 | [Bootstrapping Semantic Layer from Execution for Text-to-SQL](https://arxiv.org/abs/2606.05634)，2026，新预印本，GATE | 通过执行证据消除字段/值映射不确定性，形成可复用语义记忆 | 验证后知识沉淀与语义层补全 |

若先读五篇，推荐 LinkedIn 企业实践、CHESS、BIRD、Bounded Semantic Planning、EntSQL，分别建立整体架构、检索生成、执行评测、受控语义和企业知识五个视角；准备做澄清方向时再优先读 AmbiQT 和 BIRD-INTERACT，做反馈学习时优先读 GenEdit 与 GATE。

对新预印本应保留实验边界。例如 Bounded Semantic Planning 的主要比较集规模较小，语义资产设置也影响比较，不能把它的结果直接外推到所有 CRM 数据库。本文没有搬用论文排行榜分数作为本项目准确率。下一步最具体的产出应是一份业务指标目录、一套冻结的问数评测集，以及“现行方案对比语义契约验证”的实验报告。
