# 开发任务清单
<!--
基于Proposal、Spec、Design评审完成后生成；
任务粒度适合单PR，尽量小PR，避免大PR造成CR卡点；
每个任务尽量独立、可自测、可合并；
标记负责人、优先级、预估工时、关联spec
-->

> **TDD 强制约定**：每个任务严格按「红（写失败测试并确认失败原因正确）→ 绿（最小实现让测试通过）→ 重构（测试保持绿）」执行；先测试后实现，禁止无失败测试先写实现。每完成一个任务勾选对应项再进入下一个。

## 任务列表
| 序号 | 任务描述 | 关联spec | 优先级 | 预估工时 | 交付物 | 依赖任务 |
| ---- | -------- | -------- | ------ | -------- | ------ | -------- |
| 1 ✅ | 新增 `GatewayTool` 注解（含 `ToolState` 枚举）+ `ToolCategories` 受控词表 | tool-governance-metadata | P0 | 0.5h | `tools/GatewayTool.java`、`tools/ToolCategories.java` | - |
| 2 ✅ | Dispatcher 双注解成对识别 + 四条启动校验（fail-fast） | tool-governance-metadata | P0 | 2h | `GatewayToolDispatcherTest` 用例①–⑤ + Dispatcher 改造 | 1 |
| 3 ✅ | Dispatcher `ToolMeta` 构建 + `catalog()` 目录出口 | tool-governance-metadata | P0 | 1.5h | `GatewayToolDispatcherTest` 用例⑥ + `catalog()` 实现 | 2 |
| 4 ✅ | Dispatcher 失败语义：`IllegalArgumentException` → -32602、其他异常 → `isError=true` | tool-failure-semantics | P0 | 1.5h | `GatewayToolDispatcherTest` 用例⑦⑧⑨ + `invoke` 改造 | 3 |
| 5 ✅ | Controller 新增 `GET /gateway/tools`（鉴权复用 + 目录快照） | tool-governance-metadata | P0 | 1h | `GatewayMcpControllerTest` 用例①② + 端点实现 | 3 |
| 6 ✅ | Controller 失败语义迁移：`ToolInvocationException` -32603 → `result.isError=true` | tool-failure-semantics | P0 | 1h | `GatewayMcpControllerTest` 用例③④ + 异常处置改写 | 4 |
| 7 ✅ | `RagTool`：双注解 + `RagEngineException` → isError 降级 + `query` 空白 → -32602 + 返回类型 `Object` | tool-failure-semantics | P0 | 1.5h | `RagToolTest` 三用例 + `RagTool` 改造 | 1, 4 |
| 8 ✅ | `WeatherTool`：超时客户端 + 异常三档 + `name="get_weather"` + 返回类型 `Object` | tool-failure-semantics | P0 | 2h | `WeatherToolTest`（新增，三用例）+ `WeatherTool` 改造 | 1, 4 |
| 9 ✅ | `RightTool` / `LocationMapTool` 补双注解（含 `@McpAnnotations` 诚实语义） | tool-governance-metadata | P1 | 1h | 两个工具类注解补齐 + 目录计数回归 | 1 |
| 10 ✅ | 删除 `RestTemplateConfig` + `application.yml` 配置项 | tool-failure-semantics | P1 | 0.5h | 文件删除 + 配置新增 | 8 |
| 11 ✅ | 观测：`invoke` 日志五 tag + `mcp.tool.call` Timer/Counter + actuator 暴露 | tool-observability | P1 | 1.5h | 日志 / 指标 / 配置落地 | 4 |
| 12 ✅ | README 同步 + 手工冒烟验收（六条，重点标准端点 `tools/list` 对账） | 全部 | P1 | 1h | README 更新 + 冒烟记录 | 1–11 |

### 任务细分说明
- **任务1（注解与词表基础）**：
  - 要点：`@GatewayTool` 按 design §2.1 定义——`@Target(METHOD)` + `@Retention(RUNTIME)` + `@Documented`；**刻意不元注解 `@McpTool`**（Javadoc 说明原因，防后人"优化"成元注解触发静默丢工具）；属性 `category()`（必填）、`version() default "1"`、`state() default STABLE`；`ToolCategories` 四常量：`HEALTH="health"` / `WEATHER="weather"` / `MEMBER="member"` / `STORE="store"`
  - 自测要点：纯声明无行为，编译通过即可；`mvn compile` 绿
