# 技术方案：工具分类、版本与状态元数据改造

<!--
本方案基于前面Proposal、Spec评审结论编写；
只在Proposal、Spec评审通过之后才进入本阶段；
方案评审对齐后再开发，禁止在CR阶段讨论架构、方案分歧。
技术栈默认：Java17 + SpringCloud Alibaba + RocketMQ5.x + Seata + Redis + MySQL + Sentinel
-->

## 上下文

- 关联提案：`openspec/changes/tool-metadata-governance/proposal.md`
- 关联规格：`specs/tool-governance-metadata/spec.md`、`specs/tool-failure-semantics/spec.md`、`specs/tool-observability/spec.md`
- 源设计文档：`design/工具分类版本状态元数据改造.md`（§1.2 注解机制源码级验证、§2 元数据模型、§3 注册分发目录、§4 失败语义、§5 实施清单——本方案为其浓缩落地版）
- 关联文档：`design/RAG引擎接入改造.md`（RagTool 纯转发形态与降级原则来源）
- **实际技术栈**（与模板默认栈不同，见方案备注）：Java 17 + Spring Boot（单体 MCP server）+ Spring AI 1.1.0-M3（标准 `/mcp` 端点自动装配）+ mcp-annotations 0.5.1 + mcp-core 0.14.0 + RestTemplate + fastjson2 + actuator/Micrometer。**无 MySQL / Redis / RocketMQ / Seata / Sentinel**。
- 存量情况：6 个工具方法、双端点共享、3 个既有测试类、**零流量**（不设灰度、不保留旧口径）
- **已源码级验证的框架事实**（非文档推断，方案成立的基石）：
  1. mcp-annotations 0.5.1 工具属性读取链（`AbstractMcpToolProvider#doGetMcpToolAnnotation`）使用 `method.getAnnotation(McpTool.class)`，**不解析元注解** → 治理注解元注解协议注解的组合会导致标准端点**静默丢工具**
  2. 标准端点对返回类型 `McpSchema.CallToolResult` 的结果**原样透传**、`String` 包装文本块（`convertValueToCallToolResult`）→ 「成功返 String / 失败返 isError」混用返回类型两端同构支持
  3. `McpSchema.CallToolResult` 具备 `isError` 字段与 `Builder#isError(...)`（mcp-core 0.14.0）→ 降级文案的官方通道，当前全项目未使用
  4. 标准端点框架把工具方法抛出的异常统一包装为 `isError=true`（`doGetToolCallException` = `Exception.class`）→ 网关端点对齐此行为的依据
  5. `RestTemplateConfig` bean 全工程无注入方；`WeatherTool.queryWeather` 无 `@McpTool.name`

## 目标 & 非目标
✅ 技术目标
- 双注解体系：`@McpTool`（协议身份）+ `@GatewayTool`（治理元数据 category / version / state），成对性启动期 fail-fast
- `GatewayToolDispatcher`：`ToolMeta` / `ToolEntry` 结构；四条启动校验；`IllegalArgumentException` → `InvalidParamsException`（-32602）；工具其他异常 → `isError=true` 形态；`catalog()` 目录出口；调用日志 / 指标 tag
- 新增 `GET /gateway/tools` 目录端点（鉴权复用 `authorized()`）
- 网关端点 `-32603` 历史口径废弃 → `result.isError=true`（与标准端点行为对齐）
- `WeatherTool`：超时客户端（connect / read 可配置、带默认值）+ 异常三档 + 显式 `name = "get_weather"`
- 删除 `RestTemplateConfig` 死代码
- 观测：Micrometer `mcp.tool.call` Timer + Counter、结构化日志五 tag
- **零新增依赖、零存储变更、10 个文件（新增 2 / 修改 7 / 删除 1）**

❌ 本次不做的技术改造
- 熔断（Resilience4j）——无失败率基线
- 目录过滤参数与分页、工具级权限（category × 白名单）
- 标记接口（ToolBean）双向契约、多 server 拆分
- 天气 TTL 缓存、`appoint_service` 幂等键
- inputSchema 生成（标准端点 `tools/list` 职责，两端重复生成必漂移）

