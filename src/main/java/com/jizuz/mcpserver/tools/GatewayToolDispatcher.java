package com.jizuz.mcpserver.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 网关直连端点分发器（spec: gateway-mcp-tools）。
 *
 * 启动时扫描给定工具 bean 集合中的 @McpTool 注解方法，建立「工具名 → (bean, Method)」
 * 注册表（name 属性优先于方法名）；invoke 按 method=工具名直接分发：
 * - Jackson 按参数名绑定 params（数值等跨类型自动转换）；
 * - @McpToolParam(required=false) 的参数缺失绑 null，必填缺失抛 InvalidParamsException；
 * - String 返回归一化为 CallToolResult（文本块），CallToolResult 原样透传；
 * - 异常分三类（未知工具 / 参数无效 / 工具内部异常），由 GatewayMcpController 映射 JSON-RPC 错误码。
 */
@Slf4j
public class GatewayToolDispatcher {

    /** 编译期未保留参数名时的兜底命名模式（-parameters 未开启则绑定必然失败，前置暴露） */
    private static final Pattern SYNTHETIC_PARAM_NAME = Pattern.compile("^arg\\d+$");

    private final Map<String, ToolEntry> registry = new LinkedHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private record ToolEntry(Object bean, Method method) {}

    public GatewayToolDispatcher(Collection<Object> toolBeans) {
        for (Object bean : toolBeans) {
            for (Method method : bean.getClass().getDeclaredMethods()) {
                McpTool annotation = method.getAnnotation(McpTool.class);
                if (annotation == null) {
                    continue;
                }
                String name = (annotation.name() == null || annotation.name().isEmpty())
                        ? method.getName() : annotation.name();
                // 工具 bean 可能为非 public 类（跨包反射调用会 IllegalAccessException），统一放开
                method.setAccessible(true);
                registry.put(name, new ToolEntry(bean, method));
            }
        }
    }

    /** 已注册工具名集合（网关直连端点诊断/日志用）。 */
    public Set<String> toolNames() {
        return Collections.unmodifiableSet(registry.keySet());
    }

    /**
     * 分发调用：method=工具名 → 绑定参数 → 反射调用 → 归一化返回。
     *
     * @throws UnknownToolException     工具未注册（JSON-RPC -32601）
     * @throws InvalidParamsException   必填参数缺失或类型绑定失败（JSON-RPC -32602）
     * @throws ToolInvocationException  工具方法内部异常（JSON-RPC -32603）
     */
    public McpSchema.CallToolResult invoke(String toolName, Map<String, Object> params) {
        log.info("GatewayToolDispatcher invoke, tool: {}, params: {}", toolName, params);
        ToolEntry entry = registry.get(toolName);
        if (entry == null) {
            throw new UnknownToolException(toolName);
        }
        Object[] args = bindArguments(entry.method(), params == null ? Map.of() : params);
        Object result;
        try {
            result = entry.method().invoke(entry.bean(), args);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new ToolInvocationException(toolName, cause);
        }
        return normalize(result);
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

    /** 必填参数缺失或绑定失败（-32602 Invalid params）。 */
    public static class InvalidParamsException extends RuntimeException {
        public InvalidParamsException(String paramName, Throwable cause) {
            super("参数无效: " + paramName, cause);
        }
    }

    /** 工具方法内部异常（-32603 Internal error）。 */
    public static class ToolInvocationException extends RuntimeException {
        public ToolInvocationException(String toolName, Throwable cause) {
            super("工具执行异常: " + toolName, cause);
        }
    }
}
