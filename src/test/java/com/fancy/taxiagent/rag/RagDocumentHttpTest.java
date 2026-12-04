/** 管理员原文 HTTP 回归：真实 MVC、Token 拦截器和权限切面，JDBC/令牌存储替身验证上传与下载边界。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.controller.*;
import com.fancy.taxiagent.aspect.PermissionAspect;
import com.fancy.taxiagent.exception.GlobalExceptionHandler;
import com.fancy.taxiagent.interceptor.AuthTokenInterceptor;
import com.fancy.taxiagent.security.*;
import com.fancy.taxiagent.service.TokenService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RagDocumentHttpTest {
    final RagProperties p = new RagProperties();
    final RagDocumentTestDatabase db = new RagDocumentTestDatabase(p);
    final TokenService tokens = mock(TokenService.class);
    MockMvc mvc;
    @BeforeEach void setup() {
        UserTokenContext.clear();
        when(tokens.getToken("admin")).thenReturn(UserToken.builder().userId(1L).role("ADMIN").expiresAtEpochMs(System.currentTimeMillis() + 60000).build());
        when(tokens.getToken("user")).thenReturn(UserToken.builder().userId(2L).role("USER").expiresAtEpochMs(System.currentTimeMillis() + 60000).build());
        var target = new RagDocumentController(new RagDocumentService(db.store, p));
        mvc = MockMvcBuilders.standaloneSetup(proxy(target)).setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new AuthTokenInterceptor(tokens)).build();
    }
    @AfterEach void clear() { UserTokenContext.clear(); }

    /** 管理员身份来自令牌，参数中的用户 ID 无效；原始附件可准确下载，状态和列表均可读取。 */
    @Test void administratorCanUploadInspectAndDownloadOriginal() throws Exception {
        byte[] bytes = "# 规则\r\n费用按业务规则计算。".getBytes(StandardCharsets.UTF_8);
        var file = new MockMultipartFile("file", "规则.md", "text/markdown", bytes);
        MvcResult response = mvc.perform(multipart("/rag/documents").file(file).param("userId", "99").header("X-Auth-Token", "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200)).andExpect(jsonPath("$.data.document.status").value("QUEUED")).andReturn();
        String id = new ObjectMapper().readTree(response.getResponse().getContentAsString()).path("data").path("document").path("documentId").textValue();
        assertThat(db.rows.get(id).get("uploader_id")).isEqualTo(1L);
        mvc.perform(get("/rag/documents/" + id).header("X-Auth-Token", "admin")).andExpect(jsonPath("$.data.documentId").value(id));
        mvc.perform(get("/rag/documents").header("X-Auth-Token", "admin")).andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(get("/rag/documents/" + id + "/original").header("X-Auth-Token", "admin"))
                .andExpect(status().isOk()).andExpect(header().string("X-Content-Type-Options", "nosniff")).andExpect(content().bytes(bytes));
    }
    /** 未登录和 USER 不能上传或读取管理信息，即使提供伪造的用户参数。 */
    @Test void anonymousAndOrdinaryUsersCannotManageDocuments() throws Exception {
        var file = new MockMultipartFile("file", "a.txt", "text/plain", "规则".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/rag/documents").file(file)).andExpect(jsonPath("$.code").value(401));
        mvc.perform(multipart("/rag/documents").file(file).param("userId", "1").header("X-Auth-Token", "user"))
                .andExpect(jsonPath("$.code").value(403));
        mvc.perform(get("/rag/documents").header("X-Auth-Token", "user")).andExpect(jsonPath("$.code").value(403));
        assertThat(db.rows).isEmpty();
    }
    @Test void missingMultipleOversizedOrUnsupportedFilesAreRejected() throws Exception {
        mvc.perform(multipart("/rag/documents").header("X-Auth-Token", "admin")).andExpect(jsonPath("$.code").value(400));
        var a = new MockMultipartFile("file", "a.md", "text/plain", "a".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/rag/documents").file(a).file(a).header("X-Auth-Token", "admin")).andExpect(jsonPath("$.code").value(400));
        var pdf = new MockMultipartFile("file", "a.pdf", "application/pdf", "a".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/rag/documents").file(pdf).header("X-Auth-Token", "admin")).andExpect(jsonPath("$.code").value(400));
        p.setMaxFileBytes(1);
        var big = new MockMultipartFile("file", "a.txt", "text/plain", "big".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/rag/documents").file(big).header("X-Auth-Token", "admin")).andExpect(jsonPath("$.code").value(400));
        assertThat(db.rows).isEmpty();
    }
    @Test void invalidMediaTypeAndPageTypesAreControlledInputErrors() throws Exception {
        mvc.perform(post("/rag/documents").contentType("application/json").content("{}").header("X-Auth-Token", "admin"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value(415));
        mvc.perform(get("/rag/documents").param("size", "wrong").header("X-Auth-Token", "admin"))
                .andExpect(jsonPath("$.code").value(400));
        assertThat(db.rows).isEmpty();
    }
    /** 原有开发检索入口也加管理员权限，不能绕过上传资料的直接访问边界。 */
    @Test void developmentSearchEndpointCannotExposeDocumentsAnonymously() throws Exception {
        RagService service = mock(RagService.class);
        var test = MockMvcBuilders.standaloneSetup(proxy(new TestController(service))).setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new AuthTokenInterceptor(tokens)).build();
        test.perform(post("/test/rag").param("question", "规则")).andExpect(jsonPath("$.code").value(401));
        test.perform(post("/test/rag").param("question", "规则").header("X-Auth-Token", "user")).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(service);
    }
    private Object proxy(Object target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target); factory.setProxyTargetClass(true); factory.addAspect(new PermissionAspect());
        return factory.getProxy();
    }
}
