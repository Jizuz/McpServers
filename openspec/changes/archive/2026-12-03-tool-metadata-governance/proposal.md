# 提案：工具分类、版本与状态元数据改造

> 来源设计文档：`design/工具分类版本状态元数据改造.md`（设计定稿，本提案为其 OpenSpec 化落地）
> 前提：当前系统**零流量** → 不设兼容过渡、不保留旧口径、不做灰度，按最优解一次性到位。

## 背景动因

1. **无治理元数据**：6 个 MCP 工具方法平铺，无分类、无版本、无状态。网关与调用方（DubheHub）无法按业务域理解、筛选、治理工具；工具契约变更无运行时痕迹，变更历史只能靠 git 考古；无法区分试验 / 稳定 / 废弃。
2. **失败语义混乱**：三类失败（下游故障 / 参数语义错误 / 内部错误）混在 result 文本里，调用方不可区分——模型可能把「检索失败：…」当正常内容继续推理甚至编造。
3. **`WeatherTool` 无超时（P0 缺陷）**：`new RestTemplate()` 无超时设置，单次调用可无限挂起，拖死线程与网关预算；`catch (Exception)` 一把抓导致解析错误与网络错误混为一谈。
4. **目录可见性缺失**：网关直连协议（`POST /gateway/mcp`，简化 JSON-RPC）没有 `tools/list` 等价物，DubheHub 侧只能看代码或问人。
5. **注册健壮性缺陷**：工具重名时 `LinkedHashMap.put` 静默覆盖，重名漂移无任何报警。
6. **死代码**：`RestTemplateConfig` 提供无超时 `RestTemplate` bean，经全工程检索确认无任何注入方，留着会被未来误用为「无超时模板」。

**为什么现在落地**：零流量窗口期是统一失败语义、改工具名、删旧口径的唯一零成本时机；等有流量后每项都要付兼容代价。

## 当前现状

- **双端点共享同一套工具方法**：`/mcp`（标准 MCP，Spring AI 1.1.0-M3 自动装配）与 `/gateway/mcp`（网关直连简化 JSON-RPC，`GatewayMcpController` + `GatewayToolDispatcher` 自研分发）。
- **6 个工具**：`search_knowledge_base`（RagTool）、`queryWeather`（WeatherTool，camelCase，唯一未显式声明 name 的工具）、`get_right_list` / `valid_right` / `appoint_service`（RightTool）、`get_nearby_stores`（LocationMapTool）。
- **注解机制源码级验证结论（关键）**：mcp-annotations 0.5.1 的工具属性读取链使用 `method.getAnnotation(McpTool.class)`（JDK 原生，不解析元注解）——若 `@GatewayTool` 元注解 `@McpTool`，标准端点会**静默丢工具**。因此必须采用**方法级双注解**（每个工具方法同时直接标注 `@McpTool` + `@GatewayTool`），成对性由启动期校验兜底。
- **既有失败行为**：网关端点工具异常统一包装 `ToolInvocationException` → -32603；RagTool 失败返回普通 String 文本（无 isError 标记）；标准端点工具异常则被框架包装为 `isError=true`——两端点现状语义本就不一致。
- **既有测试**：`GatewayToolDispatcherTest` / `RagToolTest` / `GatewayMcpControllerTest` 三个测试类，无 `WeatherToolTest`。
- **RAG 引擎接入已完成**（`RagEngineClient` 带超时客户端 + 降级通路标注），是本改造失败语义统一范式的来源。

