/** 工单池完整索引：SQL 版本验证全量与连续增量，临时 ZSet 原子发布，缓存缺失或漏同步返回数据库查询。 */
package com.fancy.taxiagent.service.base;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.entity.Ticket;
import com.fancy.taxiagent.domain.enums.TicketStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.time.*;
import java.util.*;

@Component
@Slf4j
public class TicketPoolIndex {
    private static final double PRIORITY_WEIGHT = 1e13;
    private static final Duration INDEX_TTL = Duration.ofHours(2);
    private static final int BUILD_PAGE = 256;
    /** 增量只推进完整索引的连续版本；缺批次就失效，不把单条写入标为全量完成。 */
    private static final DefaultRedisScript<Long> APPLY = new DefaultRedisScript<>("""
            local count = tonumber(ARGV[1])
            local function older(a,b) return #a < #b or (#a == #b and a < b) end
            for i=1,count do
                local dataType = redis.call('TYPE', KEYS[2*i-1]).ok
                local readyType = redis.call('TYPE', KEYS[2*i]).ok
                if (dataType ~= 'none' and dataType ~= 'zset') or (readyType ~= 'none' and readyType ~= 'string') then
                    return redis.error_reply('ticket pool key type mismatch')
                end
            end
            for i=1,count do
                local dataKey, readyKey = KEYS[2*i-1], KEYS[2*i]
                local status, previous, next = ARGV[5+3*(i-1)], ARGV[6+3*(i-1)], ARGV[7+3*(i-1)]
                local ready = redis.call('GET', readyKey)
                if ready and ready == previous then
                    local ttl = redis.call('PTTL', readyKey)
                    redis.call('ZREM', dataKey, ARGV[2])
                    if status == ARGV[3] then redis.call('ZADD', dataKey, ARGV[4], ARGV[2]) end
                    if ttl > 0 then
                        redis.call('SET', readyKey, next, 'PX', ttl)
                        redis.call('PEXPIRE', dataKey, ttl)
                    else redis.call('DEL', readyKey) end
                elseif ready and (not string.match(ready,'^%d+$') or older(ready,next)) then
                    redis.call('DEL', readyKey)
                end
            end
            return 1
            """, Long.class);
    /** 全量构建在临时 key 完成，发布不回退已经更新到更高版本的索引。 */
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            local ready = redis.call('GET', KEYS[2])
            local version = ARGV[1]
            if ready and string.match(ready,'^%d+$') and (#ready > #version or (#ready == #version and ready > version)) then return 0 end
            if redis.call('ZCARD', KEYS[3]) ~= tonumber(ARGV[3]) then return 0 end
            if redis.call('EXISTS', KEYS[3]) == 1 then redis.call('RENAME', KEYS[3], KEYS[1])
            else redis.call('DEL', KEYS[1]) end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            redis.call('SET', KEYS[2], version, 'PX', ARGV[2])
            return 1
            """, Long.class);

    public record PoolSlice(long total, List<Long> ids, long revision) { public PoolSlice { ids = List.copyOf(ids); } }
    public record Change(long id, int status, double score, List<TicketPoolRevisionStore.Revision> revisions) {
        public Change { revisions = List.copyOf(revisions); }
    }
    private final StringRedisTemplate redis;
    private final com.fancy.taxiagent.mapper.TicketMapper tickets;
    private final RedisLock locks;
    private final TicketPoolRevisionStore versions;

    /** 组合 Redis 派生索引、数据库回源、重建锁与持久化版本校验。 */
    public TicketPoolIndex(StringRedisTemplate redis, com.fancy.taxiagent.mapper.TicketMapper tickets,
            RedisLock locks, TicketPoolRevisionStore versions) {
        this.redis = redis; this.tickets = tickets; this.locks = locks; this.versions = versions;
    }

    /** 在业务事务中保存影响的状态版本，回调使用不可变的新状态，不能再读到旧快照后迟到覆盖。 */
    public Change prepare(Integer previousStatus, Ticket current) {
        if (current == null || current.getId() == null || current.getId() <= 0 || current.getTicketStatus() == null)
            throw new IllegalStateException("工单索引变更缺少权威身份");
        TicketStatus.fromCode(current.getTicketStatus());
        Set<Integer> changed = new HashSet<>(); changed.add(current.getTicketStatus());
        if (previousStatus != null) changed.add(previousStatus);
        return new Change(current.getId(), current.getTicketStatus(), score(current), versions.changed(changed));
    }

    /** 提交后的连续增量保留原完整索引期限，不续期掩盖漂移；失败由 SQL 版本失配触发重建。 */
    public void synchronize(Change change) {
        List<String> keys = new ArrayList<>(), args = new ArrayList<>();
        args.add(Integer.toString(change.revisions().size())); args.add(member(change.id()));
        args.add(Integer.toString(change.status())); args.add(Double.toString(change.score()));
        for (var revision : change.revisions()) {
            keys.add(RedisKeyConstants.ticketPoolKey(revision.status())); keys.add(RedisKeyConstants.ticketPoolReadyKey(revision.status()));
            args.add(Integer.toString(revision.status())); args.add(Long.toString(revision.previous())); args.add(Long.toString(revision.next()));
        }
        try {
            if (redis.execute(APPLY, keys, args.toArray()) == null) throw new IllegalStateException("工单索引增量未返回结果");
        } catch (RuntimeException failure) { log.warn("工单索引增量未完成，版本核对将触发重建: type={}", failure.getClass().getSimpleName()); }
    }

    /** SQL 主键版本是完整性依据，查询期间的状态/排序变动不能产生残缺缓存页。 */
    public Optional<PoolSlice> slice(int status, int offset, int size) {
        if (offset < 0 || size < 1 || size > 100) throw new IllegalArgumentException("工单索引分页范围非法");
        long revision = versions.current(status);
        try {
            if (!ensureWarm(status, revision)) return Optional.empty();
            String key = RedisKeyConstants.ticketPoolKey(status);
            Long total = redis.opsForZSet().zCard(key);
            Set<String> values = redis.opsForZSet().reverseRange(key, offset, (long) offset + size - 1);
            List<Long> ids = new ArrayList<>();
            if (values != null) for (String value : values) {
                if (!value.matches("[0-9]{19}")) throw new IllegalStateException("工单索引身份非法");
                long id = Long.parseLong(value);
                if (id <= 0) throw new IllegalStateException("工单索引身份非法");
                ids.add(id);
            }
            if (versions.current(status) != revision) return Optional.empty();
            return Optional.of(new PoolSlice(total == null ? 0L : total, ids, revision));
        } catch (RuntimeException failure) {
            log.warn("工单索引读取或重建失败，使用数据库分页: type={}", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 回表后再确认同一版本，防止索引切片和实体内容来自两次不同状态。 */
    public boolean isCurrent(int status, long revision) { return versions.current(status) == revision; }

    /** 仅复用匹配 SQL 版本的完整索引；未获重建锁或版本变化时交由数据库分页。 */
    private boolean ensureWarm(int status, long revision) {
        String ready = RedisKeyConstants.ticketPoolReadyKey(status);
        if (Long.toString(revision).equals(redis.opsForValue().get(ready))) return true;
        String lockKey = RedisKeyConstants.ticketPoolRebuildLockKey(status);
        String token = locks.tryLock(lockKey, Duration.ofSeconds(10));
        if (token == null) return false;
        try {
            long latest = versions.current(status);
            if (latest != revision) return false;
            if (Long.toString(latest).equals(redis.opsForValue().get(ready))) return true;
            return rebuild(status, latest);
        } finally { locks.unlock(lockKey, token); }
    }

    /** 有界分页构建完整临时集合；任何并发版本变化都丢弃本次构建，不能发布部分资料。 */
    private boolean rebuild(int status, long revision) {
        String target = RedisKeyConstants.ticketPoolKey(status);
        String temporary = target + ":build:" + UUID.randomUUID();
        long after = 0, size = 0;
        try {
            while (true) {
                List<Ticket> page = tickets.selectList(new LambdaQueryWrapper<Ticket>().eq(Ticket::getTicketStatus, status)
                        .gt(Ticket::getId, after).orderByAsc(Ticket::getId).last("LIMIT " + BUILD_PAGE));
                Set<ZSetOperations.TypedTuple<String>> tuples = new HashSet<>();
                for (Ticket ticket : page) {
                    if (ticket.getId() == null || ticket.getId() <= after || ticket.getTicketStatus() == null || ticket.getTicketStatus() != status)
                        throw new IllegalStateException("工单重建读取范围不一致");
                    after = ticket.getId(); tuples.add(ZSetOperations.TypedTuple.of(member(after), score(ticket))); size++;
                }
                if (!tuples.isEmpty()) {
                    redis.opsForZSet().add(temporary, tuples); redis.expire(temporary, Duration.ofMinutes(5));
                }
                if (page.size() < BUILD_PAGE) break;
            }
            if (versions.current(status) != revision) return false;
            Long result = redis.execute(PUBLISH, List.of(target, RedisKeyConstants.ticketPoolReadyKey(status), temporary),
                    Long.toString(revision), Long.toString(INDEX_TTL.toMillis()), Long.toString(size));
            if (result != null && result == 1) {
                log.info("工单池完整索引已发布: status={}, size={}, revision={}", status, size, revision);
                return true;
            }
            return false;
        } finally { redis.delete(temporary); }
    }

    /** 固定宽度主键使同时间戳下的 Redis 顺序与数据库 id 倒序一致。 */
    private String member(long id) { return String.format(Locale.ROOT, "%019d", id); }
    /** 优先级占高位、更新时间占低位，倒序结果对齐数据库的主要排序条件。 */
    private double score(Ticket ticket) {
        int priority = ticket.getPriority() == null ? 1 : ticket.getPriority();
        LocalDateTime date = ticket.getUpdatedAt() != null ? ticket.getUpdatedAt() : ticket.getCreatedAt();
        if (date == null) throw new IllegalStateException("工单排序时间缺失");
        return priority * PRIORITY_WEIGHT + date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
