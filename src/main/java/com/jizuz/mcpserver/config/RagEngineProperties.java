package com.jizuz.mcpserver.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * RAG 引擎（HolaRAG）接入参数。
 *
 * <p>mcp-servers 自改造后<b>不再持有任何 RAG 业务逻辑</b>，只做 MCP 工具封装：
 * 检索请求全部转发给 HolaRAG 的 {@code POST /api/v1/retrieve}。
 */
@ConfigurationProperties(prefix = "rag-engine")
public class RagEngineProperties {

    /** RAG 引擎基地址（如 http://127.0.0.1:8080）。 */
    private String baseUrl = "http://127.0.0.1:8080";

    /** 检索端点路径。 */
    private String retrievePath = "/api/v1/retrieve";

    /** 连接超时（毫秒）。 */
    private int connectTimeoutMillis = 1000;

    /** 读取超时（毫秒）——必须大于 RAG 引擎的全链路预算（默认 800ms）。 */
    private int readTimeoutMillis = 1500;

    /** 调用方应用 ID（透传给 RAG 引擎用于检索审计）。 */
    private String appId = "mcp-servers";

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getRetrievePath() {
        return retrievePath;
    }

    public void setRetrievePath(String retrievePath) {
        this.retrievePath = retrievePath;
    }

    public int getConnectTimeoutMillis() {
        return connectTimeoutMillis;
    }

    public void setConnectTimeoutMillis(int connectTimeoutMillis) {
        this.connectTimeoutMillis = connectTimeoutMillis;
    }

    public int getReadTimeoutMillis() {
        return readTimeoutMillis;
    }

    public void setReadTimeoutMillis(int readTimeoutMillis) {
        this.readTimeoutMillis = readTimeoutMillis;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }
}
