/** 底层下单幂等回归：保留真实业务服务、幂等存储和 Spring 事务，JDBC/路线/Redis 使用明确的外部替身。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.agentbase.amap.service.*;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.OrderTool;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.controller.RideOrderController;
import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.domain.vo.EstRouteVO;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.security.*;
import com.fancy.taxiagent.service.DriverLocationService;
import com.fancy.taxiagent.service.base.*;
import com.fancy.taxiagent.service.impl.RideOrderServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderCreationTest {
    /** 幂等复用覆盖真实准备/创建路径，重试不再规划路线、写轨迹或分配另一笔订单。 */
    @Test
    void sameKeyAndInputReuseOrderWithoutExternalPreparation() {
        Fixture f = new Fixture();
        String first = f.service.createOrder(input("api_same"));
        String retry = f.service.createOrder(input("api_same"));
        assertThat(retry).isEqualTo(first);
        assertThat(f.database.orders).hasSize(1);
        assertThat(f.database.outbox).hasSize(1);
        verify(f.route).getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble());
        verify(f.traces).addOrder(anyString(), any());
        CreateOrderDTO changed = input("api_same"); changed.setEndAddress("机场");
        assertThatThrownBy(() -> f.service.createOrder(changed)).isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(409));
        assertThat(f.database.orders).hasSize(1);
    }

    /** 两实例同时使用同一个键时只能一个准备并提交，另一个明确得到处理中，随后复用原结果。 */
    @Test
    void twoInstancesCannotCreateTwoOrdersForOneKey() throws Exception {
        Fixture f = new Fixture();
        OrderCreationStore second = f.database.creationStore();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<PreparedOrderCreation>> futures = new ArrayList<>();
            for (OrderCreationStore store : List.of(f.store, second)) futures.add(workers.submit(() -> {
                start.await();
                try { return store.claim("1", "api_concurrent", "same_hash"); }
                catch (BusinessException inProgress) { assertThat(inProgress.getCode()).isEqualTo(409); return null; }
            }));
            start.countDown();
            List<PreparedOrderCreation> claims = new ArrayList<>();
            for (Future<PreparedOrderCreation> future : futures) {
                PreparedOrderCreation claim = future.get(5, TimeUnit.SECONDS);
                if (claim != null) claims.add(claim);
            }
            assertThat(claims).hasSize(1);
            String id = f.store.commit(claims.getFirst().prepared(order(1001)));
            assertThat(second.commit(second.claim("1", "api_concurrent", "same_hash"))).isEqualTo(id);
            assertThat(f.database.orders).hasSize(1);
            assertThat(f.database.outbox).hasSize(1);
        } finally { workers.shutdownNow(); }
    }

    /** 过期准备由新 owner 接续，旧准备既不能提交也不能释放新租约。 */
    @Test
    void expiredPreparationFencesOldOwner() {
        Fixture f = new Fixture();
        PreparedOrderCreation old = f.store.claim("1", "api_lease", "hash");
        f.database.creations.get("1/api_lease").put("lease", 0L);
        PreparedOrderCreation current = f.store.claim("1", "api_lease", "hash");
        assertThat(current.owner()).isNotEqualTo(old.owner());
        f.store.preparationFailed(old);
        assertThatThrownBy(() -> f.store.commit(old.prepared(order(1001)))).isInstanceOf(BusinessException.class);
        assertThat(f.store.commit(current.prepared(order(1002)))).isEqualTo("1002");
        assertThat(f.database.orders).containsOnlyKeys(1002L);
    }

    /** 外部准备明确失败只释放本次租约，键与参数指纹不删除，修复后相同输入可重试。 */
    @Test
    void preparationFailureKeepsFingerprintAndAllowsSameInputRetry() {
        Fixture f = new Fixture();
        when(f.route.getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenThrow(new IllegalStateException("模拟路线不可用"));
        assertThatThrownBy(() -> f.service.createOrder(input("api_retry"))).isInstanceOf(IllegalStateException.class);
        assertThat(f.database.orders).isEmpty();
        assertThat(f.database.creations.get("1/api_retry").get("owner_key")).isNull();
        CreateOrderDTO changed = input("api_retry"); changed.setEndLat(new BigDecimal("40"));
        assertThatThrownBy(() -> f.service.createOrder(changed)).isInstanceOf(BusinessException.class);
        doReturn(route()).when(f.route).getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble());
        assertThat(f.service.createOrder(input("api_retry"))).matches("[0-9]+");
        assertThat(f.database.orders).hasSize(1);
    }

    /** 最终提交结果未知时不释放或重建幂等身份，重新读取已提交的订单。 */
    @Test
    void unknownCommitCanBeReconciledByStableKey() {
        Fixture f = new Fixture();
        PreparedOrderCreation prepared = f.service.prepareOrderCreation(input("api_unknown"));
        f.database.manager.failNextCommit = true;
        assertThatThrownBy(() -> f.service.commitOrderCreation(prepared)).isInstanceOf(TransactionSystemException.class);
        assertThat(f.database.orders).hasSize(1);
        String original = f.database.orders.keySet().iterator().next().toString();
        assertThat(f.service.createOrder(input("api_unknown"))).isEqualTo(original);
        verify(f.database.rideOrders).insert(any(RideOrder.class));
    }

    /** Agent 任务引用与业务订单、幂等引用、outbox 必须在同一事务中提交；任务写入失败时全部回滚。 */
    @Test
    void taskResultFailureRollsBackOrderKeyResultAndOutboxTogether() {
        Fixture f = new Fixture();
        ToolContext context = f.confirmedTask();
        f.tool.markOrderReadyForCreate(context);
        doThrow(new DataAccessResourceFailureException("模拟任务写入失败")).when(f.database.jdbc)
                .update(startsWith("UPDATE sys_chat_task SET state_json="), any(Object[].class));
        assertThatThrownBy(() -> f.tool.createOrder(context)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(f.database.orders).isEmpty();
        assertThat(f.database.outbox).isEmpty();
        String key = "1/task_" + ((AgentRun) context.getContext().get(com.fancy.taxiagent.constant.ToolContextKeyConstants.AGENT_RUN)).task().taskId();
        assertThat(f.database.creations.get(key).get("order_id")).isNull();
        assertThat(f.database.tasks.get("1", "chat", f.task.taskId()).orderId()).isNull();
    }

    /** 正常 Agent 创建保存同一个稳定订单引用；再次工具调用在业务层复用任务事实。 */
    @Test
    void agentTaskAndOrderCommitOneReferenceAndDoNotRepeatCreation() {
        Fixture f = new Fixture(); ToolContext context = f.confirmedTask();
        f.tool.markOrderReadyForCreate(context);
        String created = f.tool.createOrder(context);
        String repeated = f.tool.createOrder(context);
        String id = f.database.tasks.get("1", "chat", f.task.taskId()).orderId();
        assertThat(created).contains(id); assertThat(repeated).contains(id);
        assertThat(f.database.creations.get("1/task_" + f.task.taskId()).get("order_id").toString()).isEqualTo(id);
        assertThat(f.database.orders).hasSize(1); assertThat(f.database.outbox).hasSize(1);
        verify(f.database.rideOrders).insert(any(RideOrder.class));
    }

    /** 两编号实例使用不同区间；禁止在可回滚业务事务内分配本地编号段。 */
    @Test
    void separateAllocatorsNeverOverlapAndRejectTransactionalPreparation() {
        Fixture f = new Fixture(); OrderIdAllocator second = f.database.allocator();
        Set<Long> ids = new HashSet<>();
        for (int index = 0; index < 1100; index++) {
            assertThat(ids.add(f.allocator.nextId())).isTrue();
            assertThat(ids.add(second.nextId())).isTrue();
        }
        assertThatThrownBy(() -> f.database.transactions.execute(status -> f.allocator.nextId())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> f.database.transactions.execute(status -> f.service.prepareOrderCreation(input("api_nested"))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(f.database.creations).isEmpty();
    }

    /** 规范数字和地址使等价输入复用指纹，所有下单入口都拒绝越界和无限数值表示。 */
    @Test
    void canonicalFingerprintAndExternalInputValidation() {
        ObjectMapper json = new ObjectMapper(); CreateOrderDTO first = input("api_input"), same = input("api_input");
        same.setStartLat(new BigDecimal("39.9000")); same.setStartAddress(" 南门 ");
        assertThat(OrderCreationInput.fingerprint(same, json)).isEqualTo(OrderCreationInput.fingerprint(first, json));
        same.setEndAddress("机场");
        assertThat(OrderCreationInput.fingerprint(same, json)).isNotEqualTo(OrderCreationInput.fingerprint(first, json));
        for (String user : List.of("0", "-1", "9223372036854775808", "1 OR 1=1")) {
            CreateOrderDTO bad = input("api_input"); bad.setUserId(user);
            assertThatThrownBy(() -> OrderCreationInput.validate(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        for (BigDecimal coordinate : List.of(new BigDecimal("91"), new BigDecimal("0.0000000000001"), new BigDecimal("1E100"))) {
            CreateOrderDTO bad = input("api_input"); bad.setStartLat(coordinate);
            assertThatThrownBy(() -> OrderCreationInput.validate(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        CreateOrderDTO bad = input("api_input"); bad.setVehicleType(null);
        assertThatThrownBy(() -> OrderCreationInput.validate(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    /** HTTP 身份、内部键和计价均由服务器确定，客户端请求体不能覆盖幂等命名空间。 */
    @Test
    void httpHeaderNamespacingAndServerIdentityCannotBeSpoofed() throws Exception {
        Fixture f = new Fixture(); RideOrderController controller = new RideOrderController(f.service, mock(DriverLocationService.class));
        UserTokenContext.set(UserToken.builder().userId(1L).role("USER").build());
        try {
            CreateOrderDTO request = input("task_spoofed"); request.setUserId("2"); request.setEstPrice(BigDecimal.ONE);
            request.setMongoTraceId("client_trace"); request.setRadio(BigDecimal.ONE); request.setEstDistance(BigDecimal.ONE);
            String id = controller.create(request, "opaque_key").getData().toString();
            assertThat(f.database.orders.get(Long.parseLong(id)).getUserId()).isEqualTo(1L);
            assertThat(f.database.orders.get(Long.parseLong(id)).getEstPrice()).isNotEqualByComparingTo(BigDecimal.ONE);
            assertThat(f.database.creations).containsOnlyKeys("1/api_opaque_key");
            assertThat(controller.create(input("task_fake"), "opaque_key").getData()).isEqualTo(id);
            for (String key : List.of("", "bad key", "a".repeat(65)))
                assertThatThrownBy(() -> controller.create(input("api_ignored"), key)).isInstanceOf(IllegalArgumentException.class);
            CreateOrderDTO body = new ObjectMapper().readValue("{\"creationKey\":\"task_spoofed\"}", CreateOrderDTO.class);
            assertThat(body.getCreationKey()).isNull();
        } finally { UserTokenContext.clear(); }
    }

    /** 发布租约失败保留持久化待办，接管后截止时间不延期，旧 owner 不能确认新发布。 */
    @Test
    void publicationLeaseRecoveryPreservesDeadlineAndOwnerFence() {
        Fixture f = new Fixture(); long id = Long.parseLong(f.service.createOrder(input("api_publish")));
        var old = f.store.claimPublication().orElseThrow();
        assertThat(f.store.claimPublication()).isEmpty();
        f.database.outbox.get(id).put("lease", 0L);
        var current = f.store.claimPublication().orElseThrow();
        assertThat(current.acceptDeadlineMs()).isEqualTo(old.acceptDeadlineMs());
        f.store.published(old);
        assertThat(f.database.outbox.get(id).get("delivered")).isEqualTo(false);
        f.store.published(current);
        assertThat(f.database.outbox.get(id).get("delivered")).isEqualTo(true);
    }

    private static CreateOrderDTO input(String key) {
        return CreateOrderDTO.builder().creationKey(key).userId("1").vehicleType(1).isReservation(0).isExpedited(0)
                .startAddress("南门").startLat(new BigDecimal("39.9")).startLng(new BigDecimal("116.4"))
                .endAddress("北京南站").endLat(new BigDecimal("39.865")).endLng(new BigDecimal("116.378")).build();
    }
    private static EstRouteVO route() { EstRouteVO route = new EstRouteVO(); route.setEstKm("5"); route.setEstTime("600"); return route; }
    private static RideOrder order(long id) {
        return RideOrder.builder().orderId(id).userId(1L).createTime(LocalDateTime.now()).orderStatus(10).isDeleted(0)
                .startLng(new BigDecimal("116.4")).startLat(new BigDecimal("39.9")).build();
    }

    /** 只替换外部集成，准备阶段明确检查不持有 Spring 事务。 */
    private static final class Fixture {
        final ChatTaskTestDatabase database = new ChatTaskTestDatabase();
        final OrderCreationStore store = database.creationStore();
        final OrderIdAllocator allocator = database.allocator();
        final AmapRouteService route = mock(AmapRouteService.class);
        final OrderRouteService traces = mock(OrderRouteService.class);
        final RideOrderServiceImpl service = new RideOrderServiceImpl(database.rideOrders, route, traces,
                mock(AmapGeoRegeoService.class), mock(OrderGrabService.class), mock(OrderDelayQueue.class), mock(OrderGeoPool.class),
                mock(DriverGeoIndex.class), new RideOrderTimeoutProperties(), mock(RedissonClient.class), store, allocator, new ObjectMapper(),
                mock(com.fancy.taxiagent.service.base.DriverOrderStore.class));
        final OrderTool tool = new OrderTool();
        TaskContext task;
        Fixture() {
            when(route.getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); return route();
            });
            ReflectionTestUtils.setField(tool, "tasks", database.tasks);
            ReflectionTestUtils.setField(tool, "rideOrderService", service);
        }
        @SuppressWarnings("unchecked")
        ToolContext confirmedTask() {
            TaskContext draft = database.quote("1", "chat", "quote");
            ChatTask before = database.tasks.get("1", "chat", draft.taskId());
            Map<String, String> fields = new LinkedHashMap<>(before.state());
            fields.put("PRICE_RADIO", "1.00"); fields.put("MONGO_TRACE_ID", "confirmed_trace");
            database.tasks.commitOrder(draft, before, fields, null);
            database.tasks.publishConfirmation(draft, "quote", "notify");
            task = database.tasks.bind("1", "chat", "accept", ChatIntent.ORDER, TaskAction.CONFIRM, draft.taskId(), null, "quote");
            database.tasks.acceptFeedback(task, "确认");
            AgentRun run = mock(AgentRun.class); when(run.task()).thenReturn(task);
            when(run.guarded(any(Supplier.class))).thenAnswer(invocation -> database.transactions.execute(status -> invocation.<Supplier<?>>getArgument(0).get()));
            return new ToolContext(TaskToolContext.data(run, "1", "chat", null));
        }
    }
}
