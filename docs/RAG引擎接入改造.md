# RAG 引擎接入改造方案

> 目标：把 mcp-servers 从「自持 RAG 业务逻辑的 MCP 服务」改造为「**只封装 RAG 检索工具的 MCP 薄层**」，
> 全部 RAG 能力（解析、分块、索引、召回、融合、权限、审计）由 **HolaRAG** 承接。
>
> 涉及仓库：`mcp-servers`（本次改造）、`HolaRAG`（承接方 + 少量契约补充）。
> 契约对齐依据：`HolaRAG/README.md` §2.4 / §2.5 / §7.1、§7.1.1、§7.2。

---

## 〇、实施状态

| 章节 | 状态 |
|---|---|
| §4.1 删除（21 源文件 + 1 测试 + 1 建表脚本） | ✅ 已完成 |
| §4.2 新增（8 个对接类） | ✅ 已完成 |
| §4.3 改写 `RagTool` / `RagToolTest` | ✅ 已完成（`RagTool` 由 236 行降至 105 行，RAG 逻辑归零） |
| §4.4 依赖清理（移除 langchain4j×4 / rocketmq / jsoup / jdbc+mysql） | ✅ 已完成 |
| §4.5 配置清理 + `rag-engine.*` | ✅ 已完成 |
| §5 HolaRAG 侧 `bizDomain` 收窄参数 | ✅ 已完成（`POST /api/v1/retrieve` 支持 `{query, topK, bizDomain?}`；不在可见域内返回 400） |
| §8 前端（chatte）改造映射 | ✅ 已完成（chatte 仓库：`src/config/index.ts`、`src/api/knowledge.ts`、`src/types.ts`、`src/components/UploadDocModal.tsx`、`src/pages/AdminDocListPage.tsx`；类型检查与构建通过） |
| §6 数据迁移与切流 | ⏳ 未开始（需 HolaRAG 侧部署就绪 + 存量 `kb_doc` 迁移） |
| §7 风险处置 | ⏳ 随切流推进 |

**改造后的 mcp-servers 形态**：MCP 服务 + 4 个工具（知识库检索/天气/预约/位置），
其中知识库检索为**纯转发**；进程内无任何索引、无解析、无分块、无向量库连接、无消息中间件连接。

---

## 一、为什么改

mcp-servers 当前的 RAG 部分是一套**与 HolaRAG 高度重复、但能力更弱**的实现：

| 维度 | mcp-servers 现状 | HolaRAG 现状 |
|---|---|---|
| 权威源 | 自建 `kb_doc` 表（MySQL `chatte` 库） | `doc_info` / `doc_chunk`（MySQL `hola_rag` 库，Flyway 管理） |
| 文档解析 | langchain4j PDFBox + 自写文本解析 | Apache Tika 2.9.3 + jsoup 1.18.1（多格式、流式、带上限） |
| 分块 | `ChunkSplitter`（固定长度 + 重叠） | `Chunker` / `ChunkerRegistry`（Markdown 结构感知 + 递归字符兜底） |
| 关键词召回 | **进程内 BM25**（`LocalBm25Manager`，重启即丢，靠每日定时全量重建兜底） | Elasticsearch 8.15.3 BM25（IK 分词，派生索引可随时重建） |
| 向量召回 | Qdrant REST 直连 | `VectorIndex` 抽象 + `QdrantVectorIndex` 适配器 |
| 召回融合 | 在 MCP 工具里现写 RRF | `RetrievalOrchestrator`（RRF + 降级矩阵） |
| 权限过滤 | **没有**（本地索引无租户维度，`doc_group` 只是业务分组） | 网关身份 → `acl_user_group` → 可见 `tenant_id`/`biz_domain`/`permission_tag`/`acl_group` |
| 检索审计 | **没有** | `audit_query_log`（可按用户还原一次完整检索） |
| 稳定性 | 无熔断/超时/重试/舱壁 | Resilience4j 每类依赖独立实例 + 传输层超时 + 800ms 全链路预算 |
| 上传侧安全 | 无（大小/类型/魔数均未校验） | `UploadGuard` + `UploadRejectedException` + SSRF 防护 |