- **任务2（成对识别与四条校验）**：
  - 要点：`getDeclaredMethods()` 扫描，`method.getAnnotation(McpTool.class)` 与 `method.getAnnotation(GatewayTool.class)` 各取一次；均 null 跳过；只其一 → `IllegalStateException`（信息含方法签名）；重名 → `IllegalStateException`（**替换现状 `LinkedHashMap.put` 静默覆盖**）；category 词表校验；version 匹配 `^\d+$`；`method.setAccessible(true)`
  - 自测要点（TDD 红）：先写 5 个失败测试——①只标 `@GatewayTool` → 构造抛 `IllegalStateException`；②只标 `@McpTool` → 同；③两个方法同名 → 抛；④`category="Member"`（拼写漂移）→ 抛；⑤`version="v1"` → 抛；确认失败原因是「实现尚不存在」
- **任务3（ToolMeta + catalog）**：
  - 要点：`ToolMeta(name, category, version, state, description, readOnly, params)` record；params 摘要自方法参数 + `@McpToolParam` **扫描期缓存**（运行时零反射）；`readOnly` ← `@McpTool.McpAnnotations.readOnlyHint`；`catalog()` 返回按注册序的 `List<Map<String,Object>>`；**不暴露 inputSchema**
  - 自测要点（TDD 红）：用例⑥——catalog 内容与顺序断言（name / category / version / state / params 摘要字段齐全）
- **任务4（Dispatcher 失败语义）**：
  - 要点：捕获 `IllegalArgumentException` → 包装 `InvalidParamsException`（-32602）；其他异常 → 构造 `CallToolResult(isError=true)` + 分档文案（可用性 / 内部错误）+ **error 级日志全量堆栈（不吞）**；`normalize()` 既有行为不动（`CallToolResult` 透传 / `String` 包装）
  - 自测要点（TDD 红）：⑦工具方法抛 `IllegalArgumentException` → 断言 `InvalidParamsException`；⑧抛 `RuntimeException` → 断言 `isError=true` 结果；⑨`CallToolResult` 透传 / `String` 包装（既有回归防退化）
- **任务5（目录端点）**：
  - 要点：`@GetMapping("/tools")` + `@RequestHeader X-MCP-Token`（required=false）+ `authorized()` 复用；错 token → `ResponseEntity.status(401).build()`；正确 → `ResponseEntity.ok(dispatcher.catalog())`
  - 自测要点（TDD 红）：①无 / 错 token → 401；②正确 token → 目录数组结构（6 字段 + params 摘要）
- **任务6（Controller 失败语义迁移）**：
  - 要点：删除 / 改写 `ToolInvocationException` → -32603 的既有处置为 `result.isError=true` 形态；既有 -32600 / -32601 / -32602 / 401 路径**不动**
  - 自测要点（TDD 红）：③工具执行异常 → 响应 `result.isError=true`（**不再 -32603**）；④-32600 / -32601 / -32602 既有回归
- **任务7（RagTool）**：
  - 要点：双注解成对（`category=ToolCategories.HEALTH`、`version="1"`、`state=STABLE`）；`RagEngineException` → `CallToolResult(isError=true)` 模板文案「{工具中文名}暂不可用（{原因摘要}）。请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。」；`query` 空白（`isBlank`）→ 抛 `IllegalArgumentException`；返回类型 `String → Object`；**成功 + degraded 路径不动**（结果内降级与 isError 正交）
  - 自测要点（TDD 红）：①mock `RagEngineClient` 抛 `RagEngineException` → `isError=true` 且文案含「不要编造」；②`query=""` → `IllegalArgumentException`；③成功 + `degraded=true` → 正文含通路提示（既有回归）
