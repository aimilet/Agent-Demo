/** 原文输入回归：真实 Multipart 读取与 UTF-8 校验，拒绝越界、路径伪装、二进制和身份绕过。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.security.*;
import com.fancy.taxiagent.exception.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagDocumentInputTest {
    @AfterEach void clear() { UserTokenContext.clear(); }
    /** 资源预算比较不能因整数溢出接受超大重叠或心跳间隔。 */
    @Test void configurationRejectsOverflowingResourceBudgets() {
        RagProperties overlap = new RagProperties(); overlap.setOverlapTokens(Integer.MAX_VALUE);
        assertThatThrownBy(overlap::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
        RagProperties heartbeat = new RagProperties(); heartbeat.setHeartbeatSeconds(Integer.MAX_VALUE);
        assertThatThrownBy(heartbeat::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
    }
    /** 原始字节含 BOM/CRLF 仍按原样保存，检索正文规范化且行号一致。 */
    @Test void rawBytesRemainExactAndNormalizedTextHasStableLines() {
        RagProperties p = new RagProperties();
        byte[] original = "\uFEFF# 规则\r\n取消费\r下一条".getBytes(StandardCharsets.UTF_8);
        var file = new MockMultipartFile("file", "乘车规则.MD", "application/octet-stream", original);
        var input = RagDocumentInput.read(file, null, p);
        assertThat(input.original()).containsExactly(original);
        assertThat(input.text()).isEqualTo("# 规则\n取消费\n下一条");
        assertThat(input.lineCount()).isEqualTo(3);
        assertThat(input.title()).isEqualTo("乘车规则");
        assertThat(input.contentHash()).isEqualTo(RagDocumentInput.sha256(original));
    }
    /** 声明大小不能掩盖更大的输入流，字节与正文各自有明确上限。 */
    @Test void sizeAndStreamBoundariesAreBothEnforced() throws Exception {
        RagProperties p = new RagProperties(); p.setMaxFileBytes(8);
        assertThatThrownBy(() -> upload("a.txt", "123456789", p)).isInstanceOf(IllegalArgumentException.class);
        MultipartFile forged = mock(MultipartFile.class);
        when(forged.getSize()).thenReturn(1L); when(forged.getOriginalFilename()).thenReturn("a.txt");
        when(forged.getInputStream()).thenReturn(new ByteArrayInputStream("123456789".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> RagDocumentInput.read(forged, null, p)).isInstanceOf(IllegalArgumentException.class);
        p.setMaxTextChars(2);
        assertThatThrownBy(() -> upload("a.md", "abc", p)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void malformedNamesUnsupportedFormatsAndBinaryDataAreRejected() {
        RagProperties p = new RagProperties();
        for (String name : List.of("../a.md", "c:\\a.txt", "x.pdf", ".hidden.txt", "a\r\n.txt", "a".repeat(129) + ".md")) {
            var file = new MockMultipartFile("file", name, "text/plain", "规则".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> RagDocumentInput.read(file, null, p)).isInstanceOf(IllegalArgumentException.class);
        }
        for (byte[] data : List.of(new byte[]{(byte) 0xff}, new byte[]{'a', 0, 'b'}, new byte[0])) {
            var file = new MockMultipartFile("file", "a.txt", "text/plain", data);
            assertThatThrownBy(() -> RagDocumentInput.read(file, null, p)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    /** 相同上传参数复用同一身份；变更原文、名字或标题代表新的原文快照。 */
    @Test void retryIdentityIncludesRawContentNameAndTitle() {
        RagProperties p = new RagProperties(); var file = new MockMultipartFile("file", "a.txt", "text/plain", "规则".getBytes(StandardCharsets.UTF_8));
        var first = RagDocumentInput.read(file, "规则", p);
        assertThat(RagDocumentInput.read(file, " 规则 ", p).uploadKey()).isEqualTo(first.uploadKey());
        assertThat(RagDocumentInput.read(file, "新版", p).uploadKey()).isNotEqualTo(first.uploadKey());
        assertThat(upload("b.txt", "规则", p).uploadKey()).isNotEqualTo(first.uploadKey());
    }
    /** 即使绕过 MVC 直接调用服务，未登录或非管理员也无法触发原文保存。 */
    @Test void serviceRequiresAuthenticatedAdministrator() {
        var database = new RagDocumentTestDatabase(new RagProperties()); var service = new RagDocumentService(database.store, database.properties);
        var file = new MockMultipartFile("file", "a.md", "text/plain", "规则".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.upload(file, null)).isInstanceOf(UnauthorizedException.class);
        UserTokenContext.set(UserToken.builder().userId(1L).role("USER").build());
        assertThatThrownBy(() -> service.upload(file, null)).isInstanceOf(ForbiddenException.class);
        assertThat(database.rows).isEmpty();
        UserTokenContext.set(UserToken.builder().userId(1L).role("ADMIN").build());
        service.upload(file, null);
        assertThat(database.rows).hasSize(1);
        assertThat(database.rows.values().iterator().next().get("uploader_id")).isEqualTo(1L);
    }
}