两套并存的问题：

1. **权限模型缺失是安全缺陷**，不是能力差距——健康科普知识库当前**任何调用方都能检索全部内容**，
   与 README §7.1「接口不接收客户端传入的权限标签」的约定完全相悖；
2. **进程内 BM25 依赖每日 3 点全量重建**兜底，重启即丢、且重建期间召回质量断崖；
3. 同一份知识要灌两套索引（两套权威源、两套分块、两套向量），**数据一致性无从保证**；
4. HolaRAG 已具备完整能力，mcp-servers 侧继续维护 RAG 逻辑＝**双份维护成本 + 两套口径**。

---

## 二、职责边界（改造前后）

### 2.1 迁出到 HolaRAG 的能力

| 能力 | mcp-servers 现状（删除） | HolaRAG 承接位置 |
|---|---|---|
| 文档解析 | `manager/DocumentParseManager.java` | `rag-core/parsing/TikaDocumentParser` |
| 网页抓取 | `manager/WebCrawlManager.java` | `rag-core/parsing/WebCrawler`（含 SSRF 防护与资源上限） |
| 分块 | `manager/ChunkSplitter.java` | `rag-core/chunking/{Chunker,ChunkerRegistry,MarkdownStructureChunker,RecursiveCharacterChunker}` |
| 权威源表 | `resources/schema.sql`（`kb_doc`）、`dao/KbDocDao.java`、`dao/Entity/KbDoc.java` | `doc_info` / `doc_chunk`（`V1__core_schema.sql`） |
| 权威源写入口 | `manager/KbDocService.java` | `POST /api/v1/documents` + 事务消息（`doc_info` 与 `tx_log` 同事务） |
| 索引同步 | `manager/KbDocIndexManager.java` | `DocumentIngestPipeline`（解析→切分→落库→索引事件） |
| 关键词召回 | `manager/LocalBm25Manager.java`（进程内 BM25） | `EsKeywordIndex`（ES BM25 + IK 分词） |
| 向量召回 | `manager/QdrantRestDocManager.java` | `QdrantVectorIndex`（`VectorIndex` 适配器） |
| Embedding | `config/EmbeddingConfig.java`（百炼 `text-embedding-v3`） | `HttpEmbeddingProvider`（百炼 compatible-mode，维度 1024） |
| RRF 融合 | `tools/RagTool.rrfFuse` | `RetrievalOrchestrator`（RRF k=60 + 降级矩阵） |
| 索引重建 | `manager/KbRebuildTask.java` | HolaRAG `reconcile_report` / `rebuild_task`（V1.2 运维能力） |
| 事件模型与消费 | `models/mq/*`、`mq/consumer/*`、`mq/producer/DocVectorProducer.java` | `TxMessagePayload`、`DocumentChangeConsumer`、`DocumentIndexConsumer` |
| 业务域枚举 | `models/enums/DocGroupEnum.java` | HolaRAG `biz_domain` 数据驱动（不再硬编码词表） |
| 知识库管理后台 | `web/KbDocAdminController.java` | `POST /api/v1/documents`、`GET /api/v1/documents/{docId}`；**管理面（列表/详情/编辑/软删/恢复/重建索引）补齐于 HolaRAG `/api/v1/admin/documents/*`**（OpenSpec 变更 `add-document-admin-api`） |

### 2.2 mcp-servers 保留的能力

| 能力 | 保留文件 | 说明 |
|---|---|---|
| MCP 工具封装 | `tools/RagTool.java`（**改写为转发**） | 参数校验 → 调 RAG 引擎 → 渲染文本 |
| MCP 工具分发 | `tools/GatewayToolDispatcher.java` | 不变 |
| 网关直连端点 | `web/GatewayMcpController.java` | 不变 |
| 其他工具 | `tools/{WeatherTool,RightTool,LocationMapTool}.java` | 不变 |
| 配置与注册 | `config/{NacosDelayedRegister,RestTemplateConfig}.java` | 不变 |

