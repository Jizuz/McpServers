package com.jizuz.mcpserver.client;

/**
 * RAG 引擎调用失败。
 *
 * <p>区分「引擎不可用」与「身份被拒」：前者可降级重试，后者必须明确拒绝
 * ——身份失败不得降级为放行（README §7.1）。
 */
public class RagEngineException extends RuntimeException {

    public RagEngineException(String message) {
        super(message);
    }

    public RagEngineException(String message, Throwable cause) {
        super(message, cause);
    }
}