## 方案选型与对比

### 选型一：治理注解与协议注解的关系（第一个设计决定）
- **方案A（✅ 选）方法级双注解直接标注**：每个工具方法同时直接标注 `@McpTool` 与 `@GatewayTool`
  - 优点：不依赖任何框架的合并注解行为，两端点工具发现语义由我方代码 + JDK 原生「直接标注」语义保证；`@GatewayTool` 刻意不元注解 `@McpTool`，从机制上杜绝「只标治理注解 → 标准端点静默丢工具」；漂移在启动瞬间暴露而非运行时丢失
  - 缺点：每个工具方法两条注解（仪式成本；6 工具 + 模板复制传播，可忽略）
- 方案B（❌ 否决）`@GatewayTool` 元注解 `@McpTool` + 分发器用 `findMergedAnnotation`：源码验证发现链是两段式——检测阶段（`AnnotationUtils.findAnnotation`）支持元注解，但属性读取阶段（`method.getAnnotation`）**不支持** → 只标 `@GatewayTool` 的方法被收进 bean 名单却不生成 ToolSpecification → 标准端点静默丢工具（本方案要消灭的事故形态）
- 方案C（❌ 否决）仅 `@GatewayTool` + 赌未来框架支持元注解：同 B 的否决理由，且把核心语义建立在未验证的框架行为上

### 选型二：Dispatcher 的工具 bean 发现机制
- **方案A（✅ 选）保留宽收集**：构造器接收 `List<Object>`（Spring 容器全量收集 + `GatewayMcpController` 构造时传入）
  - 优点：新增工具类零注册零配置；失败模式全部收敛为「可检测」——注解漏标/错标 → 启动 fail-fast，类未注册 bean → 两端**一致**丢失（标准端点 BPP 同样看不见，冒烟对账兜底），不存在「只在一端丢」的中间态；单测直传对象列表，无需起 Spring 上下文；既有初始化时序结论（tools < web 字母序先注册、ctor arg 先于依赖方）不受影响
  - 缺点：注入期触发全容器 singleton 创建；`List<Object>` 意图不透明（当前容器规模可忽略）
- 方案B（❌ 否决）标记接口 `implements ToolBean` + 窄注入：漏标接口 → 工具标准端点在场、网关端点 -32601（单端静默丢失）；若加第五条校验「有成对注解的 bean 必须实现接口」弥补，接口已无存在价值
- 方案C（❌ 否决）Dispatcher 注入 `ApplicationContext` 自扫：等价宽收集搬家 + 引入容器依赖；单测退化为需起上下文
- 方案D（❌ 否决）复用框架 `ToolCallback` 列表：目录元数据仍需自扫 → 两套按工具名索引的注册表须人工同步；M3 API 面不稳；失败语义定制受框架固定包装行为约束

### 选型三：WeatherTool HTTP 客户端
- **方案A（✅ 选）`RestTemplateBuilder` + `SimpleClientHttpRequestFactory` 显式超时**（对齐 `RagEngineClient` 客户端构建模式）：connect / read 均可配置、带默认值、环境变量可覆盖
- 方案B（❌ 否决）复用共享 `RestTemplate` bean：项目内唯一共享 bean（`RestTemplateConfig`）无超时且无注入方——删除而非复用
- 方案C（❌ 否决）迁移 WebClient / RestClient：超时配置等价、收益不抵迁移面


## 架构设计

