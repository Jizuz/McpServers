package com.jizuz.mcpserver.tools;

import com.jizuz.mcpserver.client.RagEngineClient;
import com.jizuz.mcpserver.client.RagEngineException;
import com.jizuz.mcpserver.client.RagRetrieveRequest;
import com.jizuz.mcpserver.client.RagRetrieveResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 知识库检索工具测试（改造后为纯转发）。
 *
 * <p>断言三件事：参数被规范化后转发、结果被渲染、<b>引擎异常时明确报错且不编造</b>。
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

        String result = tool.searchKnowledgeBase("高血压怎么控制", 3, null);

        assertThat(result).contains("科普正文").contains("chunk-1").contains("章节/小节");
        assertThat(result).doesNotContain("提示：本次检索发生降级");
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
    @DisplayName("查询为空直接报错，不调用引擎")
    void blankQueryDoesNotCallEngine() {
        String result = tool.searchKnowledgeBase("  ", 3, null);

        assertThat(result).contains("查询内容不能为空");
        verify(client, never()).retrieve(any());
    }

    @Test
    @DisplayName("引擎异常时明确报错，不编造结果")
    void engineFailureDoesNotFabricate() {
        when(client.retrieve(any())).thenThrow(new RagEngineException("RAG 引擎不可用: 连接超时"));

        String result = tool.searchKnowledgeBase("高血压怎么控制", 3, null);

        assertThat(result).contains("检索失败").contains("RAG 引擎不可用");
        assertThat(result).doesNotContain("==== 知识库检索结果");
    }

    @Test
    @DisplayName("降级时在结果中给出提示")
    void degradedIsSurfaced() {
        when(client.retrieve(any())).thenReturn(new RagRetrieveResponse(
                List.of(new RagRetrieveResponse.Chunk("chunk-1", "doc-1", "正文", "", 0.5)),
                "KEYWORD_ONLY", true));

        String result = tool.searchKnowledgeBase("问题", 3, null);

        assertThat(result).contains("降级").contains("KEYWORD_ONLY");
    }
}