## 目标与非目标
✅ 本次目标（可验证、本次必须落地）
- 6 个工具方法全部升级为**双注解体系**：`@McpTool`（协议身份，工具名唯一权威来源）+ `@GatewayTool`（治理元数据：category / version / state）
- 新增 `@GatewayTool` 注解（含 `ToolState` 枚举：BETA → STABLE → DEPRECATED）与 `ToolCategories` 受控词表（health / weather / member / store）
- `GatewayToolDispatcher` 四条启动期 fail-fast 校验：①双注解成对 ②工具名唯一（替换静默覆盖）③category ∈ 词表 ④version 匹配 `^\d+$`
- 新增 `GET /gateway/tools` 目录端点（复用 `X-MCP-Token` 鉴权），暴露 name / category / version / state / description / readOnly / params 摘要
- **失败语义统一**（两端点对齐）：调用方错误 → HTTP 401 / -32600 / -32601 / -32602（工具内参数语义校验 `IllegalArgumentException` 转译为 -32602）；工具执行失败（下游可用性故障 / 内部异常）→ `result.isError=true` + 诚实降级文案
- 降级四原则全工具落地：不编造、不对身份失败降级、降级必须可见、只对可用性故障降级
- `WeatherTool` 超时修复：connect 1000ms / read 3000ms 可配置客户端，异常三档（网络 / 数据异常 / 内部错误）；**删除** `RestTemplateConfig` 死代码
- `queryWeather` 显式声明 `name = "get_weather"`，与其余工具 snake_case 命名统一（零流量改名零成本）
- 观测落地：`invoke` 日志结构化 tag（tool / category / version / state / outcome）+ Micrometer `mcp.tool.call` Timer/Counter（tag: tool / category / outcome）

❌ 非目标（明确本次不做，控制范围蔓延，后续迭代）
- 熔断（Resilience4j）——无流量 = 无失败率基线，任何阈值都是拍脑袋
- 灰度 / 兼容过渡 / 旧口径保留——零流量红利，直接到位
- 目录端点过滤参数（`?category=` / `?state=`）与分页——触发条件为工具上百或调用方需会话级子集注入
- 工具级调用权限（category × 调用方白名单）——目录数据结构已预留
- `DEPRECATED` 下线流程（观察期 → 目录摘除 → 物理删除）——当前无工具进入该状态
- 天气结果 TTL 缓存降级、`appoint_service` 幂等键——依赖真实流量分布 / 真实预约 API 契约
- 按 category 拆分多 MCP server、标记接口双向契约——规模化演化路径，触发条件未到

## 能力清单

### 新增能力
- `tool-governance-metadata`：工具治理元数据体系——分类（受控词表）、版本（单活跃版本规则）、状态（生命周期）三要素的注解声明、启动期校验与目录暴露；覆盖 `GET /gateway/tools` 目录端点与版本变更规则
- `tool-failure-semantics`：统一失败语义——调用方错误（401 / -32600 / -32601 / -32602）与工具执行失败（`isError=true` + 降级文案）的分层；降级四原则；超时预算（RAG 引擎 / 天气 API）；含 WeatherTool 超时修复与 RestTemplateConfig 删除
- `tool-observability`：工具调用观测——结构化日志 tag 与 Micrometer `mcp.tool.call` 指标（outcome 维度区分 ok / degraded / internal_error）

### 修改已有能力
- `tool-dispatch`（现有网关分发行为，随本变更升级）：`GatewayToolDispatcher` 双注解成对识别、四条启动校验、`IllegalArgumentException` → -32602 转译、工具异常 → isError 形态、`catalog()` 出口（规格随 `tool-governance-metadata` 一并成文）
- `weather-query`（现有天气查询行为）：超时客户端 + 异常三档 + `isError` 降级文案 + 工具名改 `get_weather`（规格归入 `tool-failure-semantics`）
- `knowledge-base-search`（现有知识库检索行为）：`RagEngineException` → `isError=true` 模板文案、`query` 空白 → -32602（规格归入 `tool-failure-semantics`）

### 下线移除能力
- `rest-template-config`：`config/RestTemplateConfig.java`（无超时 RestTemplate bean，全工程无注入方）——死代码删除，下线时机即本次变更合入


## 纳入范围 / 排除范围
### 纳入范围
- 源码 10 个文件（新增 2、修改 7、删除 1）：
  1. `tools/GatewayTool.java`（**新增**：治理注解 + ToolState 枚举）
  2. `tools/ToolCategories.java`（**新增**：分类受控词表常量）
  3. `tools/GatewayToolDispatcher.java`（修改：ToolMeta/ToolEntry、双注解识别、四条启动校验、-32602 转译、isError 形态、catalog()、日志/指标 tag）
  4. `web/GatewayMcpController.java`（修改：`GET /gateway/tools`、`ToolInvocationException` 处置 -32603 → `result.isError=true`）
  5. `tools/RagTool.java`（修改：双注解、isError 模板文案、query 空白抛 IllegalArgumentException、返回类型 String → Object）
  6. `tools/WeatherTool.java`（修改：双注解 + `name="get_weather"`、超时客户端、异常三档、返回类型 String → Object）
  7. `tools/RightTool.java`（修改：三方法补双注解 + @McpAnnotations 诚实语义）
  8. `tools/LocationMapTool.java`（修改：补双注解）
  9. `config/RestTemplateConfig.java`（**删除**）
  10. `resources/application.yml`（修改：`weather.connect-timeout-millis` / `weather.read-timeout-millis`、actuator metrics 暴露）
