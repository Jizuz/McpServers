package com.jizuz.mcpserver.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 网关直连端点分发器（spec: gateway-mcp-tools / tool-governance-metadata）。
 *
 * 启动时扫描给定工具 bean 集合中的 {@code @McpTool} + {@code @GatewayTool} 双注解方法
 * （成对识别，任一缺失 → 启动 fail-fast），执行四条启动校验
 * （成对 / 工具名唯一 / category 受控词表 / version 纯数字），
 * 建立「工具名 → (bean, Method)」注册表（@McpTool.name 属性优先于方法名）；
 * invoke 按 method=工具名直接分发：
 * - Jackson 按参数名绑定 params（数值等跨类型自动转换）；
 * - @McpToolParam(required=false) 的参数缺失绑 null，必填缺失抛 InvalidParamsException；
 * - String 返回归一化为 CallToolResult（文本块），CallToolResult 原样透传；
 * - 异常语义见 invoke（未知工具 / 参数无效），由 GatewayMcpController 映射 JSON-RPC 错误码。
 */
@Slf4j
public class GatewayToolDispatcher {

    /** 编译期未保留参数名时的兜底命名模式（-parameters 未开启则绑定必然失败，前置暴露） */
    private static final Pattern SYNTHETIC_PARAM_NAME = Pattern.compile("^arg\\d+$");

    /** 契约版本号格式：纯数字（^\d+$）。 */
    private static final Pattern VERSION_PATTERN = Pattern.compile("^\\d+$");

    /** 观测指标名（Timer 耗时分布 + Counter 调用计数，同名共存）。 */
    private static final String METRIC_NAME = "mcp.tool.call";

    /** 调用结果观测维度（spec: tool-observability）。 */
    private static final String OUTCOME_OK = "ok";
    private static final String OUTCOME_DEGRADED = "degraded";
    private static final String OUTCOME_INTERNAL_ERROR = "internal_error";

    private final Map<String, ToolEntry> registry = new LinkedHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** 可空：null 时跳过指标采集（单测直传 / 观测旁路）。 */
    private final MeterRegistry meterRegistry;

    private record ToolEntry(Object bean, Method method, ToolMeta meta) {}

    /** 目录条目元数据（扫描期构建缓存，运行时零反射开销）。 */
    public record ToolMeta(String name, String category, String version, String state,
                           String description, boolean readOnly, List<Map<String, Object>> params) {}

    public GatewayToolDispatcher(Collection<Object> toolBeans) {
        this(toolBeans, null);
    }

    public GatewayToolDispatcher(Collection<Object> toolBeans, MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        for (Object bean : toolBeans) {
            for (Method method : bean.getClass().getDeclaredMethods()) {
                // 双注解成对识别：均未标注 → 普通业务方法，跳过
                McpTool mcpAnnotation = method.getAnnotation(McpTool.class);
                GatewayTool gatewayAnnotation = method.getAnnotation(GatewayTool.class);
                if (mcpAnnotation == null && gatewayAnnotation == null) {
                    continue;
                }
                // 校验①：只标其一 → fail-fast（防「标准端点静默丢工具」与「目录/指标缺元数据」两种漂移）
                if (mcpAnnotation == null || gatewayAnnotation == null) {
                    throw new IllegalStateException(
                            "工具方法注解不成对（须同时标注 @McpTool 与 @GatewayTool）: " + method);
                }
                String name = (mcpAnnotation.name() == null || mcpAnnotation.name().isEmpty())
                        ? method.getName() : mcpAnnotation.name();
                // 校验②：工具名重复 → fail-fast（替换既有 LinkedHashMap.put 静默覆盖）
                if (registry.containsKey(name)) {
                    throw new IllegalStateException("工具名重复注册: " + name + "，冲突方法: " + method);
                }
                // 校验③：category 受控词表（杜绝 Member / membership 等拼写漂移）
                if (!ToolCategories.contains(gatewayAnnotation.category())) {
                    throw new IllegalStateException(
                            "工具 category 不在受控词表(health/weather/member/store): "
                                    + gatewayAnnotation.category() + "，方法: " + method);
                }
                // 校验④：version 纯数字
                if (!VERSION_PATTERN.matcher(gatewayAnnotation.version()).matches()) {
                    throw new IllegalStateException(
                            "工具 version 须为纯数字: " + gatewayAnnotation.version()
                                    + "，方法: " + method);
                }
                // 工具 bean 可能为非 public 类（跨包反射调用会 IllegalAccessException），统一放开
                method.setAccessible(true);
                registry.put(name,
                        new ToolEntry(bean, method, buildMeta(name, method, mcpAnnotation, gatewayAnnotation)));
            }
        }
        Map<String, Long> categoryCount = registry.values().stream()
                .collect(Collectors.groupingBy(entry -> entry.meta().category(), Collectors.counting()));
        log.info("GatewayToolDispatcher registered, tools={}, categories={}", registry.size(), categoryCount);
    }

