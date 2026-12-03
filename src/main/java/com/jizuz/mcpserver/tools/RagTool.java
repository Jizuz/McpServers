package com.jizuz.mcpserver.tools;

import com.jizuz.mcpserver.client.RagEngineClient;
import com.jizuz.mcpserver.client.RagEngineException;
import com.jizuz.mcpserver.client.RagRetrieveRequest;
import com.jizuz.mcpserver.client.RagRetrieveResponse;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库检索 MCP 工具（<b>纯封装层</b>）。
 *
 * <p>自 RAG 引擎接入改造起，本工具<b>不再持有任何 RAG 业务逻辑</b>：
 * 索引、解析、分块、双路召回、RRF 融合、权限判定、审计全部在 RAG 引擎（HolaRAG）侧完成。
 * 本类只做三件事：参数校验 → 转发检索 → 把结果渲染成给模型看的文本。
 *
 * <p><b>失败语义</b>（spec: tool-failure-semantics）：query 空白 = 参数语义错误 →
 * 抛 {@link IllegalArgumentException}（Dispatcher 转译 -32602，调用方错误归调用方错误码）；
 * RAG 引擎故障 → 返回 {@code CallToolResult(isError=true)} 统一降级文案（不编造结果）；
 * 其他异常不上吞，上抛走内部错误档。成功路径（含引擎降级通路标注）返回 String 文本。
 *
 * <p><b>不解析权限</b>：用户身份由网关注入并由本服务原样透传给 RAG 引擎，
 * 数据可见范围由 RAG 引擎按 §7.1 权限模型计算（README §7.1.1）。
 */
@Slf4j
@Component
public class RagTool {

    private final RagEngineClient ragEngineClient;

    public RagTool(RagEngineClient ragEngineClient) {
        this.ragEngineClient = ragEngineClient;
    }

    /**
     * MCP工具：健康科普知识库检索（转发 RAG 引擎），仅服务健康科普助手场景。
     * readOnlyHint=true：只读查询，不会修改数据；
     * idempotentHint幂等，多次调用结果一致
     */
    @McpTool(
            name = "search_knowledge_base",
            description = "健康科普知识库检索工具（由 RAG 引擎提供向量+BM25双路召回与RRF融合），仅用于健康科普助手场景。当用户咨询疾病、症状、用药、饮食养生、就医建议等健康科普问题时调用，从知识库检索权威科普片段作为回答依据；若用户明确限定某类健康分组（如心血管、呼吸、儿童健康等）可通过docGroup过滤。超出健康科普范围的问题不要调用本工具，也不要编造知识库中没有的医学内容。",
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true
            )
    )
    @GatewayTool(category = ToolCategories.HEALTH)
    public Object searchKnowledgeBase(
            @McpToolParam(description = "用户健康科普问题（如症状、疾病、饮食调理等），用于向量+关键词双路检索知识库") String query,
            @McpToolParam(description = "返回TopK文档片段，默认3，最大5", required = false) Integer topK,
            @McpToolParam(description = "文档分组过滤（可选，不传则检索全部分组）：cardio_health=心血管、resp_health=呼吸、ped_health=儿童健康、endo_health=内分泌、women_health=女性健康、common_living=通用居家健康", required = false) String docGroup
    ) {
        if (query == null || query.isBlank()) {
            // 参数语义错误 → 抛出由 Dispatcher 转译 -32602（调用方错误归调用方错误码）
            throw new IllegalArgumentException("查询内容不能为空");
        }
        if (topK == null || topK < 1) {
            topK = 3;
        }
        if (topK > 5) {
            topK = 5;
        }
        String domain = docGroup == null || docGroup.isBlank() ? null : docGroup.trim();
        log.info("RagTool searchKnowledgeBase start, query: {}, topK: {}, docGroup: {}", query, topK, domain);

        RagRetrieveResponse response;
        try {
            response = ragEngineClient.retrieve(new RagRetrieveRequest(query, topK, domain));
        } catch (RagEngineException e) {
            // 引擎不可用 / 身份被拒 / 限流：isError=true 降级文案，**不编造结果**（身份失败类见下注）
            log.error("RagTool 检索失败, query: {}", query, e);
            return unavailable(e.getMessage());
        }
        // 其他 RuntimeException 不吞：上抛走 Dispatcher 内部错误档（error 日志全量堆栈）
        return render(response, domain);
    }

    /**
     * 统一降级文案（spec: tool-failure-semantics 输出定义）：
     * 「{工具中文名}暂不可用（{原因摘要}）。请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。」
     */
    private static McpSchema.CallToolResult unavailable(String reason) {
        return McpSchema.CallToolResult.builder()
                .isError(true)
                .addTextContent("健康科普知识库检索暂不可用（" + reason + "）。"
                        + "请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。")
                .build();
    }

    /**
     * 渲染检索结果为给模型阅读的文本。
     */
    private String render(RagRetrieveResponse response, String domain) {
        StringBuilder context = new StringBuilder();
        context.append("==== 知识库检索结果（RRF融合，分组:").append(domain == null ? "全部" : domain)
                .append("）====\n");
        if (response.degraded()) {
            context.append("（提示：本次检索发生降级，实际召回通路=").append(response.mode()).append("）\n");
        }
        List<RagRetrieveResponse.Chunk> chunks = response.chunks();
        if (chunks.isEmpty()) {
            context.append("未检索到相关知识库内容\n");
            return context.toString();
        }
        for (RagRetrieveResponse.Chunk chunk : chunks) {
            context.append("【分片:").append(chunk.chunkId())
                    .append(" 分数:").append(String.format("%.4f", chunk.score()))
                    .append(" 章节:").append(chunk.headingPath() == null || chunk.headingPath().isBlank()
                            ? "-" : chunk.headingPath())
                    .append(" 来源:").append(chunk.docId())
                    .append("】\n")
                    .append(chunk.content()).append("\n\n");
        }
        return context.toString();
    }
}
