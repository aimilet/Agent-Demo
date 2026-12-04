/** 任务操作：路由区分继续、修改、确认和查询，确认标签仍需目标报价与用户原话校验。 */
package com.fancy.taxiagent.agentbase.task;

public enum TaskAction { NEW, CONTINUE, UPDATE, CONFIRM, CANCEL, QUERY }
