package com.jizuz.mcpserver.web;

import com.jizuz.mcpserver.tools.GatewayTool;
import com.jizuz.mcpserver.tools.GatewayToolDispatcher;
import com.jizuz.mcpserver.tools.ToolCategories;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GatewayMcpController 单元测试：X-MCP-Token 来源校验（fail-safe）、
 * JSON-RPC 2.0 报文校验、分发结果与错误码映射（-32600/-32601/-32602/-32603）、id 回显。
 * 对应 spec：gateway-mcp-tools（网关直连端点 POST /gateway/mcp）。
 */
class GatewayMcpControllerTest {

    // ---- 测试工具 fixture ----
    static class EchoToolBean {

        @McpTool(name = "echo")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String echo(@McpToolParam String text) {
            return "echo:" + text;
        }

        @McpTool(name = "crash")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String crash(@McpToolParam String x) {
            throw new IllegalStateException("内部堆栈细节不应外泄");
        }
    }

    private static final String AUTH_TOKEN = "mcp-tok-test-001";

    private GatewayMcpController controller;

    @BeforeEach
    void setUp() {
        controller = new GatewayMcpController(List.of(new EchoToolBean()), true, AUTH_TOKEN, null);
    }

    private static Map<String, Object> body(String method, Object id, Map<String, Object> params) {
        Map<String, Object> m = new HashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("method", method);
        m.put("params", params == null ? Map.of() : params);
        return m;
    }

    private static int errorcode(Map<String, Object> respBody) {
        Map<?, ?> error = (Map<?, ?>) respBody.get("error");
        return ((Number) error.get("code")).intValue();
    }

    // ---- 来源凭证校验 ----

    @Test
    void validToken_dispatch_returnsJsonRpcResult() {
        ResponseEntity<Map<String, Object>> resp = controller.invoke(
                AUTH_TOKEN, body("echo", 10001, Map.of("text", "hi")));
        assertEquals(200, resp.getStatusCode().value());
        Map<String, Object> rb = resp.getBody();
        assertNotNull(rb);
        assertEquals("2.0", rb.get("jsonrpc"));
        assertEquals(10001, rb.get("id"), "id 应回显");
        assertNotNull(rb.get("result"), "应含 result 字段");
        assertTrue(rb.get("result").toString().contains("echo:hi"));
        assertFalse(rb.containsKey("error"), "成功响应不应含 error");
    }

    @Test
    void missingToken_401() {
        ResponseEntity<Map<String, Object>> resp =
                controller.invoke(null, body("echo", 1, Map.of("text", "x")));
        assertEquals(401, resp.getStatusCode().value());
    }

    @Test
    void wrongToken_401() {
        ResponseEntity<Map<String, Object>> resp =
                controller.invoke("bad-token", body("echo", 1, Map.of("text", "x")));
        assertEquals(401, resp.getStatusCode().value());
    }

    @Test
    void enabledWithBlankConfigToken_failSafeRejectAll() {
        // enabled=true 且配置 token 为空 → 拒绝所有调用（fail-safe，防误配裸奔）
        GatewayMcpController failSafe = new GatewayMcpController(List.of(new EchoToolBean()), true, "", null);
        assertEquals(401, failSafe.invoke("", body("echo", 1, Map.of("text", "x"))).getStatusCode().value());
        assertEquals(401, failSafe.invoke(null, body("echo", 1, Map.of("text", "x"))).getStatusCode().value());
    }

    @Test
    void disabledAuth_skipsTokenCheck() {
        // 调试模式（enabled=false）不校验来源凭证
        GatewayMcpController debug = new GatewayMcpController(List.of(new EchoToolBean()), false, "", null);
        ResponseEntity<Map<String, Object>> resp = debug.invoke(null, body("echo", 1, Map.of("text", "x")));
        assertEquals(200, resp.getStatusCode().value());
    }
    // ---- JSON-RPC 报文校验 ----

    @Test
    void malformedRequest_missingMethod_400WithJsonRpcError() {
        Map<String, Object> bad = new HashMap<>(Map.of("jsonrpc", "2.0", "id", 1));
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, bad);
        assertEquals(400, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertEquals(-32600, errorcode(resp.getBody()));
    }

