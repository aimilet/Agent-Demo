/** 每轮意图：区分专家能力与具体任务身份，供路由、任务历史和工具权限共同使用。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.MailboxException;
import java.util.Locale;

public enum ChatIntent {
    ORDER, WEATHER, DAILY, RULES, ORDER_QUERY, SUPPORT, OTHER, DANGER, COORDINATOR;

    /** 运行过程使用业务名称，界面不显示线程或编排实现细节。 */
    public String displayName() {
        return switch (this) {
            case ORDER -> "叫车";
            case WEATHER -> "天气";
            case DAILY -> "出行咨询";
            case RULES -> "乘车规则";
            case ORDER_QUERY -> "订单查询";
            case SUPPORT -> "客服";
            case COORDINATOR -> "本次请求";
            default -> "回复";
        };
    }

    /** 前端提示只接受明确枚举，不能把未知标签转换成可执行任务。 */
    public static ChatIntent parse(String value) {
        if (value == null || value.length() > 32) throw new MailboxException("意图标签非法。");
        try {
            ChatIntent parsed = valueOf(value.toUpperCase(Locale.ROOT));
            if (parsed == COORDINATOR) throw new IllegalArgumentException("内部协调任务不能作为用户意图");
            return parsed;
        }
        catch (IllegalArgumentException invalid) { throw new MailboxException("意图标签不被支持。"); }
    }
}
