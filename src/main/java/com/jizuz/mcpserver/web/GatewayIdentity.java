package com.jizuz.mcpserver.web;

/**
 * 网关注入的最终用户身份。
 *
 * <p>只从<b>入站请求头</b>读取（网关注入并覆盖同名外部头，伪造无效），
 * <b>绝不作为 MCP 工具入参</b>——工具入参可被调用方任意指定，等于自证身份
 * （README §7.1.1）。
 *
 * @param userId 用户 ID（{@code X-User-Id}）
 * @param scopes 功能 scope（{@code X-User-Scopes}）
 */
public record GatewayIdentity(String userId, String scopes) {

    public boolean hasUserId() {
        return userId != null && !userId.isBlank();
    }
}
