package com.jizuz.mcpserver.web;

/**
 * 请求级身份上下文。
 *
 * <p>工具方法由 {@code GatewayToolDispatcher} 反射调用，拿不到入参里的请求头；
 * 这里用请求线程上下文把身份带进工具内部，供 {@code RagEngineClient} 透传给 RAG 引擎。
 *
 * <p><b>请求结束必须清理</b>：线程池会复用线程，残留的身份会被下一个请求读到。
 */
public final class GatewayIdentityContext {

    private static final ThreadLocal<GatewayIdentity> CURRENT = new ThreadLocal<>();

    private GatewayIdentityContext() {
    }

    /**
     * 绑定当前请求的身份。
     */
    public static void set(GatewayIdentity identity) {
        CURRENT.set(identity);
    }

    /**
     * 读取当前请求的身份；无身份时返回 null。
     */
    public static GatewayIdentity current() {
        return CURRENT.get();
    }

    /**
     * 清理当前线程的绑定（请求结束时必须调用）。
     */
    public static void clear() {
        CURRENT.remove();
    }
}
