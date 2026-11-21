# mcp-servers — 事件驱动双索引 RAG 知识库 + 统一网关 MCP 工具服务器

> **一句话定位**：基于 Spring Boot 3 + Spring AI 的 MCP 工具服务器，核心是一座**事件驱动的健康科普 RAG 知识库**（MySQL 权威源 → RocketMQ → Qdrant 稠密 + 进程内 BM25 稀疏双索引，RRF 融合检索），并经 **DubheHub 统一网关**对外提供 6 个带行级权限的工具。
>
> [![Java](https://img.shields.io/badge/Java-17-orange)]() [![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen)]() [![Spring AI](https://img.shields.io/badge/Spring%20AI-1.1.0--M3-green)]() [![MCP](https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20网关直连-blue)]() [![RocketMQ](https://img.shields.io/badge/RocketMQ-5.x-red)]() [![Qdrant](https://img.shields.io/badge/Qdrant-VectorDB-ff5f00)]()

## 1. 在统一网关架构中的位置

```
YiBot（LangGraph 多 Agent）
 │ Bearer {agent-token} + X-On-Behalf-Of {用户access}（OBO 行级数据权限）
 ▼
DubheHub 网关 /agent/v1/mcp/yibot-tools
 │ JWT 验签 → Scope 判定（L1 本地 / L2 高危写在 线裁决）
 │ → 凭证解密注入 X-MCP-Token（调用完成即焚）→ Nacos discovery 选实例
 ▼
mcp-servers :8090  POST /gateway/mcp（method=工具名直分发）
 │ 校验 X-MCP-Token（防绕过网关直连，fail-safe）
 ▼
@McpTool 方法执行（RAG 双路检索 / 权益门店 Mock / 实时天气）

注册：Nacos（服务名 mcp-tool-server）· 探活：/actuator/health（APISIX checks）
```

**双端点分工**：
| 端点 | 协议 | 用途 |
|---|---|---|
| `POST /mcp` | 标准 MCP Streamable HTTP（initialize 握手 + tools/call） | 本地调试/第三方标准 MCP 客户端（不注册网关路由） |
| `POST /gateway/mcp` | 网关约定：`{"jsonrpc":"2.0","method":"<工具名>","params":{...}}` | **生产唯一入口**：网关透传直分发；`X-MCP-Token` 校验（`mcp.gateway-auth.enabled=true` 且 token 空 → fail-safe 全拒） |

## 2. 六个 MCP 工具与权限模型（控制面集市注册）

| 工具 | 参数 | required_scopes | 风险级 | 说明 |
|---|---|---|---|---|
| `queryWeather` | city | `weather:*:read` | L1 | wttr.in 实时天气（RestTemplate） |
| `get_right_list` | userId | `rights:{owner}:read` | L1 | 用户权益列表（Mock 数据，structuredContent 返回） |
| `valid_right` | rightId | `rights:{owner}:write` | L1 | 权益核验（幂等） |
| `appoint_service` | req{userName,rightId,mobile,appointDatetime} | `rights:*:write` | **L2** | 预约下单（高危写：控制面在线裁决兜底资源粒度） |
| `get_nearby_stores` | location | `store:*:read` | L1 | 附近门店（Mock） |
| `search_knowledge_base` | query, topK?, docGroup? | `kb:*:read` | L1 | **RAG 双路召回 + RRF 融合**（本文档主角） |

## 3. 核心特性：事件驱动 RAG 全链路

### 3.1 权威源设计 ——「先落库、后判型、再发事件」

- `kb_doc` 表（doc_id UUID / doc_group 六分组 / content 分块 500 字 / chunk_id / **整篇 content_md5** / 软删）；
- `KbDocService` 是**唯一写入口**：业务层无权指定事件类型——按「存在性 + MD5 变化」自动判定 ADD/UPDATE，从机制上杜绝「内容没变也广播重建」与「多入口直写索引漂移」；
- 差异化事务：ADD 发 MQ 失败**回滚落库**（严格一致可安全重传）；UPDATE 失败不回滚（告警 + 定时重建收敛）。

### 3.2 双索引同步 —— 稠密 + 稀疏一套事件两路写

ADD 事件 → BM25 **先写**（关键词路即刻可检索）→ DashScope 逐块向量化 → Qdrant 批量 upsert；
UPDATE = 删双索引重写；DELETE = filter 删点 + BM25 移除（秒级不可检索）。
point id `docId_chunkIdx` 与权威源行、BM25 key **三方严格对齐**（分块器落库/消费端共用 → 重放天然幂等）。

### 3.3 自研进程内 BM25（约 300 行纯 JDK，零 ES 部署成本）

- **中英混合分词**：中文 bigram 滑窗（无词典依赖）+ 英文数字词元小写归一；
- 标准 BM25（k1=1.2/b=0.75，文档长度归一化）；**分组过滤但 IDF 全库统计**（子集区分度不稀释）；
- 多源构建兜底：MySQL 权威源 → Qdrant scroll 回退 → 均失败仅告警不阻断启动，支持手动 rebuild。

### 3.4 多路召回 + RRF 融合（检索质量与容错兼得）

双路独立 try/catch，任一路故障**自动降级单路且输出明示**；`score(d)=Σ1/(60+rank)` 双路命中天然领先；每条结果标注 RRF 得分/两路分/命中来源/分组/文档来源（可解释）；topK 边界防御 + docGroup 白名单 + 空查询拦截。

### 3.5 数据一致性四层防线

① 单入口写源 → ② msg_id 幂等去重 + **消息 MD5 与权威源实时比对（防乱序旧消息覆盖）** → ③ 失败不 ack → 30s 重投 → 3 次死信告警 → ④ **每日 BM25 / 每周 Qdrant（开关）定时全量重建**。
核心哲学：**索引只是可再生的加速结构**，任何偏差最终被权威源修正——「最终必然一致」。

### 3.6 网关直连分发器（unify-gateway 交付）

- `GatewayToolDispatcher`：启动扫描容器 `@McpTool` 注解方法建注册表（name 属性优先），Jackson 按参数名绑定，`String`/`CallToolResult` 双返回归一化（content + structuredContent 标准字段）——**新增工具零样板自动生效**；
- `GatewayMcpController`：X-MCP-Token 来源校验 + JSON-RPC 校验 + 错误映射（401 / -32601 / -32602 / -32603，message 零堆栈泄露）；
- 41/41 单测全绿（纯 Mock）。

## 4. 工程细节（踩坑沉淀）

| 问题 | 方案 | 位置 |
|---|---|---|
| Nacos Client STARTING 时序 BUG / port=0 注册 | 关闭自动注册，就绪后延迟 2s 固定端口手动注册 | `NacosDelayedRegister` |
| 长中文上传 413（解析期异常早于 handler） | 三级限额 + `@RestControllerAdvice` 全局捕获 | `application.yml` + `GlobalUploadExceptionHandler` |
| Qdrant SDK 版本耦合 | 全 REST 直连（建集合/upsert/filter 删/filtered 检索/scroll 分页） | `QdrantRestDocManager` |
| 网页正文噪声 | jsoup 剔除 script/nav/footer 等，仅提取正文标签 | `WebCrawlManager` |
| RocketMQ 消费样板 | 模板方法基类：拉取/幂等/重试/死信/生命周期全封装，子类 5 方法 | `BaseConsumer` |

## 5. 技术栈与结构

Java 17 · Spring Boot 3.3.4 · Spring AI 1.1.0-M3（MCP Streamable HTTP）· Nacos（注册发现，服务名 `mcp-tool-server`）· RocketMQ 5.2.2（SimpleConsumer 拉模式）· Qdrant REST · DashScope text-embedding-v3（1024 维）· langchain4j（解析/分片）· jsoup · actuator（/actuator/health 探活）

```text
src/main/java/com/jizuz/mcpserver
├── tools/            # ★ @McpTool 工具层：RagTool/WeatherTool/RightTool/LocationMapTool
│                     #   + GatewayToolDispatcher（网关直连分发注册表）
├── web/              # KbDocAdminController（/rag/admin/doc/* 9 组管理接口）
│                     # + GatewayMcpController（/gateway/mcp 网关端点）+ 全局上传异常
├── manager/          # KbDocService(权威源唯一写入口)·ChunkSplitter(确定性分块)
│                     # LocalBm25Manager(自研BM25)·QdrantRestDocManager·KbRebuildTask(定时重建)
├── mq/               # BaseConsumer(消费模板)·RagDocChangeConsumer(幂等+MD5防乱序)
├── config/           # EmbeddingConfig·NacosDelayedRegister·RestTemplateConfig
└── dao/ models/      # kb_doc 表访问与实体
```

## 6. 快速开始

```bash
# 依赖：MySQL(chatte 库) · RocketMQ :8081 · Qdrant :6333 · Nacos :8848 · DashScope Key
# （任一依赖不可用均不阻断启动，检索自动降级）

# 网关直连端点凭证（与 DubheHub 控制面凭证托管同值）
export MCP_GATEWAY_TOKEN=<强随机>

mvn spring-boot:run    # :8090；/mcp 标准 MCP · /gateway/mcp 网关直连 · /actuator/health 探活
mvn test               # 41/41 全绿
```

文档 ingestion：`POST /rag/admin/doc/upload|crawl|add`（PDF/MD/TXT/网页/粘贴，六分组必选）→ 秒级可检索。
