package com.jizuz.mcpserver.tools;

import org.springaicommunity.mcp.annotation.McpTool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 网关工具治理注解（spec: tool-governance-metadata）。
 *
 * <p>声明工具的治理元数据三要素：分类（{@link #category}）/ 契约版本（{@link #version}）/
 * 生命周期状态（{@link #state}）。工具名不在本注解声明——唯一权威来源为
 * {@link McpTool#name()}（未声明则取方法名），杜绝两处声明漂移。
 *
 * <p><b>刻意不元注解 {@code @McpTool}</b>（机制性防呆，勿"优化"）：
 * mcp-annotations 0.5.1 的工具属性读取链（{@code method.getAnnotation(McpTool.class)}）
 * 不解析元注解——若本注解元注解了 {@code @McpTool}，只标注 {@code @GatewayTool} 的方法
 * 会被标准端点收进 bean 名单却不生成 ToolSpecification，造成<b>标准端点静默丢工具</b>。
 * 因此本注解与 {@code @McpTool} 必须在工具方法上<b>成对直接标注</b>；
 * {@code GatewayToolDispatcher} 启动期对不成对标注 fail-fast（详见源设计文档 §1.2）。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface GatewayTool {

    /** 业务分类，取值须属于 {@link ToolCategories} 受控词表（health / weather / member / store）。 */
    String category();

    /** 契约版本号，纯数字（匹配 ^\d+$），默认 "1"；只增不减。 */
    String version() default "1";

    /** 生命周期状态，默认 STABLE。 */
    ToolState state() default ToolState.STABLE;

    /** 工具生命周期状态机（单向流转：BETA → STABLE → DEPRECATED → 物理删除，不可逆向）。 */
    enum ToolState {
        BETA,
        STABLE,
        DEPRECATED
    }
}
