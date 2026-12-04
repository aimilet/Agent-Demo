/** Lua 集成报文：生产预检与索引构造真实脚本参数，写入忽略目录供原生 Lua 离线执行回归。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.service.base.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BusinessLuaBridgeTest {
    /** 冷增量、完整发布和司机预占均从 Java 生产入口取得报文，避免手写参数掩盖接口错位。 */
    @Test @SuppressWarnings("unchecked")
    void productionPacketsAreAvailableForNativeLuaVerification() throws Exception {
        BusinessFixture f = new BusinessFixture();
        List<Map<String, Object>> packets = new ArrayList<>(); AtomicReference<String> stage = new AtomicReference<>("grab");
        when(f.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(call -> {
            RedisScript<?> script = call.getArgument(0); Object[] args = (Object[]) call.getRawArguments()[2];
            packets.add(Map.of("kind", stage.get(), "script", script.getScriptAsString(), "keys", List.copyOf(call.getArgument(1)),
                    "args", Arrays.stream(args).map(Object::toString).toList()));
            return 1L;
        });
        when(f.values.get(RedisKeyConstants.orderStatusKey("1001"))).thenReturn("10");
        when(f.values.get(RedisKeyConstants.driverActiveKey("7"))).thenReturn("__IDLE__");
        var grab = new OrderGrabService(f.redis, f.db.orderMapper, f.drivers);
        assertThat(grab.tryGrab("1001", "7")).isEqualTo(OrderGrabService.GrabResult.SUCCESS);
        for (int id = 1; id <= 301; id++) f.ticket(id, 0, null);
        stage.set("apply");
        var change = f.db.transactions.execute(status -> f.pool.prepare(null, f.db.tickets.get(301L)));
        f.pool.synchronize(change);

        stage.set("publish");
        var lock = (RedisLock) ReflectionTestUtils.getField(f.pool, "locks");
        when(lock.tryLock(anyString(), any(Duration.class))).thenReturn("build");
        ZSetOperations<String, String> sets = mock(ZSetOperations.class); when(f.redis.opsForZSet()).thenReturn(sets);
        Map<String, Map<String, Double>> staged = new LinkedHashMap<>();
        when(sets.add(anyString(), anySet())).thenAnswer(call -> {
            Set<ZSetOperations.TypedTuple<String>> tuples = call.getArgument(1);
            Map<String, Double> members = staged.computeIfAbsent(call.getArgument(0), key -> new LinkedHashMap<>());
            for (var tuple : tuples) members.put(tuple.getValue(), tuple.getScore());
            return (long) tuples.size();
        });
        f.pool.slice(0, 0, 10);
        assertThat(packets).extracting(packet -> packet.get("kind")).containsExactly("grab", "apply", "publish");
        Path output = Path.of("target", "business-lua-packets.json");
        Files.createDirectories(output.getParent());
        new ObjectMapper().writeValue(output.toFile(), Map.of("packets", packets, "staged", staged));
    }
}