    /** 已注册工具名集合（网关直连端点诊断/日志用）。 */
    public Set<String> toolNames() {
        return Collections.unmodifiableSet(registry.keySet());
    }

    /**
     * 目录快照（spec: tool-governance-metadata 输出定义）：按注册序输出全部工具的
     * name / category / version / state / description / readOnly / params 摘要；
     * DEPRECATED 工具 description 前缀「[已废弃]」；不暴露 inputSchema（标准端点 tools/list 职责）。
     */
    public List<Map<String, Object>> catalog() {
        List<Map<String, Object>> list = new ArrayList<>(registry.size());
        for (ToolEntry entry : registry.values()) {
            ToolMeta meta = entry.meta();
            String description = meta.description();
            if ("DEPRECATED".equals(meta.state())
                    && (description == null || !description.startsWith("[已废弃]"))) {
                description = "[已废弃] " + description;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", meta.name());
            item.put("category", meta.category());
            item.put("version", meta.version());
            item.put("state", meta.state());
            item.put("description", description);
            item.put("readOnly", meta.readOnly());
            item.put("params", meta.params());
            list.add(item);
        }
        return list;
    }

    /** 扫描期构建目录元数据（params 摘要缓存，运行时零反射）。 */
    private static ToolMeta buildMeta(String name, Method method, McpTool mcp, GatewayTool gov) {
        McpTool.McpAnnotations annotations = mcp.annotations();
        boolean readOnly = annotations != null && annotations.readOnlyHint();
        List<Map<String, Object>> params = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            McpToolParam param = parameter.getAnnotation(McpToolParam.class);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("name", parameter.getName());
            summary.put("required", param != null && param.required());
            summary.put("description", param == null ? "" : param.description());
            params.add(summary);
        }
        return new ToolMeta(name, gov.category(), gov.version(), gov.state().name(),
                mcp.description(), readOnly, List.copyOf(params));
    }

