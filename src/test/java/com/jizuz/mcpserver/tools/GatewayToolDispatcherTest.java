package com.jizuz.mcpserver.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jizuz.mcpserver.client.RagEngineClient;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * GatewayToolDispatcher 单元测试：@McpTool 注册表扫描、参数绑定、
 * String/CallToolResult 双返回类型归一化、异常语义（未知工具/参数缺失/绑定失败/工具异常）。
 * 对应 spec：gateway-mcp-tools（网关直连端点分发器，method=工具名直分发）。
 */
class GatewayToolDispatcherTest {

    // ---- 测试工具 fixture：模拟真实 @McpTool 形态（name 属性优先/缺省方法名/可选参数/非工具方法） ----
    static class SampleToolBean {

        @McpTool(name = "query_weather", description = "查天气")
        @GatewayTool(category = ToolCategories.WEATHER)
        public String queryWeather(@McpToolParam(description = "城市") String city) {
            return "天气:" + city;
        }

        @McpTool(description = "权益列表（无 name 属性 → 注册名应为方法名）")
        @GatewayTool(category = ToolCategories.MEMBER)
        public McpSchema.CallToolResult getRightList(@McpToolParam Long userId) {
            return McpSchema.CallToolResult.builder()
                    .addTextContent("用户权益列表查询成功")
                    .structuredContent(List.of(Map.of("userId", userId)))
                    .build();
        }

        @McpTool(name = "optional_args")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String optionalArgs(@McpToolParam String query,
                                   @McpToolParam(required = false) Integer topK) {
            return query + "/" + (topK == null ? "default" : topK);
        }

        @McpTool(name = "boom")
        @GatewayTool(category = ToolCategories.HEALTH)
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
    void invoke_toolThrows_internalErrorResultNotException() {
        // 失败语义迁移（spec: tool-failure-semantics）：工具内部异常 → isError=true 结果
        //（废弃 ToolInvocationException → -32603 口径，与标准端点框架包装行为对齐）
        McpSchema.CallToolResult r = dispatcher.invoke("boom", Map.of("x", "1"));
        assertTrue(Boolean.TRUE.equals(r.isError()), "内部异常应转 isError=true 结果");
        assertEquals(1, r.content().size());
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

    // ---- 双注解成对性与启动校验（spec: tool-governance-metadata，四条 fail-fast）----

    /** 只标注 @GatewayTool 的方法（漏协议注解 → 标准端点静默丢工具，须启动期暴露）。 */
    static class GatewayOnlyToolBean {

        @GatewayTool(category = ToolCategories.HEALTH)
        public String onlyGateway(@McpToolParam String x) {
            return x;
        }
    }

    /** 只标注 @McpTool 的方法（漏治理注解 → 目录/指标缺元数据，须启动期暴露）。 */
    static class McpOnlyToolBean {

        @McpTool(name = "mcp_only")
        public String mcpOnly(@McpToolParam String x) {
            return x;
        }
    }

    /** 两个方法声明同一工具名（现状为 LinkedHashMap.put 静默覆盖，须改为启动失败）。 */
    static class DuplicateNameToolBean {

        @McpTool(name = "dup_tool")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String first(@McpToolParam String x) {
            return x;
        }

        @McpTool(name = "dup_tool")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String second(@McpToolParam String x) {
            return x;
        }
    }

    /** category 不在受控词表（大小写拼写漂移 Member）。 */
    static class BadCategoryToolBean {

        @McpTool(name = "bad_category")
        @GatewayTool(category = "Member")
        public String badCategory(@McpToolParam String x) {
            return x;
        }
    }

    /** version 非纯数字（v1）。 */
    static class BadVersionToolBean {

        @McpTool(name = "bad_version")
        @GatewayTool(category = ToolCategories.HEALTH, version = "v1")
        public String badVersion(@McpToolParam String x) {
            return x;
        }
    }

    @Test
    void constructor_gatewayToolOnly_failsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new GatewayToolDispatcher(List.of(new GatewayOnlyToolBean())));
        assertTrue(e.getMessage().contains("onlyGateway"), "异常信息应携带方法签名");
    }

