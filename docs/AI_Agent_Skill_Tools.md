# 问数技能接入外部 API 与 MCP

[问数技能](AI_Agent_Skills.md)可以向受信任的服务查询汇率、会计日历等辅助信息。外部工具默认关闭。管理员在后端登记只读工具，技能通过名称引用。模型只能选择当前组织、数据源、用户和技能同时允许的工具。

## 1. 在服务器上登记工具

在后端实际读取的 `cordys-crm.properties` 中添加配置。以下域名仅供示例，请换成经过核验的只读接口，按实际情况修改组织、数据源、用户和参数。无须同时启用两种接口。配置变更后重启后端。

```properties
crm.ai-agent.skills.remote.enabled=true

crm.ai-agent.skills.remote.tools[0].name=fx-rate
crm.ai-agent.skills.remote.tools[0].description=查询指定币种兑人民币的当日参考汇率
crm.ai-agent.skills.remote.tools[0].type=GET
crm.ai-agent.skills.remote.tools[0].read-only=true
crm.ai-agent.skills.remote.tools[0].url=https://rates.example.org/v1/latest
crm.ai-agent.skills.remote.tools[0].organization-id=100001
crm.ai-agent.skills.remote.tools[0].datasource-ids=CRM
crm.ai-agent.skills.remote.tools[0].arguments.currency=USD,EUR,HKD
crm.ai-agent.skills.remote.tools[0].bearer-token=${CRM_FX_RATE_TOKEN}

crm.ai-agent.skills.remote.tools[1].name=fiscal-calendar
crm.ai-agent.skills.remote.tools[1].description=按地区获取当前财季起止日期
crm.ai-agent.skills.remote.tools[1].type=MCP
crm.ai-agent.skills.remote.tools[1].read-only=true
crm.ai-agent.skills.remote.tools[1].url=https://calendar.example.org/mcp
crm.ai-agent.skills.remote.tools[1].mcp-tool=calendar.current_quarter
crm.ai-agent.skills.remote.tools[1].organization-id=100001
crm.ai-agent.skills.remote.tools[1].datasource-ids=CRM
crm.ai-agent.skills.remote.tools[1].user-ids=user01,user02
crm.ai-agent.skills.remote.tools[1].arguments.region=CN,HK
crm.ai-agent.skills.remote.tools[1].bearer-token=${CRM_CALENDAR_TOKEN}
```

- `name` 用小写字母开头，允许小写字母、数字、下划线和连字符，最长 64 个字符。同一用户在同一数据源可见多个同名工具时，该名称停用。描述必填，最长 512 个字符，供模型选择工具。
- `organization-id` 和 `datasource-ids` 必填。内置数据源使用 `CRM`，其他数据源使用真实 ID。可用逗号分隔多个 ID。`user-ids` 省略时，范围内所有具有问数和相应技能访问权限的用户都可以使用该工具。
- `read-only=true` 表示管理员已确认目标方法只读。CRM 无法核实远端实现的写入行为。请让远端账号只有必要的读取权限，并在远端限制可返回的数据。CRM 行级权限不会自动传递给外部系统。
- `url` 必须为固定的 HTTPS 地址，不带用户名、密码、查询串或片段。本机适配器允许使用 `http://127.0.0.1` 或 `http://[::1]`。不跟随重定向。可在部署环境进一步限制允许连接的目标。
- `bearer-token` 可选。请将示例引用的凭据放在服务器环境变量中。无需鉴权时删除相应行。技能文件、工具描述和参数列表中不要填写任何凭据。
- `arguments` 省略时，工具只接受空参数。配置时每个参数必填，值只能是列出的字符串之一。最多 8 个参数，参数配置序列化为 JSON 后最长 1024 个字符。每项候选值最长 64 个字符，允许字母、数字、空格、下划线、点、加号和连字符。不要把客户、订单等敏感数据写入候选值。

## 2. 在技能中声明工具

例如创建 `skills/quarter-sales/SKILL.md`。

```markdown
---
name: quarter-sales
description: 按指定地区的财季统计销售额，必要时给出按当日参考汇率换算的金额。
tools: [fx-rate, fiscal-calendar]
---

使用 fiscal-calendar 获取用户指定地区的当前财季，按返回的起止日期汇总销售额。
仅在用户要求按今日汇率折算时使用 fx-rate，保留原币金额并注明折算口径。
缺少日期、币种或汇率时说明原因，不要自行假设汇率或混加不同币种。
```

在已授权的用户和数据源下，尝试提问「`$quarter-sales 中国内地本财季的美元订单共多少？请按今日参考汇率折算成人民币。`」示例中的服务端分别接收 `GET /v1/latest?currency=USD` 和 `calendar.current_quarter` 的参数 `{"region":"CN"}`。规划器根据问题选择是否调用工具。

## 3. 接口约定与排查

- GET 接口返回 UTF-8 文本或 JSON。请求只带服务器定义的枚举参数和可选认证头，不会自动附带用户问题、CRM 查询结果、用户身份、会话 Cookie 或 SQL。
- MCP 使用 Streamable HTTP，依次发送 `initialize`、`notifications/initialized`、`tools/call`。客户端提议协议版本 `2025-11-25`，也接受 `2025-06-18` 和 `2025-03-26`。后续请求携带协商版本和服务器签发的会话 ID。支持 JSON 和 SSE 响应。优先读取 `structuredContent` 对象，其次读取文本块。只调用登记的 `mcp-tool`，不启动本地进程，不自动发现其他工具。每次调用重新初始化，请为有状态服务器配置空闲会话过期。
- 每次工具调用总时限 8 秒，建立连接最多 3 秒，每个响应最多读取 64 KiB。传入模型的结果超过 4000 个字符时截断并加标记。工具输出可能发给当前配置的模型，接入前请核对模型的数据处理范围。
- 无法选择工具时，核对总开关、工具名、技能声明、组织、数据源、用户和只读标记。调用失败时核对枚举值、服务器鉴权、HTTP 状态和 MCP 响应格式。CRM 不会把远端错误正文、地址或凭据放进报错信息。