    /**
     * 分发调用：method=工具名 → 绑定参数 → 反射调用 → 归一化返回。
     *
     * <p>失败语义（spec: tool-failure-semantics，与标准端点框架行为对齐）：
     * <ul>
     *   <li>工具方法抛 {@link IllegalArgumentException}（参数语义校验失败，如 query 空白）
     *       → 转译为 {@link InvalidParamsException}（JSON-RPC -32602，调用方错误归调用方错误码）；</li>
     *   <li>工具其他异常（bug / 契约破坏）→ 返回 {@code CallToolResult(isError=true)} 内部错误结果
     *       （error 级日志保留全量堆栈，不吞异常）；</li>
     *   <li>工具返回的 isError CallToolResult（降级档）→ normalize 原样透传。</li>
     * </ul>
     *
     * @throws UnknownToolException     工具未注册（JSON-RPC -32601）
     * @throws InvalidParamsException   必填参数缺失、类型绑定失败或工具内参数语义校验失败（JSON-RPC -32602）
     */
    public McpSchema.CallToolResult invoke(String toolName, Map<String, Object> params) {
        log.info("GatewayToolDispatcher invoke, tool: {}, params: {}", toolName, params);
        ToolEntry entry = registry.get(toolName);
        if (entry == null) {
            throw new UnknownToolException(toolName);
        }
        long startNanos = System.nanoTime();
        Object[] args = bindArguments(entry.method(), params == null ? Map.of() : params);
        Object result;
        McpSchema.CallToolResult callResult;
        try {
            result = entry.method().invoke(entry.bean(), args);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof IllegalArgumentException iae) {
                // 工具内参数语义校验失败 → -32602（消息透传工具的语义描述，如「查询内容不能为空」）
                throw new InvalidParamsException(iae.getMessage(), iae);
            }
            // 工具内部异常 → isError=true 内部错误结果（替代历史 -32603 口径；不吞异常，日志全量堆栈）
            log.error("mcp tool internal error, tool: {}", toolName, cause);
            callResult = McpSchema.CallToolResult.builder()
                    .isError(true)
                    .addTextContent("工具内部错误（" + toolName + "），请稍后重试；不要编造结果。")
                    .build();
            observe(entry.meta(), OUTCOME_INTERNAL_ERROR, System.nanoTime() - startNanos);
            return callResult;
        }
        callResult = normalize(result);
        // 工具主动返回 isError=true（降级档，如 RAG/天气下游故障）→ outcome=degraded；成功 → ok
        String outcome = Boolean.TRUE.equals(callResult.isError()) ? OUTCOME_DEGRADED : OUTCOME_OK;
        observe(entry.meta(), outcome, System.nanoTime() - startNanos);
        return callResult;
    }

    /**
     * 观测旁路（spec: tool-observability）：结构化日志五 tag
     * （tool / category / version / state / outcome）+ {@code mcp.tool.call} Timer。
     * Timer（tag: tool / category / outcome）同时承载耗时分布（duration）与调用计数
     * （{@code Timer#count()}）——Micrometer meter 唯一性为 name + tags（不含类型），
     * 同名同 tags 的 Timer 与 Counter 无法并存（会抛 IllegalArgumentException），
     * 故以单一 Timer 等价承载 spec 的 Timer + Counter 两项观测语义。
     * 指标采集自身异常不阻断工具调用结果返回。
     */
    private void observe(ToolMeta meta, String outcome, long durationNanos) {
        log.info("mcp tool call, tool: {}, category: {}, version: {}, state: {}, outcome: {}",
                meta.name(), meta.category(), meta.version(), meta.state(), outcome);
        if (meterRegistry == null) {
            return;
        }
        try {
            Tags tags = Tags.of("tool", meta.name(), "category", meta.category(), "outcome", outcome);
            meterRegistry.timer(METRIC_NAME, tags).record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            log.warn("mcp tool metrics record failed (bypass), tool: {}", meta.name(), e);
        }
    }

    private Object[] bindArguments(Method method, Map<String, Object> params) {
        Parameter[] parameters = method.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            String paramName = parameter.getName();
            if (SYNTHETIC_PARAM_NAME.matcher(paramName).matches()) {
                throw new IllegalStateException(
                        "参数名未保留（需 -parameters 编译参数），无法绑定: " + method);
            }
            Object raw = params.get(paramName);
            if (raw == null) {
                boolean required = parameter.isAnnotationPresent(McpToolParam.class)
                        && parameter.getAnnotation(McpToolParam.class).required();
                if (required) {
                    throw new InvalidParamsException(paramName, null);
                }
                args[i] = null;
                continue;
            }
            try {
                args[i] = objectMapper.convertValue(raw, parameter.getType());
            } catch (IllegalArgumentException e) {
                throw new InvalidParamsException(paramName, e);
            }
        }
        return args;
    }

    private McpSchema.CallToolResult normalize(Object result) {
        if (result instanceof McpSchema.CallToolResult callToolResult) {
            return callToolResult;
        }
        return McpSchema.CallToolResult.builder()
                .addTextContent(result == null ? "" : String.valueOf(result))
                .build();
    }

    // ---- 异常语义：Controller 据此映射 JSON-RPC 错误码 ----

    /** 工具未注册（-32601 Method not found）。 */
    public static class UnknownToolException extends RuntimeException {
        public UnknownToolException(String toolName) {
            super("工具未注册: " + toolName);
        }
    }

    /** 参数缺失/绑定失败或工具内参数语义校验失败（-32602 Invalid params）。detail 为核心信息，由 Controller 统一加前缀。 */
    public static class InvalidParamsException extends RuntimeException {
        public InvalidParamsException(String detail, Throwable cause) {
            super(detail, cause);
        }
    }
}
