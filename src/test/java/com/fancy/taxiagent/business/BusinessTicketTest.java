/** 客服业务回归：生产创建幂等、事务行锁、处理人和状态条件、缓存收尾与版本回滚。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.security.UserTokenContext;
import org.junit.jupiter.api.*;
import org.springframework.transaction.TransactionSystemException;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BusinessTicketTest {
    @AfterEach void clear() { UserTokenContext.clear(); }
    /** 同用户同键只创建一份，异参必须拒绝；不同用户的键互相隔离。 */
    @Test void stableCreationKeyReusesResultAndRejectsChangedContent() {
        BusinessFixture f = new BusinessFixture();
        String one = f.tickets.submitTicket(input("api_one", "1"));
        assertThat(f.tickets.submitTicket(input("api_one", "1"))).isEqualTo(one);
        var changed = input("api_one", "1"); changed.setContent("另一项问题");
        assertThatThrownBy(() -> f.tickets.submitTicket(changed)).isInstanceOf(BusinessException.class);
        assertThat(f.db.tickets).hasSize(1); assertThat(f.db.chats).hasSize(1);
        assertThat(f.tickets.submitTicket(input("api_one", "2"))).isNotEqualTo(one);
    }
    /** 两个实例风格的并发请求仍由权威创建行裁决，外部编号生成只调用一次。 */
    @Test void concurrentSameKeyCreatesOnce() throws Exception {
        BusinessFixture f = new BusinessFixture(); var workers = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
        try {
            var one = workers.submit(() -> { start.await(); return f.tickets.submitTicket(input("api_parallel", "1")); });
            var two = workers.submit(() -> { start.await(); return f.tickets.submitTicket(input("api_parallel", "1")); });
            start.countDown();
            assertThat(one.get(5, TimeUnit.SECONDS)).isEqualTo(two.get(5, TimeUnit.SECONDS));
            assertThat(f.db.tickets).hasSize(1); verify(f.values).increment(anyString());
        } finally { workers.shutdownNow(); }
    }
    /** 版本写入失败时工单、聊天和幂等身份共同回滚，不能留下无法发现的漏索引写入。 */
    @Test void versionFailureRollsBackTicketChatAndCreationKey() {
        BusinessFixture f = new BusinessFixture(); f.db.failSql = "UPDATE sys_ticket_pool_revision";
        assertThatThrownBy(() -> f.tickets.submitTicket(input("api_rollback", "1"))).isInstanceOf(RuntimeException.class);
        assertThat(f.db.tickets).isEmpty(); assertThat(f.db.chats).isEmpty(); assertThat(f.db.creations).isEmpty();
        assertThat(f.db.revisions.get(0)).isZero();
        assertThat(f.tickets.submitTicket(input("api_rollback", "1"))).isNotBlank(); assertThat(f.db.tickets).hasSize(1);
    }
    /** UNKNOWN 和提交后缓存失败都可使用同键核对，不能因为响应失败创建第二张工单。 */
    @Test void unknownCommitAndCacheFailureReuseCommittedResult() {
        BusinessFixture f = new BusinessFixture(); f.db.unknownNextCommit = true;
        assertThatThrownBy(() -> f.tickets.submitTicket(input("api_unknown", "1"))).isInstanceOf(TransactionSystemException.class);
        assertThat(f.tickets.submitTicket(input("api_unknown", "1"))).isNotBlank(); assertThat(f.db.tickets).hasSize(1);
        doThrow(new IllegalStateException("模拟缓存故障")).when(f.redis).delete(anyString());
        String id = f.tickets.submitTicket(input("api_cache", "1"));
        assertThat(f.tickets.submitTicket(input("api_cache", "1"))).isEqualTo(id); assertThat(f.db.tickets).hasSize(2);
    }
    /** 待分配的空处理人可以安全分配；旧客服请求在转交完成后必须拒绝。 */
    @Test void reassignHandlesNullOwnerAndOldStaffCannotResolve() {
        BusinessFixture f = new BusinessFixture(); f.ticket(1, 0, null); BusinessFixture.user(9, "ADMIN");
        assertThat(f.tickets.reassignTicket("T1", 7L)).isTrue();
        var old = action("T1", "7", TicketHandleReqDTO.ACTION_RESOLVE);
        assertThat(f.tickets.reassignTicket("T1", 8L)).isTrue();
        BusinessFixture.user(7, "SUPPORT");
        assertThatThrownBy(() -> f.tickets.processTicket(old)).isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(f.db.tickets.get(1L).getHandlerId()).isEqualTo(8L);
        assertThat(f.db.tickets.get(1L).getTicketStatus()).isEqualTo(1);
        assertThat(f.db.queries).anyMatch(sql -> sql.contains("FOR UPDATE"));
    }
    /** 状态和处理人参与实际 UPDATE；已完结工单不能被旧回复重新推进。 */
    @Test void conditionalStaffUpdateAndTerminalStateAreProtected() {
        BusinessFixture f = new BusinessFixture(); f.ticket(1, 1, 7L); BusinessFixture.user(7, "SUPPORT");
        assertThat(f.tickets.processTicket(action("T1", "7", TicketHandleReqDTO.ACTION_RESOLVE))).isTrue();
        assertThat(f.db.tickets.get(1L).getTicketStatus()).isEqualTo(2);
        assertThat(f.db.queries).anyMatch(sql -> sql.contains("handler_id") && sql.contains("ticket_status"));
        f.db.tickets.get(1L).setTicketStatus(3);
        int messages = f.db.chats.size();
        assertThatThrownBy(() -> f.tickets.processTicket(action("T1", "7", TicketHandleReqDTO.ACTION_REPLY))).isInstanceOf(BusinessException.class);
        assertThat(f.db.tickets.get(1L).getTicketStatus()).isEqualTo(3); assertThat(f.db.chats).hasSize(messages);
    }
    /** 外部文字、类型、稳定键及页长在写入或查询之前拒绝越界。 */
    @Test void inputAndPageLimitsAreAppliedBeforeStorage() {
        BusinessFixture f = new BusinessFixture(); var missing = input(null, "1");
        assertThatThrownBy(() -> f.tickets.submitTicket(missing)).isInstanceOf(IllegalArgumentException.class);
        var large = input("api_large", "1"); large.setContent("字".repeat(1537));
        assertThatThrownBy(() -> f.tickets.submitTicket(large)).isInstanceOf(IllegalArgumentException.class);
        TicketQueryReqDTO query = new TicketQueryReqDTO(); query.setSize(Long.MAX_VALUE);
        assertThatThrownBy(() -> f.tickets.getAdminTicketPage(query)).isInstanceOf(IllegalArgumentException.class);
        assertThat(f.db.tickets).isEmpty();
    }

    /** 读取缓存失败立即使用原数据库统计，数据库异常不能被重复回源掩盖。 */
    @Test void statisticsCacheReadFailureUsesDatabaseOnce() {
        BusinessFixture f = new BusinessFixture();
        when(f.values.get(anyString())).thenThrow(new IllegalStateException("模拟 Redis 读取失败"));
        when(f.db.ticketMapper.selectCount(any())).thenReturn(1L);
        assertThat(f.tickets.getTicketStatistics().getPendingAssignCount()).isEqualTo(1L);
        verify(f.db.ticketMapper, times(4)).selectCount(any());
    }

    private static TicketCreateReqDTO input(String key, String user) {
        return TicketCreateReqDTO.builder().creationKey(key).userId(user).userType(1).ticketType(1).priority(1).title("费用问题").content("请核对账单").build();
    }
    private static TicketHandleReqDTO action(String ticket, String actor, String type) {
        TicketHandleReqDTO req = new TicketHandleReqDTO(); req.setTicketId(ticket); req.setOperatorId(actor); req.setActionType(type); req.setContent("处理意见"); return req;
    }
}
