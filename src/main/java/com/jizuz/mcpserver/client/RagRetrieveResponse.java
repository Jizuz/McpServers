package com.jizuz.mcpserver.client;

import java.util.List;

/**
 * 检索响应（HolaRAG 的返回）。
 *
 * @param chunks   命中分片（正文取自权威源）
 * @param mode     实际生效的召回通路
 * @param degraded 本次检索是否降级
 */
public record RagRetrieveResponse(List<Chunk> chunks, String mode, boolean degraded) {

    public RagRetrieveResponse {
        chunks = chunks == null ? List.of() : List.copyOf(chunks);
    }

    /**
     * 命中分片。
     *
     * @param chunkId     分片 ID
     * @param docId       文档 ID
     * @param content     分片正文
     * @param headingPath 章节路径
     * @param score       融合分值
     */
    public record Chunk(String chunkId,
                        String docId,
                        String content,
                        String headingPath,
                        double score) {
    }
}
