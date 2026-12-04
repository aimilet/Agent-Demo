/** 上下文预算异常：在模型调用前明确终止无法保真压缩的请求。 */
package com.fancy.taxiagent.agentbase.memory;

public class ContextLimitException extends RuntimeException {
    public ContextLimitException(String message) {
        super(message);
    }
}