```mermaid
flowchart LR
    subgraph 调用方
        DUB[DubheHub]
    end
    subgraph mcp-server
        subgraph 标准端点
            MCP["POST /mcp（Spring AI 自动装配）"]
            AUTO["注解扫描 → ToolSpecification<br/>(只识别直接标注的 @McpTool)"]
        end
        subgraph 网关直连端点
            GW["POST /gateway/mcp"]
            TOOLS["GET /gateway/tools（新增）"]
            DISP["GatewayToolDispatcher<br/>双注解成对识别 + 四条启动校验<br/>registry: name → ToolEntry(bean, method, ToolMeta)"]
        end
        subgraph 工具层
            RAG["RagTool · search_knowledge_base<br/>(health)"]
            WEA["WeatherTool · get_weather<br/>(weather)"]
            RIG["RightTool · get_right_list / valid_right / appoint_service<br/>(member)"]
            LOC["LocationMapTool · get_nearby_stores<br/>(store)"]
        end
        OBS["观测：日志五 tag + Micrometer mcp.tool.call"]
    end
    DUB -- 标准MCP JSON-RPC --> MCP
    DUB -- 简化JSON-RPC --> GW
    DUB -- 目录查询(X-MCP-Token) --> TOOLS
    MCP --> AUTO
    AUTO -- 反射调用 --> 工具层
    GW --> DISP
    DISP -- 反射调用 --> 工具层
    TOOLS -- catalog()快照 --> DISP
    DISP -- 每次调用 --> OBS
```

**启动链路**（一次性，fail-fast）：
1. Spring 容器装配 → 工具 bean 宽收集注入 `GatewayMcpController` → 构造 `GatewayToolDispatcher`
2. `getDeclaredMethods()` 扫描 → 双注解成对识别（`method.getAnnotation` 各取一次，均 null 则跳过；只其一 → `IllegalStateException`）
3. 四条校验（成对 / 重名 `registry.containsKey` / category ∈ `ToolCategories` 词表 / version 匹配 `^\d+$`）→ `ToolMeta` 构建（params 摘要扫描期缓存）→ `LinkedHashMap` 按注册序入表 → 启动日志（工具数、分类汇总）

**网关调用链路**（`POST /gateway/mcp`）：
1. 鉴权（401）→ JSON-RPC 报文校验（-32600）→ 工具名查找（-32601）→ 参数绑定（-32602）
2. `method.invoke`：抛 `IllegalArgumentException`（参数语义校验）→ 捕获转 `InvalidParamsException` → **-32602**
3. 抛其他异常 → 捕获转 `CallToolResult(isError=true)` + 分档文案；error 日志全量堆栈
4. 成功 → `normalize()`：`String` 包装文本块 / `CallToolResult` 原样透传
5. 观测：日志 tag（tool / category / version / state / outcome）+ `mcp.tool.call` Timer / Counter

## 存储设计
### MySQL表变更
- **无**。纯代码改造，工具元数据随代码声明（「代码即数据」），目录端点运行时从注册表内存快照输出。工具治理变更走代码评审 + git 历史，不落库。
### Redis缓存设计
- **无**。注册表为启动期构建的只读内存结构，运行期无缓存一致性问题。
### ES/其他存储（按需）
- **无**。指标由 `/actuator/metrics` 抓取式消费（Prometheus 模式），本服务不自建指标存储。

## 接口契约

### 新增：`GET /gateway/tools`（目录端点）
- 鉴权：请求头 `X-MCP-Token`（与 `POST /gateway/mcp` 同一把 token，复用 `authorized()`）；无 / 错 token → HTTP 401 空体
- 响应 200：JSON 数组，**按工具注册序**：

```json
[
  {
    "name": "search_knowledge_base",
    "category": "health",
    "version": "1",
    "state": "STABLE",
    "description": "健康科普知识库检索工具……",
    "readOnly": true,
    "params": [
      {"name": "query",    "required": true,  "description": "用户健康科普问题……"},
      {"name": "topK",     "required": false, "description": "返回TopK文档片段……"},
      {"name": "docGroup", "required": false, "description": "文档分组过滤……"}
    ]
  }
]
```

- 字段来源：`readOnly` ← `@McpTool.McpAnnotations.readOnlyHint`；`params` 摘要 ← 方法参数 + `@McpToolParam`（扫描期缓存进 `ToolMeta`，运行时零反射开销）
- **明确不暴露 `inputSchema`**（JSON Schema 生成是标准端点 `tools/list` 职责，两端重复生成必漂移）
- 目录是快照不是协议握手：无 `tools/list_changed` 通知

