package com.jizuz.mcpserver.client;

import com.jizuz.mcpserver.config.RagEngineProperties;
import com.jizuz.mcpserver.web.GatewayIdentity;
import com.jizuz.mcpserver.web.GatewayIdentityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * RAG 引擎（HolaRAG）HTTP 客户端。
 *
 * <p><b>只做转发，不做业务逻辑</b>：mcp-servers 不再持有索引、解析、分块、
 * 权限判定——这些全部在 RAG 引擎侧完成（README §7.1.1）。
 *
 * <p><b>身份头透传</b>：把网关注入的 {@code X-User-Id} / {@code X-User-Scopes}
 * 原样带给 RAG 引擎——RAG 引擎据此解析可见范围；本服务不解析 scope、不缓存权限、
 * 也不透传任何客户端提供的权限标签。
 */
@Component
public class RagEngineClient {

    private static final Logger log = LoggerFactory.getLogger(RagEngineClient.class);

    private final RagEngineProperties properties;
    private final RestTemplate restTemplate;

    public RagEngineClient(RagEngineProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMillis());
        factory.setReadTimeout(properties.getReadTimeoutMillis());
        this.restTemplate = new RestTemplate(factory);
    }

    /**
     * 调用 RAG 引擎检索。
     *
     * @param request 检索请求
     * @return 检索响应
     * @throws RagEngineException 引擎不可用、身份被拒或参数非法
     */
    public RagRetrieveResponse retrieve(RagRetrieveRequest request) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-App-Id", properties.getAppId());
        GatewayIdentity identity = GatewayIdentityContext.current();
        if (identity != null) {
            if (identity.hasUserId()) {
                headers.set("X-User-Id", identity.userId());
            }
            if (identity.scopes() != null && !identity.scopes().isBlank()) {
                headers.set("X-User-Scopes", identity.scopes());
            }
        }
        HttpEntity<RagRetrieveRequest> entity = new HttpEntity<>(request, headers);
        String url = properties.getBaseUrl() + properties.getRetrievePath();
        try {
            return restTemplate.postForObject(url, entity, RagRetrieveResponse.class);
        } catch (HttpStatusCodeException e) {
            // 身份被拒 / 参数非法 / 限流：都不是「引擎挂了」，不能一概当成降级
            throw new RagEngineException(describe(e.getStatusCode().value()), e);
        } catch (RestClientException e) {
            throw new RagEngineException("RAG 引擎不可用: " + e.getMessage(), e);
        }
    }

    /**
     * 按状态码给出可对用户展示的原因。
     */
    private static String describe(int status) {
        return switch (status) {
            case 401 -> "身份校验未通过";
            case 403 -> "无权访问该范围的知识库";
            case 429 -> "请求过于频繁，请稍后重试";
            default -> "RAG 引擎返回错误状态 " + status;
        };
    }
}