- 测试：新增 `WeatherToolTest`；扩展 `GatewayToolDispatcherTest` / `GatewayMcpControllerTest` / `RagToolTest`
- 文档：README 同步（目录端点说明、isError 失败语义、版本规则摘要，指向设计文档）
- 依赖变化：**无**（Micrometer 随 actuator 传递依赖已就位；不引入 Resilience4j）

### 排除范围
- DubheHub 侧对 `result.isError` 的消费改造（协同项，另行排期，不阻塞本变更）
- 网关整体工具预算总上限值（待与 DubheHub 对齐后回填设计文档 §4.4，遗留项）
- 非阻塞优化建议（登记 issue，不阻塞 PR 合并）

## 依赖项
- **框架既有版本**（已源码级验证，升级风险见风险预判）：Spring AI 1.1.0-M3、mcp-annotations 0.5.1、mcp-core 0.14.0
- **RAG 引擎**（已就位，`design/RAG引擎接入改造.md`）：超时预算与降级原则的来源；引擎可用性不影响本改造交付，仅影响冒烟验收第 4 条
- **天气 API**（第三方公网，现状依赖）：本次仅加超时与异常分档，不更换供应商
- **DubheHub（协同项）**：需消费 `result.isError` 并驱动降级话术；零流量 ⇒ 两端可同步改；目录端点文档随本改造同步给网关侧
- **配置变更**：`application.yml` 新增 `weather.connect-timeout-millis` / `weather.read-timeout-millis` 与 actuator 暴露配置（均带默认值，无外部配置中心依赖）
- **数据迁移**：无（纯代码改造，零存储变更）

## 待确认问题
- 网关整体工具预算总上限值未定（超时预算表缺总上限锚点）——**遗留项**，与 DubheHub 对齐后回填设计文档 §4.4，不阻塞本次实施
- DubheHub 消费 `isError` 的落地时间点——协同项，两端零流量可同步改；本变更先行交付服务端语义

## 初步风险预判
- **注解读取行为随框架升级漂移**：Spring AI / mcp-annotations 未来版本可能改变注解扫描语义。双注解方案不依赖框架合并注解行为，成对校验 + 标准端点 `tools/list` 冒烟对账双保险（粗粒度，详见 design 阶段）
- **`isError` 对 DubheHub 是新报文形态**：若网关侧把 `isError=true` 的文本当正常内容，降级语义失效——协同项跟踪
- **删除 `RestTemplateConfig`**：已全工程检索确认无注入方；编译 + 全量测试兜底
- **公网天气 API 长期劣化**：`get_weather` 降级率上升——超时可配 + `mcp.tool.call` 指标（outcome=degraded）持续可观测

## 验收信号
1. `mvn test` 全绿（含新增 `WeatherToolTest` 与三处扩展用例）
2. 启动后 `GET /gateway/tools`（带 `X-MCP-Token`）→ 6 个工具、4 个分类、全部 `STABLE`、版本均为 `"1"`
3. 标准端点 MCP `initialize` + `tools/list` → **6 个工具全部在场**（双注解未把工具从标准端点弄丢——本次改造最关键回归）
4. 停掉 RAG 引擎后调用 `search_knowledge_base` → 网关响应 `result.isError=true`、~1.5s 内返回（引擎超时生效）
5. `weather.api-url` 改为不可达地址调用 `get_weather` → `isError=true`、~1s 内返回（connect 超时生效，替换此前「无限挂起」）
6. 传空 `query` 调 `search_knowledge_base` → `-32602`（参数语义校验归位）
7. `/actuator/metrics/mcp.tool.call` 可查询（tag: tool / category / outcome 完整）