### 修改：`POST /gateway/mcp` 工具执行失败形态（破坏性，零流量直换）
| 场景 | 旧形态 | 新形态 |
| --- | --- | --- |
| 工具内参数语义校验失败（`IllegalArgumentException`） | `ToolInvocationException` → -32603 | `InvalidParamsException` → **-32602** |
| 工具其他异常（bug / 契约破坏） | `ToolInvocationException` → -32603 | **`result.isError=true`** + 降级 / 内部错误文案（error 日志全量堆栈） |
| 鉴权 401 / -32600 / -32601 / 参数绑定 -32602 | 不变 | 不变 |

### 修改：工具方法签名
- `RagTool.searchKnowledgeBase` / `WeatherTool.queryWeather`：返回类型 `String → Object`（成功返 String、失败返 `CallToolResult(isError=true)`，两端点框架已验证同构支持）
- `RightTool` / `LocationMapTool`：已返回 `CallToolResult`，签名不动

### 新增配置（`application.yml`，均带默认值）
```yaml
weather:
  connect-timeout-millis: 1000
  read-timeout-millis: 3000
management:
  endpoints:
    web:
      exposure:
        include: health,metrics
```

## 异步流程设计
- **无**。本次改造全部为同步调用链（HTTP 请求 → 分发 → 反射调用 → 返回）；无消息投递、无定时任务、无回调通知。

## 分布式事务 & 一致性策略
- **无分布式事务**（单进程内改造，不涉及跨服务写）。
- 一致性策略：**启动期强一致**——四条校验保证注册表与注解声明一致（漂移在启动瞬间暴露）；运行期注册表只读（`LinkedHashMap` 启动期写入后仅读），无运行期一致性问题。
- 两端点一致性由「双注解 + 同一套 bean」结构性保证：标准端点只认 `@McpTool`、网关端点要求成对——冒烟 `tools/list` 与目录对账兜底。

## 限流、熔断、降级（Sentinel）
- 限流：**无**（零流量）；未引入 Sentinel。
- 熔断：**明确不做**——无流量 = 无失败率基线，任何阈值都是拍脑袋。第二阶段触发条件：单一下游 5 分钟降级率 > 10% 且持续。
- 降级（本方案核心内容之一）：
  - 失败形态：`result.isError=true` + 分档文案（可用性档 / 数据异常档 / 内部错误档），统一模板「{工具中文名}暂不可用（{原因摘要}）。请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。」
  - 超时预算钳制（替代熔断的可用性底线）：RAG 引擎 connect 1000ms / read 1500ms；天气 API connect 1000ms / read 3000ms（可配置、环境变量覆盖）
  - `WeatherTool` 异常三档：`RestClientException`（网络/超时/不可达）→ 可用性档文案；`JSONException`（响应体非法 JSON）→「服务数据异常」文案；其他 `RuntimeException` → 抛出走内部错误档（不再 `catch (Exception)` 一把抓）
  - 观测兜底：`mcp.tool.call` 指标 `outcome=degraded` 持续可观测降级率

## 数据迁移 & 灰度策略
- **零流量：无存量数据、无存量调用方、无灰度、无切流、无数据库脚本、无双写。**
- 配置默认值内嵌（`weather.*` 带默认值），无外部配置中心依赖，部署即生效。
- 破坏性口径（-32603 → isError、工具名 queryWeather → get_weather、返回类型放宽）在零流量前提下直接替换，无迁移窗口。

## 风险点、降级、回滚方案
> 重点：必须明确回滚路径，上线前确认可回滚

| 风险 | 影响等级 | 降级方案 | 回滚方式 |
| ---- | -------- | -------- | -------- |
| Spring AI / mcp-annotations 升级改变注解读取行为 | 中 | 双注解不依赖框架合并注解行为；成对校验 + 标准端点 `tools/list` 冒烟对账双保险 | git revert + 重新部署（纯代码，无数据 / 协议状态残留） |
| `isError` 对 DubheHub 是新报文形态，网关侧误当正常内容 | 中 | 协同项：DubheHub 消费 `result.isError` 驱动降级话术；目录端点文档随本变更同步给网关侧 | DubheHub 侧同步回滚（两端零流量可同步） |
| 删除 `RestTemplateConfig` 存在隐式依赖（反射 / XML 装配） | 低 | 已全工程检索无注入方；编译 + 全量测试兜底 | git revert 恢复文件 |
| 公网天气 API 长期劣化，`get_weather` 降级率上升 | 低 | 超时可配（`weather.read-timeout-millis`）+ `outcome=degraded` 指标持续可观测 | 配置调参，无需回滚代码 |
| 启动校验误伤（正常方法被 fail-fast） | 低 | 校验只作用于「标注了任一注解」的方法，无注解方法不进入扫描分支 | git revert |
| `DEPRECATED` 状态当前无消费方 | 低 | 语义成本近零，治理语义先行于需求（避免有流量后补协议） | 不需要（无行为变化） |

