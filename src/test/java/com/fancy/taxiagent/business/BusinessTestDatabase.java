/** 业务回归存储夹具：保留生产 SQL、MyBatis 条件和 Spring 事务生命周期，替换数据库连接，不代表真实 MySQL。 */
package com.fancy.taxiagent.business;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.domain.entity.*;
import com.fancy.taxiagent.mapper.*;
import com.fancy.taxiagent.service.base.*;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.jdbc.core.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class BusinessTestDatabase {
    final DataSource source = mock(DataSource.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final Manager manager = new Manager();
    final TransactionTemplate transactions = new TransactionTemplate(manager);
    final Map<Long, RideOrder> orders = new LinkedHashMap<>();
    final Map<Long, Long> drivers = new LinkedHashMap<>();
    final Map<Long, Map<String, Object>> due = new LinkedHashMap<>();
    final Map<String, Map<String, Object>> creations = new LinkedHashMap<>();
    final Map<Integer, Long> revisions = new LinkedHashMap<>();
    final Map<Long, Ticket> tickets = new LinkedHashMap<>();
    final List<TicketChat> chats = new ArrayList<>();
    final List<String> queries = new ArrayList<>();
    final RideOrderMapper orderMapper = mock(RideOrderMapper.class);
    final TicketMapper ticketMapper = mock(TicketMapper.class);
    final TicketChatMapper chatMapper = mock(TicketChatMapper.class);
    String failSql;
    boolean unknownNextCommit;
    long ticketSequence;

    @SuppressWarnings("unchecked")
    BusinessTestDatabase() {
        for (int state = 0; state <= 4; state++) revisions.put(state, 0L);
        for (Class<?> entity : List.of(RideOrder.class, Ticket.class)) {
            var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "business-test");
            assistant.setCurrentNamespace("business." + entity.getSimpleName());
            TableInfoHelper.initTableInfo(assistant, entity);
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(call -> maps(call.getArgument(0), (Object[]) call.getRawArguments()[1]));
        when(jdbc.queryForList(anyString())).thenAnswer(call -> maps(call.getArgument(0), new Object[0]));
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenAnswer(call ->
                revisions.get(((Number) ((Object[]) call.getRawArguments()[2])[0]).intValue()));
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(call -> {
            List<Map<String, Object>> values = maps(call.getArgument(0), (Object[]) call.getRawArguments()[2]);
            RowMapper<?> mapper = call.getArgument(1);
            List<Object> result = new ArrayList<>();
            for (var row : values) result.add(mapper.mapRow(resultSet(row), result.size()));
            return result;
        });
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> update(call.getArgument(0), (Object[]) call.getRawArguments()[1]));
        when(orderMapper.selectOne(any())).thenAnswer(call -> orders.values().stream().filter(value -> matches(value, call.getArgument(0)))
                .findFirst().map(value -> copy(value, RideOrder::new)).orElse(null));
        when(orderMapper.update(isNull(), any())).thenAnswer(call -> mutate(orders.values(), call.getArgument(1)));
        when(ticketMapper.selectOne(any())).thenAnswer(call -> tickets.values().stream().filter(value -> matches(value, call.getArgument(0)))
                .findFirst().map(value -> copy(value, Ticket::new)).orElse(null));
        when(ticketMapper.selectList(any())).thenAnswer(call -> tickets.values().stream().filter(value -> matches(value, call.getArgument(0)))
                .sorted(Comparator.comparingLong(Ticket::getId)).limit(256).map(value -> copy(value, Ticket::new)).toList());
        when(ticketMapper.selectBatchIds(anyCollection())).thenAnswer(call -> ((Collection<?>) call.getArgument(0)).stream()
                .map(id -> tickets.get(((Number) id).longValue())).filter(Objects::nonNull).map(value -> copy(value, Ticket::new)).toList());
        when(ticketMapper.insert(any(Ticket.class))).thenAnswer(call -> {
            Ticket value = call.getArgument(0); value.setId(++ticketSequence);
            if (tickets.values().stream().anyMatch(saved -> saved.getTicketId().equals(value.getTicketId()))) throw new org.springframework.dao.DuplicateKeyException("重复工单");
            tickets.put(value.getId(), copy(value, Ticket::new)); return 1;
        });
        when(ticketMapper.update(isNull(), any())).thenAnswer(call -> mutate(tickets.values(), call.getArgument(1)));
        when(chatMapper.insert(any(TicketChat.class))).thenAnswer(call -> { chats.add(call.getArgument(0)); return 1; });
    }

    DriverOrderStore driverStore() { return wire(new DriverOrderStore(source, manager)); }
    OrderDelayQueue queue() { return wire(new OrderDelayQueue(source, manager, new RideOrderTimeoutProperties())); }
    TicketCreationStore creationStore() { return wire(new TicketCreationStore(source, manager)); }
    TicketPoolRevisionStore revisionStore() { return wire(new TicketPoolRevisionStore(source)); }
    private <T> T wire(T service) { ReflectionTestUtils.setField(service, "jdbc", jdbc); return service; }

    /** 只解释本次生产存储的固定查询，新增未知语句立即报错。 */
    private synchronized List<Map<String, Object>> maps(String sql, Object[] args) {
        queries.add(sql);
        if (sql.endsWith("LIMIT 0")) return List.of();
        if (sql.contains("FROM sys_driver_order_slot")) {
            long driver = ((Number) args[0]).longValue();
            if (!drivers.containsKey(driver)) return List.of();
            Map<String, Object> row = new HashMap<>(); row.put("1", drivers.get(driver)); return List.of(row);
        }
        if (sql.contains("FROM sys_ride_order WHERE")) {
            long id = ((Number) args[0]).longValue();
            RideOrder order = orders.get(id);
            return order == null || order.getIsDeleted() != 0 ? List.of() : List.of(Map.of("1", id));
        }
        if (sql.contains("FROM sys_ride_order_timeout WHERE order_id=?")) {
            var row = due.get(((Number) args[0]).longValue());
            if (row == null) return List.of();
            Map<String, Object> result = new HashMap<>(row); result.put("live", ((Number) row.getOrDefault("lease", 0L)).longValue() > System.currentTimeMillis()); return List.of(result);
        }
        if (sql.contains("FROM sys_ride_order_timeout")) return due.values().stream()
                .filter(row -> ((Number) row.get("deadline_ms")).longValue() <= System.currentTimeMillis())
                .filter(row -> ((Number) row.getOrDefault("lease", 0L)).longValue() <= System.currentTimeMillis())
                .sorted(Comparator.comparingLong(row -> ((Number) row.get("order_id")).longValue()))
                .limit(((Number) args[0]).intValue()).map(HashMap::new).map(row -> (Map<String, Object>) row).toList();
        if (sql.contains("FROM sys_ticket_creation WHERE")) {
            var row = creations.get(args[0] + "/" + args[1]); return row == null ? List.of() : List.of(new HashMap<>(row));
        }
        throw new AssertionError("未覆盖的业务查询：" + sql);
    }

    private synchronized int update(String sql, Object[] a) {
        if (failSql != null && sql.startsWith(failSql)) { failSql = null; throw new org.springframework.dao.TransientDataAccessResourceException("模拟存储失败"); }
        if (sql.startsWith("INSERT IGNORE INTO sys_driver_order_slot")) { drivers.putIfAbsent(((Number) a[0]).longValue(), null); return 1; }
        if (sql.startsWith("UPDATE sys_driver_order_slot SET order_id=?")) {
            long driver = ((Number) a[1]).longValue(); if (drivers.get(driver) != null) return 0;
            drivers.put(driver, ((Number) a[0]).longValue()); return 1;
        }
        if (sql.startsWith("UPDATE sys_driver_order_slot SET order_id=NULL")) {
            long driver = ((Number) a[0]).longValue(); if (!Objects.equals(drivers.get(driver), ((Number) a[1]).longValue())) return 0;
            drivers.put(driver, null); return 1;
        }
        if (sql.startsWith("INSERT INTO sys_ride_order_timeout")) {
            long id = ((Number) a[0]).longValue(); var previous = due.get(id);
            Map<String, Object> row = new HashMap<>(); row.put("order_id", id); row.put("deadline_ms", a[1]);
            row.put("generation", previous == null ? 1L : ((Number) previous.get("generation")).longValue() + 1);
            row.put("owner_key", null); row.put("lease", 0L); row.put("attempts", 0L); due.put(id, row); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_timeout SET generation=")) {
            var row = due.get(((Number) a[3]).longValue()); row.put("generation", a[0]); row.put("owner_key", a[1]);
            row.put("lease", System.currentTimeMillis() + ((Number) a[2]).longValue() * 1000); return 1;
        }
        if (sql.startsWith("DELETE FROM sys_ride_order_timeout")) {
            long id = ((Number) a[0]).longValue(); var row = due.get(id);
            if (row == null || a.length > 1 && (!owned(row, a[1], a[2]) || ((Number) row.get("lease")).longValue() <= System.currentTimeMillis())) return 0;
            due.remove(id); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_timeout SET deadline_ms=")) {
            var row = due.get(((Number) a[2]).longValue()); if (row == null || !owned(row, a[3], a[4])) return 0;
            row.put("deadline_ms", System.currentTimeMillis() + ((Number) a[0]).longValue()); row.put("lease", 0L); row.put("owner_key", null); return 1;
        }
        if (sql.startsWith("INSERT IGNORE INTO sys_ticket_creation")) {
            String key = a[0] + "/" + a[1]; if (creations.containsKey(key)) return 0;
            Map<String, Object> row = new HashMap<>(); row.put("request_hash", a[2]); row.put("ticket_id", null); creations.put(key, row); return 1;
        }
        if (sql.startsWith("UPDATE sys_ticket_creation SET ticket_id=")) { creations.get(a[1] + "/" + a[2]).put("ticket_id", a[0]); return 1; }
        if (sql.startsWith("UPDATE sys_ticket_pool_revision SET revision=")) { revisions.put(((Number) a[1]).intValue(), ((Number) a[0]).longValue()); return 1; }
        throw new AssertionError("未覆盖的业务写入：" + sql);
    }
    private boolean owned(Map<String, Object> row, Object generation, Object owner) {
        return ((Number) row.get("generation")).longValue() == ((Number) generation).longValue() && Objects.equals(row.get("owner_key"), owner);
    }
    private ResultSet resultSet(Map<String, Object> row) throws SQLException {
        ResultSet result = mock(ResultSet.class);
        when(result.getString(anyInt())).thenAnswer(call -> row.get(Integer.toString(call.getArgument(0))) == null ? null : row.get(Integer.toString(call.getArgument(0))).toString());
        when(result.getLong(anyInt())).thenAnswer(call -> ((Number) row.get(Integer.toString(call.getArgument(0)))).longValue());
        return result;
    }

    /** 夹具解析实际 Wrapper 的绑定条件，只支持这些测试涉及的相等、范围和空值判断。 */
    private boolean matches(Object bean, Wrapper<?> wrapper) {
        String sql = wrapper.getSqlSegment(); queries.add(sql);
        Map<String, Object> args = ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
        Matcher comparisons = Pattern.compile("([a-z_]+)\\s*(=|>=|>|<|<=|<>)\\s*#\\{ew\\.paramNameValuePairs\\.(MPGENVAL[0-9]+)\\}").matcher(sql);
        while (comparisons.find()) {
            Object actual = property(bean, comparisons.group(1)), expected = args.get(comparisons.group(3));
            int compare = compare(actual, expected);
            if (!(switch (comparisons.group(2)) { case "=" -> compare == 0; case ">" -> compare > 0; case ">=" -> compare >= 0; case "<" -> compare < 0; case "<=" -> compare <= 0; default -> compare != 0; })) return false;
        }
        Matcher nulls = Pattern.compile("([a-z_]+)\\s+IS\\s+(NOT\\s+)?NULL").matcher(sql);
        while (nulls.find()) if ((property(bean, nulls.group(1)) == null) == (nulls.group(2) != null)) return false;
        return true;
    }
    private int mutate(Collection<?> beans, LambdaUpdateWrapper<?> update) {
        String assignments = update.getSqlSet(); update.getSqlSegment();
        Map<String, Object> args = update.getParamNameValuePairs(); int rows = 0;
        for (Object bean : beans) if (matches(bean, update)) {
            Matcher changes = Pattern.compile("([a-z_]+)=#\\{ew\\.paramNameValuePairs\\.(MPGENVAL[0-9]+)\\}").matcher(assignments);
            while (changes.find()) new BeanWrapperImpl(bean).setPropertyValue(camel(changes.group(1)), args.get(changes.group(2)));
            rows++;
        }
        return rows;
    }
    private Object property(Object bean, String column) { return new BeanWrapperImpl(bean).getPropertyValue(camel(column)); }
    private String camel(String value) { Matcher m = Pattern.compile("_([a-z])").matcher(value); return m.replaceAll(result -> result.group(1).toUpperCase(Locale.ROOT)); }
    private int compare(Object a, Object b) {
        if (Objects.equals(a, b)) return 0;
        if (a == null || b == null) return -1;
        if (a instanceof Number || b instanceof Number) return new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()));
        return a.toString().compareTo(b.toString());
    }
    private static <T> T copy(T value, Supplier<T> factory) { T result = factory.get(); BeanUtils.copyProperties(value, result); return result; }
    private static <K> Map<K, Map<String, Object>> rowsCopy(Map<K, Map<String, Object>> values) {
        Map<K, Map<String, Object>> result = new LinkedHashMap<>(); values.forEach((key, row) -> result.put(key, new HashMap<>(row))); return result;
    }

    /** 真实事务回调触发提交与回滚；替身只使用本地锁，数据库行锁另外由可选 MySQL 测试验证。 */
    final class Manager extends AbstractPlatformTransactionManager {
        private final ReentrantLock lock = new ReentrantLock();
        private final ThreadLocal<Tx> active = new ThreadLocal<>();
        private final class Tx implements SmartTransactionObject {
            Map<Long, RideOrder> oldOrders; Map<Long, Long> oldDrivers; Map<Long, Map<String, Object>> oldDue;
            Map<String, Map<String, Object>> oldCreations; Map<Integer, Long> oldRevisions; Map<Long, Ticket> oldTickets; List<TicketChat> oldChats;
            boolean rollback;
            @Override public boolean isRollbackOnly() { return rollback; }
            @Override public void flush() { /* 测试资源即时更新，不需要额外刷新。 */ }
        }
        @Override protected Object doGetTransaction() { return active.get() == null ? new Tx() : active.get(); }
        @Override protected boolean isExistingTransaction(Object tx) { return active.get() == tx; }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
            lock.lock(); Tx tx = (Tx) transaction;
            tx.oldOrders = new LinkedHashMap<>(); orders.forEach((id, value) -> tx.oldOrders.put(id, copy(value, RideOrder::new)));
            tx.oldDrivers = new LinkedHashMap<>(drivers); tx.oldDue = rowsCopy(due); tx.oldCreations = rowsCopy(creations);
            tx.oldRevisions = new LinkedHashMap<>(revisions); tx.oldTickets = new LinkedHashMap<>(); tickets.forEach((id, value) -> tx.oldTickets.put(id, copy(value, Ticket::new)));
            tx.oldChats = new ArrayList<>(chats); active.set(tx);
        }
        @Override protected void doCommit(DefaultTransactionStatus status) {
            if (unknownNextCommit) { unknownNextCommit = false; throw new TransactionSystemException("模拟提交结果未知"); }
        }
        @Override protected void doRollback(DefaultTransactionStatus status) {
            Tx tx = (Tx) status.getTransaction(); orders.clear(); orders.putAll(tx.oldOrders); drivers.clear(); drivers.putAll(tx.oldDrivers);
            due.clear(); due.putAll(tx.oldDue); creations.clear(); creations.putAll(tx.oldCreations); revisions.clear(); revisions.putAll(tx.oldRevisions);
            tickets.clear(); tickets.putAll(tx.oldTickets); chats.clear(); chats.addAll(tx.oldChats);
        }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollback = true; }
        @Override protected void doCleanupAfterCompletion(Object transaction) { active.remove(); lock.unlock(); }
    }
}
