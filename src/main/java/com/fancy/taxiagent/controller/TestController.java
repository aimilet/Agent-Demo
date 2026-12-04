/** 开发验证入口：调用统一 RAG 检索；原文管理仍必须走管理员文档接口。 */
package com.fancy.taxiagent.controller;

import com.fancy.taxiagent.agentbase.rag.RagService;
import com.fancy.taxiagent.annotation.RequirePermission;

import com.fancy.taxiagent.domain.dto.RagSearchHit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/test")
@Slf4j
public class TestController {
    private final RagService ragService;
    public TestController(RagService ragService) { this.ragService = ragService; }

    /** 验证入口与管理员检索保持相同权限，上传资料不能经开发接口匿名读取。 */
    @PostMapping("/rag")
    @RequirePermission({"ADMIN"})
    public List<RagSearchHit> testRag(String question) {
        return ragService.search(question);
    }
}