- **任务8（WeatherTool，P0 缺陷修复）**：
  - 要点：构造器注入 `RestTemplateBuilder` + `@Value` 超时配置（connect 默认 1000 / read 默认 3000）+ `SimpleClientHttpRequestFactory`（对齐 `RagEngineClient` 模式）；异常三档：`RestClientException` → isError 网络文案；`JSONException` → isError「天气服务返回数据异常」；其他 `RuntimeException` → **抛出**走内部错误档（删除 `catch (Exception)` 一把抓）；显式 `@McpTool(name = "get_weather")`；返回类型 `String → Object`
  - 自测要点（TDD 红）：新增 `WeatherToolTest`——①mock `RestTemplate` 抛 `ResourceAccessException` → `isError=true` + 网络文案；②响应体非法 JSON → `isError=true` + 数据异常文案；③正常响应 → 文本格式断言
- **任务9（RightTool / LocationMapTool 注解补齐）**：
  - 要点：`RightTool` 三方法 + `LocationMapTool` 方法补 `@GatewayTool`（member / store）；`@McpAnnotations` 诚实语义：`get_right_list` / `valid_right`（readOnly=true, idempotent=true）、`appoint_service`（写操作：destructiveHint=true, idempotentHint=false）
  - 自测要点：既有测试回归 + 目录计数 = 6（配合冒烟）
- **任务10（死代码删除 + 配置）**：
  - 要点：删除 `config/RestTemplateConfig.java`（全工程无注入方，编译兜底）；`application.yml` 新增 `weather.connect-timeout-millis: 1000` / `weather.read-timeout-millis: 3000` / `management.endpoints.web.exposure.include: health,metrics`
  - 自测要点：`mvn test` 全绿（编译期验证无隐式依赖）
- **任务11（观测）**：
  - 要点：`invoke` 日志增加 tag：tool / category / version / state / outcome（ok / degraded / internal_error）；Micrometer `mcp.tool.call` Timer（duration）+ Counter（tag: tool / category / outcome）；指标采集旁路（不引入新失败面）
  - 自测要点：调用后 `/actuator/metrics/mcp.tool.call` 可查、tag 完整、计数 +1
- **任务12（README + 冒烟）**：
  - 要点：README 增加目录端点说明、`isError` 失败语义、版本规则摘要（指向源设计文档）；冒烟六条逐项执行并记录（见 design §测试方案）
  - 自测要点（冒烟验收清单）：① `mvn test` 全绿；② `GET /gateway/tools` → 6 工具 / 4 分类 / 全 `STABLE` / 版本 `"1"`；③ 标准端点 `initialize` + `tools/list` → **6 工具全部在场**（最关键回归）；④ 停 RAG 引擎 → `isError=true` ~1.5s；⑤ `weather.api-url` 不可达 → `isError=true` ~1s；⑥ 空 `query` → -32602

## 单元测试要求
- **必须覆盖的场景**：正向（成功路径 / 正常响应）、分支（结果内降级 vs isError 正交）、异常（四条校验 / 失败语义全档）、边界（返回类型混用：成功 String / 失败 CallToolResult）；幂等与并发场景**不适用**（无存储、注册表运行期只读——PR 描述显式声明）
- **TDD 红-绿-重构强制**：测试必须含真实断言，禁止 `assert true` / 空测试体占位；先运行确认失败原因是「实现不存在」，再写最小实现
- **Mock 依赖方式**：
  - `GatewayToolDispatcherTest`：**直传对象列表**构造 Dispatcher（无需 Spring 上下文）；测试内部定义带注解的测试夹具类触发校验分支
  - `RagToolTest`：mock `RagEngineClient`（既有方式延续）
  - `WeatherToolTest`：mock `RestTemplate`（`ResourceAccessException` / 非法 JSON 响应 / 正常响应三分支）
  - `GatewayMcpControllerTest`：MockMvc + mock Dispatcher（既有方式延续）

## 预检查清单（提CR前自检）
- [x] CI流水线全部绿色通过（`mvn test`）
- [x] 单元测试补充完成（4 个测试类 54 个用例全覆盖，TDD 红绿过程留痕）
- [x] 日志、埋点、异常处理补齐（五 tag 日志 + `mcp.tool.call` 指标 + error 级全量堆栈）
- [x] 配置、限流、告警配置同步（`weather.*` + actuator 暴露；限流告警**不适用**——零流量，声明即可）
- [x] 数据库变更脚本单独评审（**不适用**——无存储变更，声明即可）
- [x] CR 阻断清单逐项自查（design §CR评审检查清单 9 项阻断项）