    @Test
    void malformedRequest_wrongJsonRpcVersion_400() {
        Map<String, Object> bad = new HashMap<>();
        bad.put("jsonrpc", "1.0");
        bad.put("id", 1);
        bad.put("method", "echo");
        bad.put("params", Map.of());
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, bad);
        assertEquals(400, resp.getStatusCode().value());
        assertEquals(-32600, errorcode(resp.getBody()));
    }

    @Test
    void malformedRequest_missingId_400() {
        Map<String, Object> bad = new HashMap<>();
        bad.put("jsonrpc", "2.0");
        bad.put("method", "echo");
        bad.put("params", Map.of());
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, bad);
        assertEquals(400, resp.getStatusCode().value());
    }

    // ---- 分发错误码映射 ----

    @Test
    void unknownTool_error32601() {
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, body("no_such", 7, Map.of()));
        assertEquals(200, resp.getStatusCode().value());
        assertEquals(-32601, errorcode(resp.getBody()));
        assertEquals(7, resp.getBody().get("id"), "错误响应也应回显 id");
    }

    @Test
    void missingRequiredParam_error32602() {
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, body("echo", 8, Map.of()));
        assertEquals(200, resp.getStatusCode().value());
        assertEquals(-32602, errorcode(resp.getBody()));
    }

    @Test
    void toolInternalError_resultIsError_notRpc32603() {
        // 失败语义迁移（spec: tool-failure-semantics）：工具执行异常 → result.isError=true
        //（不再 -32603，与标准端点框架行为对齐）；降级文案不泄露内部异常细节
        ResponseEntity<Map<String, Object>> resp =
                controller.invoke(AUTH_TOKEN, body("crash", 9, Map.of("x", "1")));
        assertEquals(200, resp.getStatusCode().value());
        Map<String, Object> rb = resp.getBody();
        assertNotNull(rb);
        assertNotNull(rb.get("result"), "应返回 result 字段（isError 形态）");
        McpSchema.CallToolResult r = (McpSchema.CallToolResult) rb.get("result");
        assertTrue(Boolean.TRUE.equals(r.isError()), "result.isError 应为 true");
        assertFalse(r.content().isEmpty(), "应携带降级文案");
        String text = ((McpSchema.TextContent) r.content().get(0)).text();
        assertFalse(text.contains("内部堆栈细节"), "降级文案不得泄露内部异常细节");
    }

    // ---- 细节 ----

    @Test
    void stringId_echoedAsIs() {
        ResponseEntity<Map<String, Object>> resp =
                controller.invoke(AUTH_TOKEN, body("echo", "req-abc", Map.of("text", "x")));
        assertEquals("req-abc", resp.getBody().get("id"));
    }

    @Test
    void nullParams_treatedAsEmptyForBinding() {
        // params 缺省的合法报文：echo 必填参数缺失 → -32602（非 NPE/500）
        Map<String, Object> noParams = new HashMap<>();
        noParams.put("jsonrpc", "2.0");
        noParams.put("id", 3);
        noParams.put("method", "echo");
        ResponseEntity<Map<String, Object>> resp = controller.invoke(AUTH_TOKEN, noParams);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals(-32602, errorcode(resp.getBody()));
    }

    @Test
    void resultCarriesStandardCallToolResultFields() {
        ResponseEntity<Map<String, Object>> resp =
                controller.invoke(AUTH_TOKEN, body("echo", 1, Map.of("text", "x")));
        Object result = resp.getBody().get("result");
        assertTrue(result instanceof McpSchema.CallToolResult, "result 应为标准 CallToolResult");
        McpSchema.CallToolResult r = (McpSchema.CallToolResult) result;
        assertEquals("echo:x", ((McpSchema.TextContent) r.content().get(0)).text());
    }

    // ---- GET /gateway/tools 目录端点（spec: tool-governance-metadata，鉴权与 invoke 同源）----

    @Test
    void catalog_missingToken_401() {
        ResponseEntity<List<Map<String, Object>>> resp = controller.catalog(null);
        assertEquals(401, resp.getStatusCode().value());
        assertNull(resp.getBody(), "401 应为空体");
    }

    @Test
    void catalog_wrongToken_401() {
        ResponseEntity<List<Map<String, Object>>> resp = controller.catalog("bad-token");
        assertEquals(401, resp.getStatusCode().value());
    }

    @Test
    void catalog_validToken_returnsDirectorySnapshot() {
        ResponseEntity<List<Map<String, Object>>> resp = controller.catalog(AUTH_TOKEN);
        assertEquals(200, resp.getStatusCode().value());
        List<Map<String, Object>> catalog = resp.getBody();
        assertNotNull(catalog);
        assertEquals(2, catalog.size(), "EchoToolBean 注册的两个工具");
        Map<String, Object> entry = catalog.get(0);
        for (String field : List.of("name", "category", "version", "state",
                "description", "readOnly", "params")) {
            assertTrue(entry.containsKey(field), "目录条目应含字段: " + field);
        }
        assertEquals("health", entry.get("category"), "治理元数据应出现在目录中");
    }
}
