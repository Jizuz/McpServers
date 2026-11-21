package com.jizuz.mcpserver.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GatewayToolDispatcher 单元测试：@McpTool 注册表扫描、参数绑定、
 * String/CallToolResult 双返回类型归一化、异常语义（未知工具/参数缺失/绑定失败/工具异常）。
 * 对应 spec：gateway-mcp-tools（网关直连端点分发器，method=工具名直分发）。
 */
class GatewayToolDispatcherTest {

    // ---- 测试工具 fixture：模拟真实 @McpTool 形态（name 属性优先/缺省方法名/可选参数/非工具方法） ----
    static class SampleToolBean {

        @McpTool(name = "query_weather", description = "查天气")
        public String queryWeather(@McpToolParam(description = "城市") String city) {
            return "天气:" + city;
        }

        @McpTool(description = "权益列表（无 name 属性 → 注册名应为方法名）")
        public McpSchema.CallToolResult getRightList(@McpToolParam Long userId) {
            return McpSchema.CallToolResult.builder()
                    .addTextContent("用户权益列表查询成功")
                    .structuredContent(List.of(Map.of("userId", userId)))
                    .build();
        }

        @McpTool(name = "optional_args")
        public String optionalArgs(@McpToolParam String query,
                                   @McpToolParam(required = false) Integer topK) {
            return query + "/" + (topK == null ? "default" : topK);
        }

        @McpTool(name = "boom")
        public String boom(@McpToolParam String x) {
            throw new IllegalStateException("工具内部异常");
        }

        /** 无 @McpTool 注解的方法不应被注册 */
        public String notAnMcpTool(String x) {
            return x;
        }
    }

    private GatewayToolDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new GatewayToolDispatcher(List.of(new SampleToolBean()));
    }

    @Test
    void registryScan_nameAttributeWins_fallbackToMethodName_skipNonAnnotated() {
        assertTrue(dispatcher.toolNames().contains("query_weather"), "name 属性优先");
        assertTrue(dispatcher.toolNames().contains("getRightList"), "无 name 属性时用方法名");
        assertTrue(dispatcher.toolNames().contains("optional_args"));
        assertFalse(dispatcher.toolNames().contains("notAnMcpTool"), "无注解方法不注册");
    }

    @Test
    void invoke_stringResult_normalizedToCallToolResult() {
        McpSchema.CallToolResult r = dispatcher.invoke("query_weather", Map.of("city", "北京"));
        assertNotNull(r.content());
        assertEquals(1, r.content().size());
        assertInstanceOf(McpSchema.TextContent.class, r.content().get(0));
        assertEquals("天气:北京", ((McpSchema.TextContent) r.content().get(0)).text());
    }

    @Test
    void invoke_callToolResult_passedThrough() {
        McpSchema.CallToolResult r = dispatcher.invoke("getRightList", Map.of("userId", 10001002001L));
        assertEquals("用户权益列表查询成功", ((McpSchema.TextContent) r.content().get(0)).text());
        assertNotNull(r.structuredContent(), "structuredContent 应透传");
    }

    @Test
    void invoke_paramTypeBinding_integerToLong() {
        // JSON 反序列化的数字常为 Integer，跨数值类型绑定应正确转换
        McpSchema.CallToolResult r = dispatcher.invoke("getRightList", Map.of("userId", 123));
        assertNotNull(r);
        assertNotNull(r.structuredContent());
    }

    @Test
    void invoke_optionalParamMissing_bindsNull() {
        McpSchema.CallToolResult r = dispatcher.invoke("optional_args", Map.of("query", "q"));
        assertEquals("q/default", ((McpSchema.TextContent) r.content().get(0)).text());
    }

    @Test
    void invoke_optionalParamProvided_bound() {
        McpSchema.CallToolResult r = dispatcher.invoke("optional_args", Map.of("query", "q", "topK", 5));
        assertEquals("q/5", ((McpSchema.TextContent) r.content().get(0)).text());
    }

    @Test
    void invoke_unknownTool_throwsUnknownToolException() {
        assertThrows(GatewayToolDispatcher.UnknownToolException.class,
                () -> dispatcher.invoke("no_such_tool", Map.of()));
    }

    @Test
    void invoke_requiredParamMissing_throwsInvalidParamsException() {
        assertThrows(GatewayToolDispatcher.InvalidParamsException.class,
                () -> dispatcher.invoke("query_weather", Map.of()));
    }

    @Test
    void invoke_paramBindFailure_throwsInvalidParamsException() {
        // Long 参数传入非数字字符串 → 绑定失败
        assertThrows(GatewayToolDispatcher.InvalidParamsException.class,
                () -> dispatcher.invoke("getRightList", Map.of("userId", "abc")));
    }

    @Test
    void invoke_toolThrows_wrapsToolInvocationException() {
        assertThrows(GatewayToolDispatcher.ToolInvocationException.class,
                () -> dispatcher.invoke("boom", Map.of("x", "1")));
    }

    @Test
    void invoke_nullParams_treatedAsEmpty() {
        // params 缺省（无参工具场景应可用；本例必填参数缺失 → InvalidParams，而非 NPE）
        assertThrows(GatewayToolDispatcher.InvalidParamsException.class,
                () -> dispatcher.invoke("query_weather", null));
    }

    @Test
    void serialization_fieldNamesCompatibleWithMcpSpec() throws Exception {
        // YiBot 侧解析依赖标准字段名：content / structuredContent
        ObjectMapper om = new ObjectMapper();
        McpSchema.CallToolResult r = dispatcher.invoke("getRightList", Map.of("userId", 1L));
        String json = om.writeValueAsString(r);
        assertTrue(json.contains("\"content\""));
        assertTrue(json.contains("\"structuredContent\""));
    }
}
