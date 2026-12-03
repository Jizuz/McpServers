package com.jizuz.mcpserver.tools;

import com.jizuz.mcpserver.client.RagEngineClient;
import com.jizuz.mcpserver.client.RagEngineException;
import com.jizuz.mcpserver.client.RagRetrieveRequest;
import com.jizuz.mcpserver.client.RagRetrieveResponse;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 知识库检索工具测试（纯转发 + 统一失败语义）。
 *
 * <p>断言三件事：参数被规范化后转发、结果被渲染、<b>引擎异常时返回 isError 降级结果且不编造</b>
 * （spec: tool-failure-semantics——参数语义错误抛 IllegalArgumentException 归 -32602、
 * 下游故障走 isError=true 降级文案、结果内降级正文标注与 isError 正交）。
 */
class RagToolTest {

    private RagEngineClient client;
    private RagTool tool;
    private ArgumentCaptor<RagRetrieveRequest> captor;

    @BeforeEach
    void setUp() {
        client = mock(RagEngineClient.class);
        tool = new RagTool(client);
        captor = ArgumentCaptor.forClass(RagRetrieveRequest.class);
    }

    @Test
    @DisplayName("检索结果被渲染为文本")
    void rendersChunks() {
        when(client.retrieve(any())).thenReturn(new RagRetrieveResponse(
                List.of(new RagRetrieveResponse.Chunk("chunk-1", "doc-1", "科普正文", "章节/小节", 0.87)),
                "BOTH", false));

        Object result = tool.searchKnowledgeBase("高血压怎么控制", 3, null);

        assertThat((String) result).contains("科普正文").contains("chunk-1").contains("章节/小节");
        assertThat((String) result).doesNotContain("提示：本次检索发生降级");
    }

    @Test
    @DisplayName("topK 被规范化为 [1,5]")
    void topKIsNormalized() {
        when(client.retrieve(any())).thenReturn(new RagRetrieveResponse(List.of(), "BOTH", false));

        tool.searchKnowledgeBase("问题", 99, null);
        tool.searchKnowledgeBase("问题", 0, null);

        verify(client, times(2)).retrieve(captor.capture());
        assertThat(captor.getAllValues().get(0).topK()).isEqualTo(5);
        assertThat(captor.getAllValues().get(1).topK()).isEqualTo(3);
    }

    @Test
    @DisplayName("业务域作为收窄条件透传给 RAG 引擎")
    void docGroupIsForwardedAsNarrowing() {
        when(client.retrieve(any())).thenReturn(new RagRetrieveResponse(List.of(), "BOTH", false));

        tool.searchKnowledgeBase("问题", 3, "cardio_health");

        verify(client).retrieve(captor.capture());
        assertThat(captor.getValue().bizDomain()).isEqualTo("cardio_health");
    }

    @Test
    @DisplayName("查询为空抛参数语义异常（-32602），不调用引擎")
    void blankQueryThrowsInvalidParam() {
        assertThatThrownBy(() -> tool.searchKnowledgeBase("  ", 3, null))
                .isInstanceOf(IllegalArgumentException.class);
        verify(client, never()).retrieve(any());
    }

    @Test
    @DisplayName("引擎异常时返回 isError 降级结果，不编造")
    void engineFailureDoesNotFabricate() {
        when(client.retrieve(any())).thenThrow(new RagEngineException("RAG 引擎不可用: 连接超时"));

        Object result = tool.searchKnowledgeBase("高血压怎么控制", 3, null);

        McpSchema.CallToolResult r = assertInstanceOf(McpSchema.CallToolResult.class, result,
                "失败应返回 isError CallToolResult 而非普通文本");
        assertTrue(Boolean.TRUE.equals(r.isError()), "isError 应为 true");
        String text = ((McpSchema.TextContent) r.content().get(0)).text();
        assertThat(text).contains("不要编造").contains("暂不可用").contains("连接超时");
        assertThat(text).doesNotContain("==== 知识库检索结果");
    }

    @Test
    @DisplayName("降级时在结果中给出提示（结果内降级与 isError 正交，仍属成功调用）")
    void degradedIsSurfaced() {
        when(client.retrieve(any())).thenReturn(new RagRetrieveResponse(
                List.of(new RagRetrieveResponse.Chunk("chunk-1", "doc-1", "正文", "", 0.5)),
                "KEYWORD_ONLY", true));

        Object result = tool.searchKnowledgeBase("问题", 3, null);

        // 成功调用（含结果内降级）→ 返回 String 文本（Dispatcher 归一化时包装），
        // 降级通路在正文标注——与 isError（执行失败）是两个正交维度
        String text = assertInstanceOf(String.class, result);
        assertThat(text).contains("降级").contains("KEYWORD_ONLY");
    }
}
