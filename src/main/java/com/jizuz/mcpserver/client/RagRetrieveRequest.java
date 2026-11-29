package com.jizuz.mcpserver.client;

/**
 * 检索请求（转发给 HolaRAG）。
 *
 * @param query     查询词
 * @param topK      返回条数
 * @param bizDomain 业务域（可选，<b>只能收窄</b>：与 RAG 引擎按身份算出的可见域求交集）
 */
public record RagRetrieveRequest(String query, Integer topK, String bizDomain) {
}
