package com.jizuz.mcpserver.web;

import com.jizuz.mcpserver.tools.GatewayToolDispatcher;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关直连端点（spec: gateway-mcp-tools / tool-governance-metadata / tool-failure-semantics）。
 *
 * <p>POST /gateway/mcp：接收 DubheHub 网关透传的简化 JSON-RPC 2.0 报文
 * （method=工具名直分发，区别于标准 /mcp 的 tools/call）：
 * <ol>
 *   <li>来源凭证校验：X-MCP-Token 与配置一致（enabled=true 且配置为空 → fail-safe 全拒）；</li>
 *   <li>报文校验：jsonrpc=2.0 / method 非空 / id 存在（网关侧已校验，此处纵深防御）；</li>
 *   <li>分发到双注解工具方法，调用方错误走 JSON-RPC 错误码
 *       （未知工具 -32601 / 参数无效 -32602）；工具执行失败（内部异常 / 下游降级）
 *       统一走 {@code result.isError=true} + 降级文案（与标准端点框架行为对齐，不再 -32603）；</li>
 *   <li>成功响应 {"jsonrpc":"2.0","id":N,"result":CallToolResult}（content/structuredContent 标准字段）。</li>
 * </ol>
 *
 * <p>GET /gateway/tools：目录端点，输出工具治理元数据快照（鉴权与 invoke 同源）。
 */
@RestController
@RequestMapping("/gateway")
public class GatewayMcpController {

    private static final Logger log = LoggerFactory.getLogger(GatewayMcpController.class);

    /** JSON-RPC 标准错误码 */
    private static final int INVALID_REQUEST = -32600;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;

    private final GatewayToolDispatcher dispatcher;
    private final boolean authEnabled;
    private final String authToken;

    public GatewayMcpController(List<Object> toolBeans,
                                @Value("${mcp.gateway-auth.enabled:true}") boolean authEnabled,
                                @Value("${mcp.gateway-auth.token:}") String authToken,
                                MeterRegistry meterRegistry) {
        this.dispatcher = new GatewayToolDispatcher(toolBeans, meterRegistry);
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
        }
        // 工具执行失败（内部异常 / 降级）已由 Dispatcher 统一为 result.isError=true 形态返回
        //（spec: tool-failure-semantics，废弃历史 -32603 口径，与标准端点框架行为对齐）
    }

    /**
     * 目录端点（spec: tool-governance-metadata）：返回全部工具的治理元数据快照
     * （name / category / version / state / description / readOnly / params 摘要，按注册序）。
     * 鉴权与 {@code POST /gateway/mcp} 同源（{@code X-MCP-Token}）；无 / 错 token → HTTP 401 空体。
     */
    @GetMapping("/tools")
    public ResponseEntity<List<Map<String, Object>>> catalog(
            @RequestHeader(value = "X-MCP-Token", required = false) String token) {
        if (!authorized(token)) {
            log.warn("gateway tools catalog denied: unauthorized source");
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(dispatcher.catalog());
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
