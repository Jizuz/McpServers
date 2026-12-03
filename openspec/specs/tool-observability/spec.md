# 规格：工具调用观测（tool-observability）

<!--
本规格定义该能力的业务规则、输入输出、异常场景、验收标准；
只描述【业务应该是什么效果】，不写实现方式、框架选型、SQL、MQ等技术细节；
作为产品、测试、开发对齐基线，也是后续CR、自测、回归测试的依据。
-->

## 能力概述
为每次 MCP 工具调用提供可观测能力：结构化日志 tag 与 Micrometer 指标。以 outcome 维度区分成功（ok）、下游降级（degraded）、内部错误（internal_error），支撑故障定位与降级率持续观测。面向平台开发者与运维。零新增依赖（Micrometer 随 actuator 传递依赖就位）。

## 业务前置条件
- actuator 已在依赖中（`/actuator/metrics` 暴露仅需一行配置）
- 工具调用统一经分发器入口（指标与日志在统一入口采集，工具内部零埋点侵入）
- 工具治理元数据（tool / category / version / state）就位——观测 tag 维度依赖元数据，元数据缺失在启动期已 fail-fast

## 输入定义
| 名称 | 类型 | 是否必填 | 说明 |
| ---- | ---- | -------- | ---- |
| 工具调用事件 | 内部事件 | 自动 | 每次经分发器的工具调用自动产生（含 outcome 判定），无人工/外部输入 |

## 输出定义
| 名称 | 类型 | 说明 |
| ---- | ---- | ---- |
| 结构化日志 | 日志行 | 工具调用日志携带 tag：tool / category / version / state / outcome（ok / degraded / internal_error） |
| Timer 指标 | `mcp.tool.call` | 工具调用耗时分布 |
| Counter 指标 | `mcp.tool.call` | 调用计数，tag：tool / category / outcome |
| 指标暴露端点 | HTTP | `/actuator/metrics` 可查（配置暴露 health,metrics） |

## 主流程（正向链路）
1. 工具调用进入分发器 → 判定 outcome：成功 = ok；`isError=true` 降级文案 = degraded；`isError=true` 内部错误档 = internal_error
2. 输出结构化日志（一行，含五个治理 tag + outcome）
3. 记录 Timer（duration）与 Counter（tool / category / outcome tag）
4. 开发者 / 运维经 `/actuator/metrics/mcp.tool.call` 查询降级率与耗时分布

## 分支场景
- 工具成功调用 → outcome = ok
- 工具执行失败走降级文案 → outcome = degraded（含 RAG 引擎故障、天气 API 网络/超时、天气响应数据异常）
- 工具内部异常走内部错误档 → outcome = internal_error

## 异常场景 & 业务错误码
| 场景 | 错误码 | 业务表现 |
| ---- | ------ | -------- |
| 指标 / 日志采集自身异常 | 无 | 不影响工具调用结果返回（观测设施旁路，不引入新失败面） |

## 数据约束
- 指标 tag 以治理元数据（tool / category）为维度；元数据缺失在启动期已 fail-fast，观测维度与治理元数据天然对齐
- 无指标持久化存储要求（抓取式消费模式，本服务不自建存储）

## 权限与数据隔离
- `/actuator/metrics` 端点暴露范围收敛为 health,metrics，遵循运维既有规范
- 指标 tag 不含用户标识 / 敏感业务数据（仅治理维度）

## 并发与重试规则
- 指标记录使用线程安全 API，无并发写问题
- 观测为旁路能力，无重试语义

## 业务容量约束
- 指标 tag 组合基数有限：6 工具 × 4 分类 × 3 outcome，无基数爆炸风险
- 日志量随调用量线性增长，当前零流量无压力

## 验收用例（测试要点）
✅ 正向用例
- `/actuator/metrics/mcp.tool.call` 可查询，tag（tool / category / outcome）完整
- 调用工具后对应计数 +1
🔄 边界用例
- isError 降级调用后 outcome=degraded 计数 +1；内部错误后 outcome=internal_error 计数 +1
❌ 异常用例
- 指标 / 日志采集自身异常不阻断工具调用（旁路验证）

## 兼容与灰度规则
- 零流量：新增观测设施无存量兼容问题
- 配置变更仅暴露端点清单一行（health,metrics），带默认值

## 业务埋点与告警指标
- 本能力自身即埋点能力（`mcp.tool.call` Timer + Counter）
- 告警阈值（降级率、超时率）待有流量基线后配置——第二阶段，当前只做可观测不做告警

## 规格备注
- 与 `tool-governance-metadata` / `tool-failure-semantics` 正交：元数据提供 tag 维度、失败语义提供 outcome 判定、本能力提供采集与暴露
- 明确不做熔断与告警：无流量无基线；单依赖单跳拓扑下「超时 + isError + 指标」已是完整最小闭环