    @Test
    void constructor_mcpToolOnly_failsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new GatewayToolDispatcher(List.of(new McpOnlyToolBean())));
        assertTrue(e.getMessage().contains("mcpOnly"), "异常信息应携带方法签名");
    }

    @Test
    void constructor_duplicateToolName_failsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new GatewayToolDispatcher(List.of(new DuplicateNameToolBean())));
        assertTrue(e.getMessage().contains("dup_tool"), "异常信息应携带冲突工具名");
    }

    @Test
    void constructor_categoryNotInVocabulary_failsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new GatewayToolDispatcher(List.of(new BadCategoryToolBean())));
        assertTrue(e.getMessage().contains("Member"), "异常信息应携带非法 category 值");
    }

    @Test
    void constructor_versionNotNumeric_failsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new GatewayToolDispatcher(List.of(new BadVersionToolBean())));
        assertTrue(e.getMessage().contains("v1"), "异常信息应携带非法 version 值");
    }

    // ---- catalog() 目录出口（spec: tool-governance-metadata 输出定义）----

    /** 目录断言专用：单方法 bean，跨 bean 注册序 = List 传入序（稳定可控）。 */
    static class CatalogHealthToolBean {

        @McpTool(name = "t_health", description = "测试健康工具",
                annotations = @McpTool.McpAnnotations(readOnlyHint = true))
        @GatewayTool(category = ToolCategories.HEALTH)
        public String tHealth(@McpToolParam(description = "查询词") String query,
                              @McpToolParam(description = "TopK", required = false) Integer topK) {
            return query;
        }
    }

    static class CatalogWeatherToolBean {

        @McpTool(name = "t_weather", description = "测试天气工具")
        @GatewayTool(category = ToolCategories.WEATHER, version = "2", state = GatewayTool.ToolState.BETA)
        public String tWeather(@McpToolParam(description = "城市") String city) {
            return city;
        }
    }

    static class DeprecatedToolBean {

        @McpTool(name = "t_deprecated", description = "已废弃的工具")
        @GatewayTool(category = ToolCategories.MEMBER, state = GatewayTool.ToolState.DEPRECATED)
        public String tDeprecated(@McpToolParam String x) {
            return x;
        }
    }

    @Test
    void catalog_contentAndOrder_byRegistrationSequence() {
        GatewayToolDispatcher d = new GatewayToolDispatcher(
                List.of(new CatalogHealthToolBean(), new CatalogWeatherToolBean()));
        List<Map<String, Object>> catalog = d.catalog();

        assertEquals(2, catalog.size(), "目录条目数 = 注册工具数");

        Map<String, Object> health = catalog.get(0);
        assertEquals("t_health", health.get("name"));
        assertEquals("health", health.get("category"));
        assertEquals("1", health.get("version"), "version 缺省默认 1");
        assertEquals("STABLE", health.get("state"), "state 缺省默认 STABLE");
        assertEquals("测试健康工具", health.get("description"));
        assertEquals(true, health.get("readOnly"), "readOnly ← McpAnnotations.readOnlyHint");
        assertFalse(health.containsKey("inputSchema"), "目录不暴露 inputSchema（标准端点职责）");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> params = (List<Map<String, Object>>) health.get("params");
        assertEquals(2, params.size(), "params 摘要数 = 方法参数数");
        assertEquals(Map.of("name", "query", "required", true, "description", "查询词"), params.get(0));
        assertEquals(Map.of("name", "topK", "required", false, "description", "TopK"), params.get(1));

        Map<String, Object> weather = catalog.get(1);
        assertEquals("t_weather", weather.get("name"));
        assertEquals("weather", weather.get("category"));
        assertEquals("2", weather.get("version"));
        assertEquals("BETA", weather.get("state"));
        assertEquals(false, weather.get("readOnly"), "无 @McpAnnotations → readOnly false");
    }

    @Test
    void catalog_deprecatedState_descriptionPrefixed() {
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new DeprecatedToolBean()));
        Map<String, Object> entry = d.catalog().get(0);
        assertEquals("DEPRECATED", entry.get("state"));
        assertTrue(String.valueOf(entry.get("description")).startsWith("[已废弃]"),
                "DEPRECATED 工具目录 description 前缀 [已废弃]");
    }

    @Test
    void betaState_stillInvokable_andCatalogMarked() {
        // 分支场景：BETA 工具两端点均可见可调，目录标记 BETA（由调用方自行规避试验期风险）
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new CatalogWeatherToolBean()));
        McpSchema.CallToolResult r = d.invoke("t_weather", Map.of("city", "北京"));
        assertEquals("北京", ((McpSchema.TextContent) r.content().get(0)).text());
        assertEquals("BETA", d.catalog().get(0).get("state"));
    }

    // ---- 失败语义（spec: tool-failure-semantics：参数语义错误归 -32602；其他异常归 isError）----

    /** 工具内参数语义校验失败（如 query 空白）→ 应转译为 -32602。 */
    static class InvalidArgToolBean {

        @McpTool(name = "invalid_arg")
        @GatewayTool(category = ToolCategories.HEALTH)
        public String invalidArg(@McpToolParam String query) {
            throw new IllegalArgumentException("查询内容不能为空");
        }
    }

    /** 工具主动返回 isError CallToolResult（降级档）→ normalize 应原样透传。 */
    static class ErrorResultToolBean {

        @McpTool(name = "degraded_result")
        @GatewayTool(category = ToolCategories.HEALTH)
        public McpSchema.CallToolResult degradedResult(@McpToolParam String x) {
            return McpSchema.CallToolResult.builder()
                    .isError(true)
                    .addTextContent("工具暂不可用（网络超时）。请如实告知用户当前无法提供该能力，"
                            + "建议稍后重试；不要编造结果。")
                    .build();
        }
    }

    @Test
    void invoke_toolThrowsIllegalArgument_wrappedAsInvalidParams() {
        // 工具内参数语义校验失败 → 转译为 -32602（调用方错误归调用方错误码，不再混入 result 文本）
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new InvalidArgToolBean()));
        GatewayToolDispatcher.InvalidParamsException e = assertThrows(
                GatewayToolDispatcher.InvalidParamsException.class,
                () -> d.invoke("invalid_arg", Map.of("query", "q")));
        assertTrue(e.getMessage().contains("查询内容不能为空"), "应透传工具的参数语义错误信息");
    }

    @Test
    void invoke_toolThrowsRuntime_errorResultIsError() {
        // 工具其他异常 → isError=true 内部错误结果（不再抛 ToolInvocationException）
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new SampleToolBean()));
        McpSchema.CallToolResult r = d.invoke("boom", Map.of("x", "1"));
        assertTrue(Boolean.TRUE.equals(r.isError()), "应返回 isError=true 结果");
        assertNotNull(r.content());
    }

    @Test
    void invoke_toolReturnsIsErrorResult_passedThrough() {
        // 边界：工具返回类型混用（成功返 String / 失败返 isError CallToolResult）→ normalize 原样透传
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new ErrorResultToolBean()));
        McpSchema.CallToolResult r = d.invoke("degraded_result", Map.of("x", "1"));
        assertTrue(Boolean.TRUE.equals(r.isError()), "isError 应透传不被改写");
        assertTrue(((McpSchema.TextContent) r.content().get(0)).text().contains("不要编造"));
    }

    // ---- 真实工具 bean 目录计数（spec: tool-governance-metadata 正向验收用例）----

    @Test
    void realTools_sixTools_fourCategories_allStableVersionOne() {
        // 直传真实工具 bean（mock 外部依赖），验证存量 6 工具的治理元数据全景
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(
                new RagTool(mock(RagEngineClient.class)),
                new WeatherTool(mock(RestTemplate.class), "https://wttr.in/%s?format=j1&lang=zh"),
                new RightTool(),
                new LocationMapTool()));
        List<Map<String, Object>> catalog = d.catalog();

        assertEquals(6, catalog.size(), "6 个工具：health×1 / weather×1 / member×3 / store×1");
        Map<String, Long> categories = catalog.stream()
                .collect(Collectors.groupingBy(e -> (String) e.get("category"), Collectors.counting()));
        assertEquals(1L, categories.get("health"));
        assertEquals(1L, categories.get("weather"));
        assertEquals(3L, categories.get("member"));
        assertEquals(1L, categories.get("store"));
        for (Map<String, Object> entry : catalog) {
            assertEquals("STABLE", entry.get("state"), "存量工具全部 STABLE（零流量不设 BETA 观察期）");
            assertEquals("1", entry.get("version"), "版本均为 1");
        }
        Set<String> names = catalog.stream()
                .map(e -> (String) e.get("name")).collect(Collectors.toSet());
        assertEquals(Set.of("search_knowledge_base", "get_weather", "get_right_list",
                "valid_right", "appoint_service", "get_nearby_stores"), names,
                "queryWeather 已显式声明为 get_weather（snake_case 统一）");
    }

    // ---- 观测（spec: tool-observability：mcp.tool.call Timer/Counter，tag: tool/category/outcome）----

    @Test
    void metrics_counterAndTimerIncremented_withGovernanceTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new SampleToolBean()), registry);

        McpSchema.CallToolResult r = d.invoke("query_weather", Map.of("city", "北京"));

        assertNotNull(r);
        Timer timer = registry.find("mcp.tool.call").timer();
        assertNotNull(timer, "mcp.tool.call Timer 应注册");
        assertEquals(1L, timer.count(), "调用后计数 +1（Timer.count 承载调用计数）");
        assertEquals("query_weather", timer.getId().getTag("tool"));
        assertEquals("weather", timer.getId().getTag("category"));
        assertEquals("ok", timer.getId().getTag("outcome"), "成功调用 outcome=ok");
        assertTrue(timer.totalTime(TimeUnit.NANOSECONDS) > 0, "耗时应被记录");
    }

    @Test
    void metrics_degradedOutcome_whenToolReturnsIsError() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new ErrorResultToolBean()), registry);

        d.invoke("degraded_result", Map.of("x", "1"));

        Timer timer = registry.find("mcp.tool.call").tag("outcome", "degraded").timer();
        assertNotNull(timer, "degraded outcome 维度应存在");
        assertEquals(1L, timer.count(), "工具返回 isError=true → outcome=degraded 计数 +1");
    }

    @Test
    void metrics_internalErrorOutcome_whenToolThrows() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayToolDispatcher d = new GatewayToolDispatcher(List.of(new SampleToolBean()), registry);

        d.invoke("boom", Map.of("x", "1"));

        Timer timer = registry.find("mcp.tool.call").tag("outcome", "internal_error").timer();
        assertNotNull(timer, "internal_error outcome 维度应存在");
        assertEquals(1L, timer.count(), "工具内部异常 → outcome=internal_error 计数 +1");
    }
}

