/** 文档存储回归：生产 SQL 与 Spring 事务验证上传去重、租约接管、发布代次和 UNKNOWN 重读。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagDocumentInfo;
import com.fancy.taxiagent.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionSystemException;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagDocumentStoreTest {
    @Test void duplicateUploadAcrossInstancesPersistsOneOriginalAndTask() throws Exception {
        var db = new RagDocumentTestDatabase(new RagProperties()); var second = db.store();
        var input = upload("规则.md", "# 规则\n正文内容", db.properties);
        ExecutorService workers = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        try {
            var a = workers.submit(() -> { start.await(); return db.store.enqueue(input, 1); });
            var b = workers.submit(() -> { start.await(); return second.enqueue(input, 2); });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS); var retry = b.get(5, TimeUnit.SECONDS);
            assertThat(first.document().documentId()).isEqualTo(retry.document().documentId()); assertThat(db.rows).hasSize(1);
            assertThat(db.store.original(first.document().documentId())).containsExactly(input.original());
        } finally { workers.shutdownNow(); }
    }
    @Test void expiredOwnerCannotPublishOrFailNewGeneration() {
        var db = new RagDocumentTestDatabase(new RagProperties());
        String id = db.store.enqueue(upload("a.txt", "实际正文", db.properties), 1).document().documentId();
        var old = db.store.claim().orElseThrow(); db.expire(id);
        var next = db.store().claim().orElseThrow();
        assertThat(next.generation()).isGreaterThan(old.generation()); assertThat(next.publicationKey()).isNotEqualTo(old.publicationKey());
        assertThat(db.store.heartbeat(old)).isFalse();
        assertThatThrownBy(() -> db.store.ready(old, 1)).isInstanceOf(BusinessException.class);
        db.store.failed(old, "旧任务失败");
        assertThat(db.store.get(id).status()).isEqualTo(RagDocumentInfo.Status.INDEXING);
        db.store.ready(next, 1);
        assertThat(db.store.active()).containsOnlyKeys(next.publicationKey());
    }
    @Test void onlyReadyGenerationIsVisibleAndFailedUploadCanBeExplicitlyRetried() {
        var db = new RagDocumentTestDatabase(new RagProperties()); var input = upload("a.txt", "规则正文", db.properties);
        var accepted = db.store.enqueue(input, 1); assertThat(db.store.active()).isEmpty();
        var claim = db.store.claim().orElseThrow(); assertThat(db.store.active()).isEmpty();
        db.store.failed(claim, "模拟外部失败"); assertThat(db.store.active()).isEmpty();
        var retry = db.store.enqueue(input, 1);
        assertThat(retry.reused()).isTrue(); assertThat(retry.document().documentId()).isEqualTo(accepted.document().documentId());
        var next = db.store.claim().orElseThrow(); db.store.ready(next, 1);
        assertThat(db.store.get(next.documentId()).status()).isEqualTo(RagDocumentInfo.Status.READY);
    }
    @Test void rollbackAndUnknownCommitKeepCorrectUploadIdentity() {
        var db = new RagDocumentTestDatabase(new RagProperties()); var input = upload("a.txt", "规则正文", db.properties);
        assertThatThrownBy(() -> db.transactions.execute(status -> { db.store.enqueue(input, 1); throw new IllegalStateException("模拟回滚"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(db.rows).isEmpty();
        db.manager.unknownNextCommit = true;
        assertThatThrownBy(() -> db.store.enqueue(input, 1)).isInstanceOf(TransactionSystemException.class);
        assertThat(db.store.enqueue(input, 1).reused()).isTrue(); assertThat(db.rows).hasSize(1);
    }
    @Test void invalidIdentityAndPageBoundariesNeverBecomeSqlFragments() {
        var db = new RagDocumentTestDatabase(new RagProperties());
        for (String id : new String[]{"../a", "1 OR 1=1", "", "A".repeat(36)})
            assertThatThrownBy(() -> db.store.original(id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> db.store.page(0, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> db.store.page(1, 101)).isInstanceOf(IllegalArgumentException.class);
    }
}
