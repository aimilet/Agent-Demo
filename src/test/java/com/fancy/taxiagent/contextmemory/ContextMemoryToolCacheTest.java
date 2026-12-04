/** 工具去重和回查测试：覆盖规范化参数、写后失效、请求隔离，以及不会跳字的有界分页。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.tool.ToolRepPointerTool;
import com.fancy.taxiagent.constant.ToolContextKeyConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ContextMemoryToolCacheTest {
    /** 日常估算只读且可在本请求去重，保存订单报价仍必须每次执行。 */
    @Test
    void dailyEstimateReuseNeverReusesOrderQuoteWrites() {
        var cache = new ToolCallCache(ContextMemoryFixtures.properties(), new ObjectMapper(), Clock.systemUTC());
        var executions = new AtomicInteger();
        for (String name : java.util.List.of("estimatePrice", "estimateBufferTime")) {
            cache.execute(name, "{}", name, () -> "实际估算" + executions.incrementAndGet());
            assertThat(cache.execute(name, "{}", "repeat_" + name, () -> "重复" + executions.incrementAndGet()).reusedFrom()).isEqualTo(name);
        }
        cache.execute("getEstRouteAndPrice", "{}", "order_quote", () -> "订单报价" + executions.incrementAndGet());
        assertThat(cache.execute("getEstRouteAndPrice", "{}", "order_quote_again", () -> "订单报价" + executions.incrementAndGet()).reusedFrom()).isNull();
        assertThat(cache.execute("estimatePrice", "{}", "after_write", () -> "更新估算" + executions.incrementAndGet()).reusedFrom()).isNull();
        assertThat(executions.get()).isEqualTo(5);
    }

    /** 到达 TTL 边界或系统时钟回退时都重新执行，不无限延长旧结果。 */
    @Test
    void expiresAtTtlAndDoesNotReuseAfterClockRollback() {
        var properties = ContextMemoryFixtures.properties();
        var clock = mock(Clock.class);
        when(clock.millis()).thenReturn(1000L, 1000L + properties.getReadToolReuseSeconds() * 1000L, 0L);
        var cache = new ToolCallCache(properties, new ObjectMapper(), clock);
        var count = new AtomicInteger();
        cache.execute("geo", "{}", "one", () -> "结果" + count.incrementAndGet());
        assertThat(cache.execute("geo", "{}", "two", () -> "结果" + count.incrementAndGet()).reusedFrom()).isNull();
        assertThat(cache.execute("geo", "{}", "three", () -> "结果" + count.incrementAndGet()).reusedFrom()).isNull();
        assertThat(count.get()).isEqualTo(3);
    }

    /** 写操作始终执行，任何写操作都使先前的只读结果失效。 */
    @Test
    void reusesOnlyReadToolsInSameInvocationAndInvalidatesAfterWrite() {
        var properties = ContextMemoryFixtures.properties();
        var cache = new ToolCallCache(properties, new ObjectMapper(), Clock.systemUTC());
        var executions = new AtomicInteger();
        var result = cache.execute("geo", "{\"city\":\"北京\",\"address\":\"南门\"}", "first",
                () -> "真实结果" + executions.incrementAndGet());
        var duplicate = cache.execute("geo", "{\"address\":\"南门\",\"city\":\"北京\"}", "second",
                () -> "错误的重复执行" + executions.incrementAndGet());
        assertThat(result.reusedFrom()).isNull();
        assertThat(duplicate.reusedFrom()).isEqualTo("first");
        assertThat(executions.get()).isEqualTo(1);
        cache.execute("saveNewOrderParam", "{}", "write", () -> "写入" + executions.incrementAndGet());
        cache.execute("geo", "{\"city\":\"北京\",\"address\":\"南门\"}", "third",
                () -> "更新结果" + executions.incrementAndGet());
        cache.execute("getEstRouteAndPrice", "{}", "price1", () -> "算价" + executions.incrementAndGet());
        cache.execute("getEstRouteAndPrice", "{}", "price2", () -> "算价" + executions.incrementAndGet());
        assertThat(executions.get()).isEqualTo(5);
        var anotherRequest = new ToolCallCache(properties, new ObjectMapper(), Clock.systemUTC());
        assertThat(anotherRequest.execute("geo", "{\"city\":\"北京\",\"address\":\"南门\"}", "new",
                () -> "新的请求").reusedFrom()).isNull();
    }

    /** 每页包含真实返回的末尾偏移，中文和 emoji 连续读完不丢失。 */
    @Test
    void recallPagesStayInToolBudgetWithoutSkippingCharacters() {
        var properties = ContextMemoryFixtures.properties();
        properties.setToolResultMaxTokens(256);
        var budget = new ContextTokenBudget(properties);
        var memory = mock(ToolResponseMemory.class);
        String original = "南门坐标😀，备注：请走东侧入口。".repeat(100);
        when(memory.get("id", ContextMemoryFixtures.task("chat"))).thenReturn(original);
        var tool = new ToolRepPointerTool(memory, properties, budget);
        var run = mock(com.fancy.taxiagent.agentbase.execution.AgentRun.class);
        when(run.task()).thenReturn(ContextMemoryFixtures.task("chat"));
        var context = new ToolContext(com.fancy.taxiagent.agentbase.task.TaskToolContext.data(run, "1", "chat", null));
        int offset = 0;
        StringBuilder restored = new StringBuilder();
        while (offset < original.codePointCount(0, original.length())) {
            String page = tool.getToolResponse("id", offset, null, null, context);
            assertThat(budget.count(page)).isLessThanOrEqualTo(properties.getToolResultMaxTokens());
            int next = Integer.parseInt(page.lines().filter(line -> line.startsWith("nextOffset: "))
                    .findFirst().orElseThrow().substring(12));
            assertThat(next).isGreaterThan(offset);
            restored.append(page.split("\n", 6)[5]);
            offset = next;
        }
        assertThat(restored.toString()).isEqualTo(original);
        String keywordPage = tool.getToolResponse("id", 5, 50, "备注", context);
        assertThat(keywordPage.split("\n", 6)[5]).startsWith("备注");
        assertThatThrownBy(() -> tool.recall(new ObjectMapper().readTree(
                "{\"callId\":\"id\",\"offset\":\"10\"}"), context)).isInstanceOf(IllegalArgumentException.class);
    }
}
