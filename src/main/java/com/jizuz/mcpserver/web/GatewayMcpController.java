package com.jizuz.mcpserver.web;

import com.jizuz.mcpserver.tools.GatewayToolDispatcher;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关直连端点（spec: gateway-mcp-tools）。
 *
 * POST /gateway/mcp：接收 DubheHub 网关透传的简化 JSON-RPC 2.0 报文
 * （method=工具名直分发，区别于标准 /mcp 的 tools/call）：
 * 1. 来源凭证校验：X-MCP-Token 与配置一致（enabled=true 且配置为空 → fail-safe 全拒）；
 * 2. 报文校验：jsonrpc=2.0 / method 非空 / id 存在（网关侧已校验，此处纵深防御）；
 * 3. 分发到 @McpTool 方法，错误映射：未知工具 -32601 / 参数无效 -32602 / 内部异常 -32603；
 * 4. 成功响应 {"jsonrpc":"2.0","id":N,"result":CallToolResult}（content/structuredContent 标准字段）。
 */
@RestController
@RequestMapping("/gateway")
public class GatewayMcpController {

    private static final Logger log = LoggerFactory.getLogger(GatewayMcpController.class);

    /** JSON-RPC 标准错误码 */
    private static final int INVALID_REQUEST = -32600;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;
    private static final int INTERNAL_ERROR = -32603;

    private final GatewayToolDispatcher dispatcher;
    private final boolean authEnabled;
    private final String authToken;

    public GatewayMcpController(List<Object> toolBeans,
                                @Value("${mcp.gateway-auth.enabled:true}") boolean authEnabled,
                                @Value("${mcp.gateway-auth.token:}") String authToken) {
        this.dispatcher = new GatewayToolDispatcher(toolBeans);
        this.authEnabled = authEnabled;
        this.authToken = authToken == null ? "" : authToken;
        log.info("GatewayMcpController init: tools={}, authEnabled={}, failSafe={}",
                dispatcher.toolNames(), authEnabled, authEnabled && this.authToken.isEmpty());
    }

    @PostMapping("/mcp")
    public ResponseEntity<Map<String, Object>> invoke(
            @RequestHeader(value = "X-MCP-Token", required = false) String token,
            @RequestBody Map<String, Object> body) {
        if (!authorized(token)) {
            log.warn("gateway mcp denied: unauthorized source");
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        if (!validRequest(body)) {
            return badRequest(body.get("id"));
        }
        Object id = body.get("id");
        String method = String.valueOf(body.get("method"));
        @SuppressWarnings("unchecked")
        Map<String, Object> params = body.get("params") instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : Map.of();
        try {
            McpSchema.CallToolResult result = dispatcher.invoke(method, params);
            return ok(id, result);
        } catch (GatewayToolDispatcher.UnknownToolException e) {
            return rpcError(id, METHOD_NOT_FOUND, "工具未注册: " + method);
        } catch (GatewayToolDispatcher.InvalidParamsException e) {
            return rpcError(id, INVALID_PARAMS, "参数无效: " + e.getMessage());
        } catch (GatewayToolDispatcher.ToolInvocationException e) {
            log.error("gateway mcp tool invocation failed: {}", method, e);
            return rpcError(id, INTERNAL_ERROR, "工具执行失败");
        }
    }

    private boolean authorized(String token) {
        if (!authEnabled) {
            return true; // 调试模式（生产默认 enabled=true）
        }
        return !authToken.isEmpty() && token != null && token.equals(authToken);
    }

    private boolean validRequest(Map<String, Object> body) {
        return body != null
                && "2.0".equals(body.get("jsonrpc"))
                && body.get("id") != null
                && body.get("method") instanceof String m && !m.isEmpty();
    }

    private ResponseEntity<Map<String, Object>> ok(Object id, McpSchema.CallToolResult result) {
        Map<String, Object> resp = new HashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return ResponseEntity.ok(resp);
    }

    private ResponseEntity<Map<String, Object>> rpcError(Object id, int code, String message) {
        Map<String, Object> resp = new HashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", Map.of("code", code, "message", message));
        return ResponseEntity.ok(resp);
    }

    private ResponseEntity<Map<String, Object>> badRequest(Object id) {
        Map<String, Object> resp = new HashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", Map.of("code", INVALID_REQUEST, "message", "非法 JSON-RPC 2.0 报文"));
        return ResponseEntity.badRequest().body(resp);
    }
}
