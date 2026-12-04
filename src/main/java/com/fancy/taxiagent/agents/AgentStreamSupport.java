/** 统一失败出口：AgentRun 保存终态，Controller 返回受控说明，避免异步悬挂与内部错误外泄。 */
package com.fancy.taxiagent.agents;

import com.fancy.taxiagent.agentbase.memory.ContextLimitException;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletionException;

@Slf4j
public final class AgentStreamSupport {
    private AgentStreamSupport() {}

    /** 结束运行并保存受控错误；严重 JVM 错误继续向上传播。 */
    public static void fail(AgentRun run, Throwable failure) {
        run.fail(failure);
        if (failure instanceof Error fatal) throw fatal;
    }

    /** 公共错误说明只采用预算与邮箱定义的文本，其他异常一律使用受控消息。 */
    public static String publicMessage(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        var stack = cause.getStackTrace();
        log.warn("智能体请求失败: type={}, at={}", cause.getClass().getSimpleName(),
                stack.length == 0 ? "unknown" : stack[0]);
        return cause instanceof ContextLimitException || cause instanceof MailboxException
                ? cause.getMessage() : "会话处理失败，请稍后重试。";
    }
}