**回滚总体结论**：本变更 = 纯代码 + 带默认值配置 → 回滚 = **单提交 git revert + 重新部署**，无数据修复脚本、无协议状态迁移、无配置中心残留、无下游协同回滚强依赖（DubheHub 侧协同项独立回滚）。✅ 可回滚性上线前确认。


## 监控、日志、告警
- 结构化日志：工具调用日志携带 tag：`tool` / `category` / `version` / `state` / `outcome`（ok / degraded / internal_error）；内部错误档 error 级 + 全量堆栈
- Micrometer：`mcp.tool.call` Timer（duration）+ 同名 Counter（tag: tool / category / outcome）
- 指标暴露：`/actuator/metrics`（`management.endpoints.web.exposure.include: health,metrics`）
- 告警：**无**（零流量无基线；第二阶段有流量后配置降级率 / 超时率告警阈值）
- 链路追踪：未引入（traceId 随日志 MDC 既有行为，不本次范围）

## 测试方案
- 单元测试（4 个测试类，TDD 红-绿顺序执行）：
  - `GatewayToolDispatcherTest`：① 只标 `@GatewayTool` → 构造抛 `IllegalStateException`；② 只标 `@McpTool` → 同；③ 工具名重复 → 抛；④ `category` 不在词表 → 抛；⑤ `version` 非数字 → 抛；⑥ `catalog()` 内容与顺序（name / category / version / state / params 摘要）；⑦ 工具抛 `IllegalArgumentException` → `InvalidParamsException`；⑧ 工具抛其他异常 → `isError=true` 结果；⑨ `CallToolResult` 透传 / `String` 包装（既有回归）
  - `GatewayMcpControllerTest`：① `GET /gateway/tools` 无 token / 错 token → 401；② 正确 token → 目录数组结构校验；③ 工具执行异常 → 响应 `result.isError=true`（不再 -32603）；④ -32600 / -32601 / -32602 既有回归
  - `RagToolTest`：① 引擎抛 `RagEngineException` → `isError=true` 且文案含「不要编造」；② `query` 空白 → `IllegalArgumentException`；③ 成功 + `degraded=true` → 正文含通路提示（既有回归）
  - `WeatherToolTest`（**新增**）：① mock `RestTemplate` 抛 `ResourceAccessException` → `isError=true` + 网络文案；② 响应体非法 JSON（`JSONException`）→ `isError=true` + 数据异常文案；③ 正常响应 → 文本格式断言
- 集成测试：无独立集成套件，以下手工冒烟替代
- 冒烟验收（手工，**第 3 条为本次改造最关键回归**）：
  1. `mvn test` 全绿
  2. 启动后 `GET /gateway/tools`（带 `X-MCP-Token`）→ 6 工具、4 分类、全部 `STABLE`、版本均为 `"1"`
  3. 标准端点 MCP `initialize` + `tools/list` → **6 个工具全部在场**（验证双注解没有把工具从标准端点弄丢——§1.2 修正要防的事故）
  4. 停掉 RAG 引擎后调用 `search_knowledge_base` → `result.isError=true`、~1.5s 内返回（引擎超时生效）
  5. `weather.api-url` 改为不可达地址调用 `get_weather` → `isError=true`、~1s 内返回（connect 超时生效，替换此前「无限挂起」）
  6. 传空 `query` 调 `search_knowledge_base` → `-32602`（参数语义校验归位）
- 压测：无（零流量）