## 上线准备清单
- [x] 数据库脚本评审（**不适用**——无存储变更）
- [x] 配置变更提交（`application.yml`：`weather.*` 超时 + `management.endpoints` 暴露，均带默认值随代码同 PR）
- [x] 回滚脚本准备（单提交 `git revert` + 重新部署，无独立脚本——回滚路径已在 design 确认）
- [x] 告警规则配置（**不适用**——零流量无基线，第二阶段配置）
- [x] 测试回归完成（冒烟六条，重点第 3 条标准端点 `tools/list` 6 工具在场）

## 任务备注
- 冒烟第 ③④⑤ 条依赖运行环境（RAG 引擎启停、weather.api-url 指向）；第 ④ 条需**临时停掉 RAG 引擎**验证超时，非阻塞项（引擎不可用时不阻塞其余验收）
- 协同项（不阻塞本变更合并）：DubheHub 消费 `result.isError` 与目录端点文档接收，另行排期
- 非阻塞优化建议已登记（design §CR 清单 🟡 六项），不进入本任务列表
- 完成标准：每个任务「测试已编写并运行 + 红转绿留痕 + `tasks.md` 勾选」三者齐备才算完成；无法写测试的任务必须说明原因

## 冒烟记录（任务 12 验收留痕，2026-12-03 本机环境，六条全过）
1. `mvn test`：BUILD SUCCESS，**54/54 全绿**（WeatherToolTest 4 / GatewayToolDispatcherTest 27 / RagToolTest 6 / GatewayMcpControllerTest 17）
2. `GET /gateway/tools`：无 token / 错 token → **401 ×2**；正确 token → **6 工具 / 4 分类**（store=1、health=1、member=3、weather=1）/ 全部 `STABLE` / 版本均为 `"1"`；params 摘要齐全（如 search_knowledge_base → query/topK/docGroup），readOnly 语义正确（appoint_service=false，其余 true）
3. 标准端点 `POST /mcp`：`initialize`（协议 2025-03-26 握手成功，serverInfo=mcp-tool-server 1.0.0）→ `notifications/initialized` → `tools/list` → **6 工具全部在场**（get_nearby_stores / search_knowledge_base / appoint_service / get_right_list / valid_right / get_weather，与 catalog 同序；inputSchema 由标准端点承载、目录端点不暴露）——**双注解最关键回归通过**
4. 引擎不可用：引擎停止（连接即断）→ `isError=true`，43ms；引擎挂起（本地挂起服务器，连接后不响应）→ `isError=true`，**1.522s**（`Read timed out`，读超时 1500ms 预算精确生效）；两场景文案均为统一降级模板且含「不要编造」
5. `weather.api-url` 指向不可达地址（10.255.255.1）→ `isError=true`，**1.059s**（connect 超时 1000ms 生效，替换原「无限挂起」）
6. 空 `query` → `{"error":{"code":-32602,"message":"参数无效: 查询内容不能为空"}}`，14ms（参数语义校验归位，调用方错误归调用方错误码）

附加观测验证：`/actuator/metrics/mcp.tool.call` → COUNT=3、tag 完整（tool=get_weather,search_knowledge_base / category=weather,health / outcome=degraded）、MAX≈1.03s 与 weather connect 超时吻合；调用日志五 tag 齐全（`tool / category / version / state / outcome`），error 级日志保留全量堆栈。

环境备注：
- 本机 Docker 为 arm64，`nacos/nacos-server:v2.3.2` 官方镜像无 arm64 manifest（amd64 模拟拉取网络停滞未完成），Nacos 注册路径未在本机验证——**非阻塞**（六条冒烟均不依赖 Nacos；生产环境 Nacos 常驻）；本地 8080 端口被 RocketMQ broker 映射占用，④ 的挂起场景改用独立端口完成
- 冒烟过程中发现**既有行为**（超出本变更范围，建议另行立项）：Nacos 不可达时 `NacosDelayedRegister` 的注册异常未捕获会使应用在就绪后 ~2s 退出（配置中心已 optional 语义、注册无兜底）；本次冒烟经临时本地保护完成验证后已还原原实现
- 测试计数勘误：早期文档预估 19 用例，实际交付 54 个（含既有回归），README 已同步为 54/54

