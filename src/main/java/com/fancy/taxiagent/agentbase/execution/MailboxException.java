/** 邮箱的可公开异常：只包含受控说明，不向事件接口透出 SQL、模型原文或所有者令牌。 */
package com.fancy.taxiagent.agentbase.execution;

public class MailboxException extends RuntimeException {
    public MailboxException(String message) { super(message); }
    public static MailboxException lost() { return new MailboxException("本次执行已停止，请查看请求状态后继续。"); }
}