## CR评审检查清单（blocker / 建议项，直接用于PR评审）
🔴 阻断项（不满足不能合并）
- 模板通用项适配声明：数据幂等 / 事务一致性 / 并发脏写 / SQL 慢查询 —— **本项目不适用**（无存储、无 MQ、单进程同步链路、注册表运行期只读）；PR 描述需显式声明不适用原因，不得留空
- **双注解成对性**：所有 `@McpTool` 工具方法必须同时标注 `@GatewayTool`（反之亦然）；`@GatewayTool` 不得元注解 `@McpTool`（防标准端点静默丢工具的机制性陷阱）
- **四条启动校验齐全且 fail-fast**：成对 / 重名 / category 词表 / version 格式；异常信息携带方法签名；重名校验必须替换既有 `LinkedHashMap.put` 静默覆盖路径
- **失败语义迁移完整**：网关端点 `ToolInvocationException` → -32603 路径删除或改写为 `result.isError=true`；`IllegalArgumentException` → `InvalidParamsException`（-32602）转译落地
- **WeatherTool 超时必须落地**：connect / read 均有默认值且可配置；PR 中不得出现任何无超时 HTTP 客户端构造；`RestTemplateConfig` 必须删除（防死代码复活为「无超时模板」）
- **降级文案合规**：`isError=true` 文案遵守统一模板且含「不要编造」语义；内部错误档 error 级日志保留全量堆栈（不吞异常）
- **标准端点回归证据**：冒烟 `tools/list` 6 工具全部在场的记录 / 截图附于 PR（本次最关键回归）
- **回滚路径可用**：单提交 git revert + 重新部署即可回滚；无数据 / 协议状态残留
- **安全基线**：目录端点鉴权复用 `authorized()`（与 `POST /gateway/mcp` 同源）；指标 tag 仅治理维度，无用户标识 / 敏感数据泄露

🟡 优化建议项（不阻塞合并，登记issue后续迭代）
- 标记接口反向断言（`implements ToolBean` 却零成对注解方法 → 启动 fail-fast）——多团队贡献同一仓库时采纳（翻盘判据是贡献者数量而非工具数量）
- 目录端点过滤参数（`?category=` / `?state=`）与分页——工具上百或 DubheHub 需会话级子集注入时
- 天气结果 TTL 缓存降级——依赖真实流量分布决定 TTL
- `appoint_service` 幂等键——接真实预约 API 时随契约一并设计（`idempotentHint` 届时改判）
- 熔断（Resilience4j）——单一下游 5 分钟降级率 > 10% 且持续
- 网关整体工具预算总上限——与 DubheHub 对齐后回填超时预算表


## 上线步骤
1. 配置/脚本先行：`application.yml` 新增 `weather.connect-timeout-millis` / `weather.read-timeout-millis` / actuator 暴露清单（均带默认值，随代码同 PR 合入；无独立脚本）
2. 灰度放量：**不适用**（零流量系统，无灰度、无白名单、无切流——直接全量）
3. 全量上线：合并 → 部署 → 启动期四条校验通过（fail-fast 绿灯即注册表健康）→ 冒烟六条逐项验证（重点第 3 条标准端点 `tools/list` 对账）
4. 上线后观测窗口：`/actuator/metrics/mcp.tool.call` 确认指标与 tag 就位；DubheHub 侧确认目录端点可访问、`isError` 消费排期落地；无异常即关闭变更

## 方案备注
- 技术栈差异声明：cust-schema design 模板默认栈为「Java17 + SpringCloud Alibaba + RocketMQ5.x + Seata + Redis + MySQL + Sentinel」，本项目实际为**单体 Spring Boot MCP server**（Spring AI 1.1.0-M3 + mcp-annotations 0.5.1 + mcp-core 0.14.0）——模板中存储 / 事务 / 异步 / 限流熔断章节按「无 / 不做」显式声明处理，未擅自虚构
- 实施状态表、规模化演化路径（§8 三段式）、标记接口翻盘判据、备选方案否决记录的完整版见源设计文档 `design/工具分类版本状态元数据改造.md`
- 协同团队：DubheHub（`result.isError` 消费 + 降级话术 + 目录端点文档接收）
- 全部框架事实引用均来自源码级验证（源设计文档文末附录 6 条），非文档推断

