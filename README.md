# mcp-servers — 统一网关体系下的 MCP 工具服务器

> **一句话定位**：基于 Java 17 + Spring Boot 3 + Spring AI 的 **MCP 工具服务薄层**：
> 6 个带行级权限的 MCP 工具经 **DubheHub 统一网关**对外提供，其中知识库检索转发 **HolaRAG 引擎**执行——
> 本服务不持有索引、数据库、消息队列等任何 RAG 业务逻辑与数据状态。
>
> [![Java](https://img.shields.io/badge/Java-17-orange)]() [![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen)]() [![Spring AI](https://img.shields.io/badge/Spring%20AI-1.1.0--M3-green)]() [![MCP](https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20网关直连-blue)]() [![Nacos](https://img.shields.io/badge/Nacos-注册%20%2B%20配置-yellow)]() [![RAG](https://img.shields.io/badge/检索后端-HolaRAG-ff5f00)]()

<!-- platform-doc:begin -->
> 📐 **平台定位**：平台的**工具供给层**——MCP 协议 ⇄ 业务能力的纯适配**薄层**，**无状态、无数据依赖**；6 个工具经网关收口（Scope 行级权限 + 凭证即焚），其中知识库检索纯转发 HolaRAG。
> 🧭 **上下游**：上游 = YiBot `:6500`（agent-token + OBO 用户委托，经网关）→ **本应用** → HolaRAG `:6300`（检索转发）/ wttr.in（天气）
> 🔌 **端口**：`:6400`（Nacos `mcp-tool-server`）｜ HolaRAG `:6300` · 网关 `:6080`
> 📖 **平台全景**：[《万能医疗》· 平台技术架构总览](docs/万能医疗.md) ｜ 本应用：[§6 mcp-servers · 工具层](docs/万能医疗.md#sec-mcp-servers) ｜ [§2 端到端主流程](docs/万能医疗.md#sec-flows) ｜ [§9.2 权限模型](docs/万能医疗.md#sec-authz) ｜ [§13.1 端口表](docs/万能医疗.md#sec-ports)
> 🔗 **副本说明**：本仓 `docs/万能医疗.md` 为**同步副本**（唯一真源 `/Users/jizuz/WorkSpace/AI/万能医疗.md`，由 `AI/scripts/sync_platform_doc.py` 分发）——**请勿手改**，改动请改主文档后重新同步。
<!-- platform-doc:end -->

## 1. 系统全景：四仓库协同

mcp-servers 是「多 Agent 医疗问诊平台」的工具供给层，与三个兄弟仓库协同构成完整链路：

```
Chatte 前端 :6173（React 19，独立仓库）
  │ Bearer {用户 access}（HS256 · 网关根密钥 K · sub + scopes）
  ▼
YiBot :6500（LangGraph 多 Agent 医疗问诊平台，Python）
  │ 对话 / 业务流量经网关进出；工具调用以 OBO 委托身份发网关：
  │   Authorization: Bearer {agent-token}  +  X-On-Behalf-Of: {用户 access}
  ▼
DubheHub 统一网关 :6080 —— 唯一流量入口（APISIX 数据面 + Spring Boot 控制面）
  │ 路由 /agent/v1/mcp/yibot-tools（mcp 模式），逐请求：
  │   ① agent-token + OBO 用户令牌验签（同根密钥 K）
  │   ② Scope 行级权限裁决（L1 本地 / L2 高危写在线裁决）
  │   ③ 凭证信封解密 → 注入 X-MCP-Token（转发即焚）
  │   ④ 注入 X-User-Id / X-User-Scopes（覆盖外部同名头，伪造无效）
  │   ⑤ 限流 / 熔断 / 重试管控 / 审计哈希链
  │   ⑥ Nacos discovery 选实例（/actuator/health 主动探活）
  ▼
mcp-servers :6400（本仓库 · Java 17 + Spring Boot 3 + Spring AI）
  │ POST /gateway/mcp：X-MCP-Token 校验 → method=工具名直分发 → @McpTool 执行
  │ search_knowledge_base → RagEngineClient（透传身份头 + X-App-Id，超时受控）
  ▼
HolaRAG RAG 引擎（Java，独立部署）
  身份 → 可见域（acl_user_group）→ Qdrant 向量 + ES BM25 双路并行召回
  → RRF 融合 → MySQL 回表校验 → 检索审计（audit_query_log）
```

| 仓库 | 技术栈 | 在链路中的角色 |
|---|---|---|
| **mcp-servers**（本仓库） | Java 17 · Spring Boot 3 · Spring AI | MCP 工具服务薄层：协议适配 + 工具封装 + 身份透传 |
| DubheHub | APISIX（Lua 插件链）+ Spring Boot | 统一网关：验签 / 行级权限 / 限流熔断 / 凭证托管即焚 / 审计；控制面管 agent-token 签发与工具注册元数据（能力集市） |
| YiBot | Python · LangGraph | 多 Agent 医疗问诊平台（工具调用方）；会话管理面签发网关可验签的用户 access |
| HolaRAG | Java · Spring Boot | RAG 引擎：解析 / 分块 / 双索引 / 混合检索 / 权限 / 审计 / 知识库管理面 |
| Chatte | React 19 | 前端（独立仓库，外部依赖） |

**一次工具调用的完整链路**（以知识库检索为例）：YiBot（supervisor 判定需检索）携 agent-token + OBO 用户 access 调网关 → 网关验签、按工具 scope 裁决行级权限、注入 X-MCP-Token 与用户身份头、Nacos 选实例 → 本服务 `/gateway/mcp` 校验来源凭证、直分发到 `search_knowledge_base` → `RagEngineClient` 透传身份调 HolaRAG → 引擎按身份计算可见域、双路召回融合回表 → 结果逐层返回，全过程入引擎检索审计表。

## 2. 架构设计

### 2.1 薄层定位与职责边界

本服务是「MCP 协议 ⇄ 业务能力」之间的纯适配层，刻意保持**无状态、无数据依赖**：

| 只做 | 不做（由谁承担） |
|---|---|
| MCP 协议适配（标准 + 网关直连双端点） | 鉴权验签 / 限流 / 熔断 / 服务治理（DubheHub 网关） |
| 工具参数校验与规范化 | RAG 全部业务逻辑：解析 / 分块 / 索引 / 召回 / 融合 / 审计（HolaRAG） |
| 检索结果渲染（面向模型的文本） | 权限判定：不解析 scope、不缓存权限、不计算可见范围（HolaRAG 按网关身份计算） |
| 网关注入身份的采集与透传 | 数据持久化：无数据库 / MQ / 向量库连接（权威源在 HolaRAG） |

进程内没有索引、没有解析、没有分块、没有向量库连接、没有消息中间件连接——
引擎不可用只影响检索工具本身（明确报错），不阻断服务启动。

### 2.2 双端点设计

| 端点 | 协议 | 用途 |
|---|---|---|
| `POST /mcp` | 标准 MCP Streamable HTTP（initialize 握手 + tools/call，keep-alive 30s） | 本地调试 / 第三方标准 MCP 客户端（不注册网关路由） |
| `POST /gateway/mcp` | 网关约定：简化 JSON-RPC 2.0，`method` = 工具名直分发 | **生产唯一入口**：网关透传直分发；`X-MCP-Token` 来源校验 |

网关直连报文（生产链路）：

```json
POST /gateway/mcp
X-MCP-Token: <与 DubheHub 控制面凭证托管同源>

{"jsonrpc":"2.0","id":1,"method":"search_knowledge_base","params":{"query":"高血压怎么控制","topK":3}}

→ {"jsonrpc":"2.0","id":1,"result":{"content":[...],"structuredContent":...}}
```

### 2.3 网关直连分发器：新增工具零样板

`GatewayToolDispatcher` 启动时扫描容器中全部 **`@McpTool` + `@GatewayTool` 双注解**工具方法（成对识别、四条 fail-fast 校验：注解成对 / 工具名唯一 / category 受控词表 / version 纯数字），建立「工具名 → (bean, Method, ToolMeta)」注册表（`name` 属性优先于方法名）：

- **参数绑定**：Jackson 按参数名绑定（数值等跨类型自动转换）；`required=false` 的参数缺失绑 null，必填缺失映射 `-32602`；编译期未保留参数名（缺 `-parameters`）时前置报错，而非运行时静默失败；
- **返回归一化**：`String` 与 `McpSchema.CallToolResult` 双返回类型统一为标准 `content` + `structuredContent` 字段，与 MCP 规范及客户端解析兼容（工具返回类型放宽：成功返 String、失败返 `isError=true` 结构化结果，两端点框架行为同构）；
- **统一失败语义**：调用方错误走错误码（未知工具 `-32601` / 参数无效 `-32602`，含工具内参数语义校验如空 query）；**工具执行失败**（下游故障 / 内部异常）统一走 `result.isError=true` + 面向模型的诚实降级文案（与标准端点框架行为对齐，**不再 -32603**）；内部错误档 error 级日志保留全量堆栈；
- **目录出口**：`catalog()` 输出治理元数据快照（`GET /gateway/tools`），params 摘要扫描期缓存、运行时零反射；
- **观测**：每次调用输出五 tag 日志（tool / category / version / state / outcome）+ Micrometer `mcp.tool.call` Timer（tag: tool / category / outcome，同时承载耗时分布与调用计数）；
- **零样板**：写一个双注解方法即同时生效于标准端点与网关直连端点，注解漂移在启动瞬间 fail-fast 而非运行时丢失。

### 2.4 身份透传链（行级权限的地基）

用户身份**绝不作为 MCP 工具入参**（入参可被调用方任意指定，等于自证身份），全链路只走网关注入的请求头：

```
DubheHub 注入 X-User-Id / X-User-Scopes（覆盖外部同名头，伪造无效）
  → GatewayIdentityFilter（最高优先级 Filter）采集
  → GatewayIdentityContext（请求级 ThreadLocal；finally 清理，防线程池串号）
  → RagEngineClient 透传给 HolaRAG（另加 X-App-Id 供检索审计）
  → 引擎按身份计算可见域；身份缺失即 401（双保险）
```

本服务对 scope 只透传、不解析、不缓存、不裁剪——数据可见范围的唯一裁决点在引擎。

### 2.5 注册、探活与配置

- **Nacos**：服务名 `mcp-tool-server`；关闭自动注册，就绪后延迟 2s、以固定端口手动注册（`NacosDelayedRegister`），规避 Nacos Client STARTING 时序问题与 `port=0` 注册；
- **探活**：`/actuator/health` 供 APISIX upstream checks 主动健康检查 + 被动失败摘除；
- **配置中心**：`optional:nacos:mcp-tool-server.yml` 导入，Nacos 不可用或无配置时跳过，不阻塞启动。

## 3. 六个 MCP 工具

工具在 DubheHub 控制面（能力集市）注册元数据，scope 与风险级来自注册表：

| 工具 | 参数 | required_scopes | 风险级 | 实现 |
|---|---|---|---|---|
| `get_weather` | city | `weather:*:read` | L1 | wttr.in 实时天气（带超时客户端 + 异常三档） |
| `get_right_list` | userId | `rights:{owner}:read` | L1 | 用户权益列表（Mock，structuredContent） |
| `valid_right` | rightId | `rights:{owner}:write` | L1 | 权益核验（幂等 Mock） |
| `appoint_service` | req{userName,rightId,mobile,appointDatetime} | `rights:*:write` | **L2** | 预约下单（高危写：网关在线裁决，资源粒度兜底） |
| `get_nearby_stores` | location | `store:*:read` | L1 | 附近门店（Mock） |
| `search_knowledge_base` | query, topK?, docGroup? | `kb:*:read` | L1 | **转发 HolaRAG**（双路召回 + RRF 融合） |

工具注解声明行为语义供风险预判（如检索工具 `readOnlyHint` + `idempotentHint`），工具描述内嵌「何时调用 / 何时不调用」边界（如知识库检索仅服务健康科普场景，超出范围不调用、不编造医学内容）。

### 3.1 工具治理元数据：分类 / 版本 / 状态

每个工具方法**成对**标注 `@McpTool`（协议身份：名称 / 描述 / 参数语义）与 `@GatewayTool`（治理元数据：category / version / state）；工具名唯一权威来源是 `@McpTool.name`（未声明取方法名），治理注解**不另行声明工具名**——杜绝两处声明漂移。

| 工具 | category | version | state |
|---|---|---|---|
| `search_knowledge_base` | health | 1 | STABLE |
| `get_weather` | weather | 1 | STABLE |
| `get_right_list` / `valid_right` / `appoint_service` | member | 1 | STABLE |
| `get_nearby_stores` | store | 1 | STABLE |

- **受控词表**：category ∈ health / weather / member / store（`ToolCategories` 常量，新增分类需评审改词表，随手拼写启动即拒）；
- **版本规则摘要**：name = 身份，version = 该身份下的契约修订号，**只增不减、任一时刻单一活跃版本**。新增可选参数 / 文案优化 → version +1 不换名；破坏性变更（必填参数增删 / 类型语义变更）→ **换新名** version 归 1（零流量红利：直接换名删旧、零并存期、零 DEPRECATED 观察期）。状态机单向流转 BETA → STABLE → DEPRECATED → 物理删除；完整规则见 [`design/工具分类版本状态元数据改造.md`](docs/工具分类版本状态元数据改造.md)；
- **目录端点**：`GET /gateway/tools`（请求头 `X-MCP-Token`，与 `/gateway/mcp` 同源鉴权）返回治理快照（name / category / version / state / description / readOnly / params 摘要，按注册序；DEPRECATED 工具 description 前缀「[已废弃]」；**不暴露 inputSchema**——那是标准端点 `tools/list` 的职责，两端重复生成必漂移）。目录是快照非协议握手，无 `tools/list_changed` 通知。

## 4. 知识库检索：与 HolaRAG 的协同

`search_knowledge_base` 是纯转发封装：参数校验 → 引擎检索 → 面向模型渲染，三步而已。

### 4.1 调用契约

```
search_knowledge_base(query, topK?, docGroup?)
  │ 规范化：空查询直接拒绝；topK 夹取 [1,5]，默认 3
  ▼
POST {rag-engine.base-url}/api/v1/retrieve          （connect 1s / read 1.5s）
  X-App-Id: mcp-servers          ← 调用方标识，入引擎检索审计
  X-User-Id / X-User-Scopes      ← 网关注入身份，原样透传
  {"query": "...", "topK": 3, "bizDomain": "cardio_health"?}
  ▼
HolaRAG：身份 → 可见域 → Qdrant + ES BM25 双路并行召回（过滤条件同构）
  → RRF 融合 → MySQL 回表校验 → 审计
  ▼
渲染：每条分片带 chunkId / 分数 / 章节路径 / 来源 docId；降级时明示实际通路
```

- **docGroup 只能收窄**：`bizDomain` 与引擎按身份算出的可见域**求交集**，不能扩大；请求不可见域时引擎返回 400（明确报参数非法，而非静默空集）；
- **超时预算对齐**：读超时（1.5s）大于引擎全链路预算（默认 800ms），保证能收到引擎「部分结果 + degraded」的响应，而不是本地超时断链。

### 4.2 错误与降级语义（不编造原则）

| 场景 | 行为 |
|---|---|
| query 空白 | 参数语义错误 → **-32602**（调用方错误归调用方错误码，不再混入 result 文本） |
| 引擎返回 401 / 403 / 429 | 映射为可读原因（身份未通过 / 无权访问 / 请求过频）的 `isError=true` 降级文案 |
| 引擎不可用 / 超时 | `result.isError=true` + 统一降级文案（「…暂不可用（原因摘要）。请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。」），**绝不本地伪造检索结果** |
| 引擎单路降级 | 结果文本明示「本次检索降级，实际通路 = {mode}」（结果内降级与 isError 正交，仍属成功调用） |
| 两路皆降级 | 引擎返回空集 + `mode=NONE`，工具如实透出 |

文档 ingestion 与知识库管理面（上传 / 列表 / 详情 / 编辑 / 软删 / 恢复 / 重建索引）全部在 HolaRAG 侧：
`POST /api/v1/documents` 与 `/api/v1/admin/documents/*`（详见 HolaRAG README §2.11）。

## 5. 安全设计

- **来源校验 fail-safe**：`mcp.gateway-auth.enabled=true` 且 token 未配置 → 拒绝全部调用（防误配裸奔）；凭证与网关控制面托管同源，生产经 Nacos 配置注入；
- **纵深防御**：绕过网关直连 `:6400/gateway/mcp`（无 X-MCP-Token）→ 401；标准 `/mcp` 不注册网关路由；`/gateway/mcp` 仅内网网段可达；
- **防自证身份**：userId 不出现在任何工具签名；身份只来自网关注入头（网关覆盖同名外部头，伪造无效）；
- **错误不泄露**：调用方错误走标准错误码（`-32600 / -32601 / -32602`），message 只含公开说明，零堆栈、零内部类名；工具执行失败统一 `result.isError=true` + 分档降级文案（可用性档 / 数据异常档 / 内部错误档，内部错误档 error 级日志全量堆栈但不外泄）；HTTP 401 响应体不含任何细节；
- **无凭证明文**：本服务不缓存、不记录任何令牌明文（凭证即焚由网关 log 阶段完成）。

## 6. 技术栈与工程结构

Java 17 · Spring Boot 3.3.4 · Spring AI 1.1.0-M3（`spring-ai-starter-mcp-server-webmvc`，Streamable HTTP）· Spring Cloud Alibaba Nacos（注册 + 配置）· actuator · Jackson · fastjson2 · Lombok

```text
src/main/java/com/jizuz/mcpserver
├── tools/        # @McpTool + @GatewayTool 双注解工具层：RagTool / WeatherTool / RightTool / LocationMapTool
│                 #   + GatewayToolDispatcher（双注解注册表 / catalog / 失败语义 / 观测）
│                 #   + GatewayTool 注解（治理元数据三要素）/ ToolCategories 受控词表
├── web/          # GatewayMcpController（/gateway/mcp 网关端点 + /gateway/tools 目录端点）
│                 #   + GatewayIdentityFilter / GatewayIdentity / GatewayIdentityContext（身份采集与透传）
├── client/       # RagEngineClient（HolaRAG HTTP 客户端，透传身份头）+ 请求 / 响应模型 + 异常
├── config/       # RagEngineProperties（引擎地址 / 超时）· NacosDelayedRegister
└── models/       # AppointReq 等工具参数模型
```

测试（纯 Mock，无外部依赖）：`GatewayToolDispatcherTest`（成对校验四条 fail-fast / 目录内容与顺序 / 失败语义 / 观测指标 / 真实 6 工具计数）、
`GatewayMcpControllerTest`（凭证 fail-safe / 报文校验 / 错误码映射 / 目录端点鉴权 / isError 形态）、
`RagToolTest`（参数规范化 / 收窄透传 / 降级透出 / isError 不编造断言）、
`WeatherToolTest`（超时网络异常 / 非法 JSON / 正常响应三分支）。

## 7. 快速开始

```bash
# 依赖：Nacos :8848（注册 + 配置）
#       HolaRAG 引擎（检索工具需要；不可用时仅检索工具明确报错，服务正常启动）
#       —— 无 MySQL / RocketMQ / Qdrant / ES 等任何数据依赖

# 关键配置（application.yml 或 Nacos：mcp-tool-server.yml）
#   rag-engine.base-url            # HolaRAG 地址（默认 http://127.0.0.1:6300）
#   rag-engine.*-timeout-millis    # 超时（connect 1000 / read 1500）
#   weather.api-url                # 天气 API（默认 wttr.in）
#   weather.*-timeout-millis       # 天气超时（connect 1000 / read 3000，超时预算钳制防无限挂起）
#   mcp.gateway-auth.enabled       # true 且 token 为空 → fail-safe 全拒
#   mcp.gateway-auth.token         # 与 DubheHub 控制面凭证托管同源

mvn spring-boot:run   # :6400；/mcp 标准 · /gateway/mcp 网关直连 · /gateway/tools 目录 · /actuator/health+metrics
mvn test              # 54/54 全绿（纯 Mock：Weather 4 / Dispatcher 27 / Rag 6 / Controller 17）

# 冒烟要点：GET /gateway/tools（带 X-MCP-Token）→ 6 工具 / 4 分类 / 全 STABLE / 版本 "1"；
#           标准端点 tools/list → 6 工具全部在场（双注解最关键回归）；
#           /actuator/metrics/mcp.tool.call → tag（tool/category/outcome）完整、调用计数 +1
```

## 8. 相关项目与文档

| 项目 | 说明 |
|---|---|
| DubheHub | 统一网关（APISIX + 控制面）：验签 / L1-L2 行级权限 / 限流熔断 / 凭证托管即焚 / 审计 |
| YiBot | LangGraph 多 Agent 医疗问诊平台（工具调用方）；网关对接全景见其 `docs/网关对接改造.md` |
| HolaRAG | RAG 引擎：权限模型 §7.1 / 检索链路 §2.4 / 知识库管理面 §2.10 |
| Chatte | React 19 前端（独立仓库） |

本仓库设计文档：[`design/RAG引擎接入改造.md`](docs/RAG引擎接入改造.md)（RAG 能力迁出与薄层化的完整方案与职责边界）、
[`design/工具分类版本状态元数据改造.md`](docs/工具分类版本状态元数据改造.md)（工具治理元数据 / 统一失败语义 / 观测的完整方案）。
