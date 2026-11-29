package com.jizuz.mcpserver.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 采集网关注入的最终用户身份到请求级上下文。
 *
 * <p>身份头由 DubheHub 网关注入并覆盖同名外部头；本服务只负责把它带到
 * RAG 引擎调用处，<b>不解析 scope 含义</b>（数据可见范围由 RAG 引擎按 §7.1 权限模型计算）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class GatewayIdentityFilter extends OncePerRequestFilter {

    /** 网关注入的用户身份头。 */
    public static final String HEADER_USER_ID = "X-User-Id";

    /** 网关注入的功能 scope 头。 */
    public static final String HEADER_USER_SCOPES = "X-User-Scopes";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String userId = request.getHeader(HEADER_USER_ID);
        String scopes = request.getHeader(HEADER_USER_SCOPES);
        GatewayIdentityContext.set(new GatewayIdentity(userId, scopes));
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 线程会被池化复用，必须清理，否则身份会串到下一个请求
            GatewayIdentityContext.clear();
        }
    }
}