> **保留项的一条硬约束**：mcp-servers **不解析权限、不缓存权限、不裁剪权限**。
> 身份只做「透传」，数据可见范围一律由 RAG 引擎按 §7.1 权限模型计算。

---

## 三、对接契约

### 3.1 接口

```
POST {rag-engine.base-url}/api/v1/retrieve
```

**请求体**

```json
{ "query": "高血压怎么控制", "topK": 3, "bizDomain": "cardio_health" }
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `query` | 是 | 查询词；引擎侧有长度上限（默认 512），超长截断并记录 |
| `topK` | 否 | 返回条数；引擎侧上限 50，mcp-servers 侧先夹到 ≤5 |
| `bizDomain` | 否 | 业务域**收窄条件**：与引擎按身份算出的可见域**求交集**，只能收窄、不能扩大 |

**响应体**

```json
{
  "chunks": [
    { "chunkId": "…", "docId": "…", "content": "…", "headingPath": "…/…", "score": 0.87 }
  ],
  "mode": "BOTH",
  "degraded": false
}
```

| 字段 | 说明 |
|---|---|
| `chunks[].content` | **取自权威源**（MySQL），不是索引里的副本 |
| `chunks[].score` | RRF 融合分值 |
| `mode` | 实际生效的召回通路：`BOTH` / `VECTOR_ONLY` / `KEYWORD_ONLY` / `NONE` |
| `degraded` | 是否发生降级（单路不可用、预算耗尽等） |

### 3.2 身份头透传（**本改造的核心**）

mcp-servers → RAG 引擎的每次调用必须携带：

| 头 | 来源 | 用途 |
|---|---|---|
| `X-User-Id` | 入站请求头（**网关注入并覆盖同名外部头**） | RAG 引擎据此查 `acl_user_group` 计算可见范围 |
| `X-User-Scopes` | 入站请求头 | 仅作为可见范围的输入之一，**不直接当权限** |
| `X-App-Id` | mcp-servers 配置（`rag-engine.app-id`，默认 `mcp-servers`） | 检索审计的调用方标识 |

三条硬约束：

1. **身份只从入站请求头取**——工具方法由反射调用，拿不到入参里的身份，
   因此用请求级上下文（`GatewayIdentityContext` + `GatewayIdentityFilter`）把身份带进工具内部；
2. **身份绝不作为 MCP 工具入参**——工具入参可被调用方任意指定，等于自证身份；
3. **请求结束必须清理线程上下文**——Tomcat 线程池化复用，残留身份会串到下一个请求。

### 3.3 错误映射

| RAG 引擎状态 | 引擎含义 | mcp-servers 呈现 |
|---|---|---|
| 401 | 网关凭证 / 最终用户身份校验失败 | `检索失败：身份校验未通过`（**不降级为放行**） |
| 403 | 租户越权 / 业务域越权 | `检索失败：无权访问该范围的知识库` |
| 400 | 参数非法（含业务域不在可见范围） | `检索失败：RAG 引擎返回错误状态 400` |
| 429 | 租户写入配额 / 限流 | `检索失败：请求过于频繁，请稍后重试` |
| 5xx / 超时 / 连接失败 | 引擎不可用 | `检索失败：RAG 引擎不可用: …` |

> **任何失败都不返回编造内容**：工具返回明确的失败文案，由模型据此回答「暂时查不到」，
> 而不是拿旧索引或空结果冒充（README §7.2 降级矩阵的同一原则）。

### 3.4 超时预算

| 层 | 预算 | 说明 |
|---|---|---|
| RAG 引擎内部 | 800ms 全链路 | 预算耗尽返回**已召回的部分结果**并标 `degraded=true` |
| mcp-servers 读超时 | 1500ms（`rag-engine.read-timeout-millis`） | 必须 **大于** 引擎预算，否则引擎来不及返回部分结果 |
| mcp-servers 连接超时 | 1000ms | 覆盖 TCP + TLS 握手 |

---

## 四、改造清单（文件级）

### 4.1 删除（21 个源文件 + 1 测试 + 1 建表脚本）

```
config/EmbeddingConfig.java
dao/Entity/KbDoc.java
dao/KbDocDao.java
manager/ChunkSplitter.java
manager/DocumentParseManager.java
manager/KbDocIndexManager.java
manager/KbDocService.java
manager/KbRebuildTask.java
manager/LocalBm25Manager.java
manager/QdrantRestDocManager.java
manager/WebCrawlManager.java
models/enums/DocGroupEnum.java
models/mq/DocChunkVectorMsg.java
models/mq/RagDocChangeEvent.java
mq/consumer/BaseConsumer.java
mq/consumer/ConsumerStarter.java
mq/consumer/DocVectorQdrantConsumer.java
mq/consumer/RagDocChangeConsumer.java
mq/producer/DocVectorProducer.java
web/KbDocAdminController.java
web/GlobalUploadExceptionHandler.java        ← 只服务于已删除的知识库上传接口
resources/schema.sql                        ← kb_doc 表
test/manager/LocalBm25ManagerTest.java
```

### 4.2 新增（8 个）

```
client/RagEngineClient.java        ← 调 RAG 引擎 + 身份头透传 + 错误分类
client/RagEngineException.java
client/RagRetrieveRequest.java
client/RagRetrieveResponse.java
config/RagEngineProperties.java    ← base-url / 超时 / app-id
web/GatewayIdentity.java           ← 网关注入的身份载体
web/GatewayIdentityContext.java    ← 请求级 ThreadLocal（请求结束必须清理）
web/GatewayIdentityFilter.java     ← 采集身份头到上下文
```

### 4.3 改写（2 个）

| 文件 | 改法 |
|---|---|
| `tools/RagTool.java` | 去掉 `EmbeddingModel` / `QdrantRestDocManager` / `LocalBm25Manager` 依赖与本地 RRF 融合；改为 `RagEngineClient` 转发 + 结果渲染 + 失败明确报错 |
| `test/tools/RagToolTest.java` | 改为 mock `RagEngineClient`：断言参数规范化、结果渲染、降级提示、**引擎异常不编造** |

### 4.4 依赖变更（`pom.xml`）

| 依赖 | 处理 | 理由 |
|---|---|---|
| `langchain4j` / `-dashscope` / `-ollama` / `-open-ai` | **移除** | 仅被迁出的 RAG 类使用；Embedding 与分块由 HolaRAG 承担 |
| `langchain4j-document-parser-apache-pdfbox` | **移除** | 解析迁到 HolaRAG（Tika） |
| `rocketmq-client-java` | **移除** | 事件生产/消费全部迁到 HolaRAG |
| `spring-boot-starter-jdbc` + `mysql-connector-j` | **移除** | `kb_doc` 表不再需要（HolaRAG 有自己的权威源） |
| `jsoup` | **移除** | 网页抓取迁到 HolaRAG |
| `spring-ai-starter-mcp-server-webmvc` | 保留 | MCP 服务本体 |
| `fastjson` | 保留 | `WeatherTool` 在用 |
| `jackson-databind` | 保留 | `GatewayToolDispatcher` 在用 |
| `spring-boot-starter-web` / `-actuator` / nacos / lombok / test | 保留 | — |

### 4.5 配置变更（`application.yml`）

**移除**（均属被迁出的 RAG 能力）：

```yaml
spring.datasource:            # kb_doc 权威源
rocketmq:                     # 事件通道
qdrant:                       # 向量库直连
dashscope:                    # Embedding
embedding.chunk:              # 分块参数
rag.recall / rag.rebuild:     # 召回参数与重建定时
server.tomcat.max-http-form-post-size / max-swallow-size   # 知识库上传
spring.servlet.multipart:     # 知识库上传
```

**新增**：

```yaml
rag-engine:
  base-url: ${RAG_ENGINE_BASE_URL:http://127.0.0.1:8080}
  retrieve-path: ${RAG_ENGINE_RETRIEVE_PATH:/api/v1/retrieve}
  connect-timeout-millis: ${RAG_ENGINE_CONNECT_TIMEOUT:1000}
  read-timeout-millis: ${RAG_ENGINE_READ_TIMEOUT:1500}
  app-id: ${RAG_ENGINE_APP_ID:mcp-servers}
```

**保留**：`mcp.gateway-auth`（网关直连的来源校验）、`spring.ai.mcp.server`（MCP 服务本体）、Nacos、探活。

---

## 五、HolaRAG 侧需要补充的契约（1 处）

`POST /api/v1/retrieve` 当前只接受 `{query, topK}`；mcp-servers 的 `docGroup` 参数需要一个**收窄通道**。

**方案**：请求体增加可选字段 `bizDomain`，语义为「与可见域求交集」。

- 引擎侧：若 `bizDomain` 非空且**不在**可见域集合内 → 返回 **400**（而不是静默返回空集，
  让调用方知道是参数问题而非「没查到」）；
- 收窄**只能变小**：最终过滤域 = 可见域 ∩ {bizDomain}；
- 这与 README §7.1「客户端传入只作为『进一步收窄』条件，与服务端权限取交集」一致，
  **不违反**「接口不接收客户端传入的权限标签作为可信范围」。

---

## 六、部署与迁移

### 6.1 知识库数据迁移

mcp-servers 的 `kb_doc`（库 `chatte`）→ HolaRAG 的 `doc_info`（库 `hola_rag`）：

| mcp-servers | HolaRAG | 说明 |
|---|---|---|
| `doc_id` | `doc_info.doc_id` | UUID，直接沿用 |
| `title` | `doc_info.object_key` 的展示名 / 文档标题 | HolaRAG 以对象存储的 `object_key` 标识文档 |
| `content`（分块正文） | `doc_chunk.chunk_text` | **HolaRAG 自行分块**，迁移时应投**整篇正文**由 HolaRAG 重新分块，而不是搬运 mcp-servers 的分块 |
| `doc_group` | `doc_info.biz_domain` | 业务域一一对应 |
| `content_md5` | `doc_info.content_hash` | 语义不同（MD5 vs SHA-256），**迁移时重算** |
| `status` | `doc_info.status` | 1 → ACTIVE，0 → DELETED |
| — | `tenant_id` / `permission_tag` / `acl_group` | **新增必填**：需按业务实际授权补齐，无授权映射的文档**不得迁移**（否则会把内容放进无主空间） |

> 迁移脚本建议用 HolaRAG 的 `POST /api/v1/documents` 上传接口走一遍，
> 让解析、分块、权限字段、索引写入全部由引擎完成——**不要直写表**，
> 直写会绕过「解析→切分→回表校验」的链路，产生召不回的孤儿分片。

### 6.2 切换步骤

1. HolaRAG 部署就绪，配好百炼 `DASHSCOPE_API_KEY`、Qdrant、ES；
2. 用 §6.1 的方式迁移存量知识库，核对 `doc_info` / `doc_chunk` 行数与抽样检索结果；
3. mcp-servers 改造合入并部署，`rag-engine.base-url` 指向 HolaRAG；
4. 灰度：先按调用方（`X-App-Id`）灰度切流，观察 `mode` / `degraded` 分布与检索审计；
5. 全量后停用 mcp-servers 侧的 `kb_doc` 写入（改造后已无写入口）。

### 6.3 回滚

- mcp-servers 侧改造是**纯删除 + 转发**，回滚 = 回退代码到改造前提交（`kb_doc` 表未被删除，数据仍在）；
- HolaRAG 侧改造**只增不减**（新增端点与列），回滚不影响既有链路；
- ⚠️ 唯一不可逆项：`kb_doc` 表在确认迁移完成后才可归档（先保留，观察期内不删）。

---

## 七、风险与遗留

| 风险 | 影响 | 处置 |
|---|---|---|
| mcp-servers 与 HolaRAG 之间新增一跳网络调用 | 端到端延迟 +1 跳 | 读超时设为引擎预算的 2 倍；两者同机房部署 |
| 身份头透传链路更长（网关 → mcp-servers → HolaRAG） | 头丢失即越权 | `GatewayIdentityFilter` 采集 + `RagEngineClient` 强制透传；RAG 引擎侧**身份缺失即 401**（双保险） |
| 进程内 BM25 删除后，ES 索引需先建好 | 切换瞬间关键词通路不可用 | 切换前确认 ES 索引与分片量一致；引擎侧 `mode`/`degraded` 暴露通路状态 |
| 存量文档缺租户/权限字段 | 无授权映射的内容无法安全迁移 | 迁移前人工补齐授权；补不齐的**不迁移** |
| `doc_group` 词表从代码硬编码变为数据驱动 | 工具描述里的分组说明可能过期 | 工具描述随引擎配置同步更新；引擎返回 400 时提示参数非法 |
| HolaRAG 的 `bizDomain` 收窄参数尚未实现 | `docGroup` 过滤暂不可用 | 本次一并补齐（§5），否则先按「不传 docGroup」灰度 |

**遗留（不在本次范围）**

- HolaRAG 的 `POST /retrieve` 的**分页/多轮上下文**未做（当前按 topK 单轮返回）；
- 检索结果缓存（§7.4）与**权限维度缓存键**未做；
- Cross-Encoder 重排（V1.1）未接；
- HolaRAG 侧向量写入需先部署百炼与 Qdrant，否则检索持续降级为关键词通路。

---

## 八、前端（chatte）改造映射

> 前端（chatte）原先直连 mcp-servers 的 `/rag/admin/doc/*`（随 RAG 代码一并删除）。
> 管理面现在由 **HolaRAG** 承接，且**一律经 DubheHub 网关进入**（生产路由 R26：`/rag/api/*` → 引擎 `/api/*`）。
> 本节给出旧接口到新接口的逐项对应，供前端改造与验收使用。

### 8.1 基址与鉴权

| 项 | 旧 | 新 |
|---|---|---|
| 基址 | `RAG_API_BASE_URL`（直连 mcp-servers `:8090`） | `<网关>/rag/api`（开发环境经 Vite 代理 `/rag` 指向网关） |
| 鉴权 | **管理接口完全无鉴权** | **必须携带用户令牌**（`Authorization: Bearer`）：网关验签后注入身份头与共享凭证；缺身份 401，写操作缺 `kb:{业务域}:write` 授权 403 |

> 前端调用形态 = 用户令牌 + 网关基址 + `/rag/api/**` 路径；
> 网关侧路由写法与踩坑见 DubheHub `deploy/register_prod_routes.sh`（R26）。

### 8.2 端点映射

| 旧（mcp-servers） | 新（HolaRAG，经网关） | 变化 |
|---|---|---|
| （无，前端自带硬编码词表） | GET `/rag/api/v1/admin/acl-context` | 返回调用方可见的业务域 / 授权组 / 租户 / 权限标签；**下拉以引擎为准**（引擎 `biz_domain` 数据驱动，本地词表对不上：选出的域可能不可见 → 上传 403；编辑时还会把业务域悄悄改掉） |
| GET `/rag/admin/doc/page` | GET `/rag/api/v1/admin/documents/page` | 参数 `docGroup`→`bizDomain`、`pageSize`→`size`；新增 `keyword`（标题关键字）、`status`（字符串状态） |
| GET `/rag/admin/doc/detail?docId=` | GET `/rag/api/v1/admin/documents/{docId}` | 查询参数 → 路径参数 |
| POST `/rag/admin/doc/upload`（multipart） | POST `/rag/api/v1/documents`（multipart） | 表单字段 `docGroup`→**必填** `bizDomain`；新增**必填** `aclGroups`；**标题由文件名推导**（引擎不接受标题字段） |
| POST `/rag/admin/doc/crawl`（表单） | POST `/rag/api/v1/documents/crawl`（JSON） | 体 `{url, bizDomain, title?, ownerDept?, permissionTags?, aclGroups?}` |
| POST `/rag/admin/doc/add` | POST `/rag/api/v1/documents/text`（JSON） | 体 `{title, content, bizDomain, ownerDept?, permissionTags?, aclGroups?}`（粘贴文本入库） |
| POST `/rag/admin/doc/update`（表单） | PUT `/rag/api/v1/admin/documents/{docId}`（JSON） | 体 `{title, bizDomain, ownerDept?, permissionTags?, aclGroups?}`；**只改元数据，不改正文** |
| POST `/rag/admin/doc/delete` | DELETE `/rag/api/v1/admin/documents/{docId}` | 方法与路径都变 |
| POST `/rag/admin/doc/restore` | POST `/rag/api/v1/admin/documents/{docId}/restore` | 查询参数 → 路径参数 |
| POST `/rag/admin/doc/rebuild-bm25`（全量） | POST `/rag/api/v1/admin/documents/{docId}/reindex` | **粒度由全量改为单文档** |

### 8.3 三处破坏性变更（不同步改就直接失败）

1. **鉴权**：旧接口无鉴权，新接口必须带用户令牌（见 8.1）；
2. **请求形状**：表单参数 → JSON 体；查询参数 → 路径参数；
3. **语义**：状态由 `0/1` 改为 `PENDING / PARSING / ACTIVE / DELETED / PARSE_FAILED`；
   **详情不再返回正文**，编辑也不改正文（正文变更需重新上传）。

### 8.4 授权组是硬要求

分片必须带 `acl_group`，否则引擎入库时拒绝该分片——表现为「上传成功但搜不到」。
因此前端上传弹窗把授权组设为必填，默认值取环境变量 `VITE_RAG_DEFAULT_ACL_GROUP`。

### 8.5 前端两处「静默」坑（端到端复现）

| 坑 | 现象 | 处理 |
|---|---|---|
| 续期请求自身再触发续期 | promise 互等，页面永远停在「加载中」 | 登录 / 续期 / 登出不走 authFetch（它们不需要 access 令牌） |
| 会话未就绪即取数 | access 只驻内存，刷新后取数必然 401，还可能把一次性 refresh 令牌用废 | 管理页等「会话就绪」后再取数 |

### 8.6 返回结构（前端解析依据）

| 接口 | 返回 |
|---|---|
| 列表 | `{total, page, size, items: [{docId, title, docType, bizDomain, ownerDept, permissionTags, aclGroups, status, statusReason, version, chunkCount, createdAt, updatedAt}]}` |
| 详情 | `{docId, title, docType, bizDomain, ownerDept, permissionTags, aclGroups, status, statusReason, version, contentHash, chunkCount, createdAt, updatedAt}` |
| 写操作 | `{docId, status, version}`（202） |
| 错误 | `{code, message}`（401 身份缺失 / 403 越权 / 404 不存在或不可见 / 409 状态冲突 / 400 参数非法） |
| 可见范围上下文 | `{tenantId, bizDomains, aclGroups, permissionTags}` |

---

## 九、检索链路联调结论（2026-12-04）

引擎侧联调时抓到三层**静默失效**，均已修复（HolaRAG 变更 `fix-invisible-uploaded-documents`）：

| 层 | 现象 | 根因 | 处置 |
|---|---|---|---|
| ES 索引 | 上传成功、索引有分片、接口 200、模式 `KEYWORD_ONLY`，但**一条召不回** | 过滤字段被建成 `text`，过滤条件分词后不匹配；`ensureIndex()` 从不校验 mapping | 启动时校验 mapping，不符即重建并从权威源回填 |
| 写入闸门 | 指定他人授权组也能上传成功 | 闸门只校验业务域，不校验授权组归属 | 指定组须属调用方可见组，否则 403 |
| 权限标签 | 分片对所有人不可见 | 标签允许为空；空标签集与任何可见标签集都无交集（OR 语义） | 未指定标签时按授权组标签兜底 |

另修：**检索审计从未真正落库**（写入时 `tenant_id` 恒为 null，被非空约束拒绝）。

> **对 mcp-servers 侧的影响**：`rag-engine.base-url` 必须指向引擎**实际监听端口**
> （本地是 `RAG_ENGINE_BASE_URL`；网关 R26 的上游是 `host.docker.internal:18077`）。
> 身份头透传（`X-User-Id` / `X-User-Scopes`）已落地，检索命中与审计留痕已在引擎侧验证。
