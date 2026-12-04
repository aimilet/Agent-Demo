/** 知识库管理入口：管理员维护 FAQ 并查询统一证据，原始文档上传由 RagDocumentController 提供。 */
package com.fancy.taxiagent.controller;

import com.fancy.taxiagent.agentbase.rag.RagService;
import com.fancy.taxiagent.annotation.RequirePermission;
import com.fancy.taxiagent.domain.dto.RagQAAddDTO;
import com.fancy.taxiagent.domain.dto.RagQADelDTO;
import com.fancy.taxiagent.domain.dto.RagQAQueryDTO;
import com.fancy.taxiagent.domain.dto.RagQAUpdateAnswerDTO;
import com.fancy.taxiagent.domain.dto.RagQAUpdateQuestionDTO;
import com.fancy.taxiagent.domain.dto.RagSearchHit;
import com.fancy.taxiagent.domain.response.PageResult;
import com.fancy.taxiagent.domain.response.Result;
import com.fancy.taxiagent.domain.vo.RagQAQueryVO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/rag")
@RequiredArgsConstructor
public class RagController {

	private final RagService ragService;

	/**
	 * RAG 知识库问答对 分页查询（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/qa/page")
	public Result page(@RequestBody RagQAQueryDTO dto) {
		PageResult<RagQAQueryVO> page = ragService.queryRagQA(dto);
		return Result.ok(page);
	}

	/**
	 * 新增单组问答（questions + answer）（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/qa/add")
	public Result add(@RequestBody RagQAAddDTO dto) {
		ragService.addQA(dto);
		return Result.ok();
	}

	/**
	 * 批量新增问答（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/qa/add-batch")
	public Result addBatch(@RequestBody List<RagQAAddDTO> dtos) {
		ragService.addQAs(dtos);
		return Result.ok();
	}

	/**
	 * 删除问答（按 groupIds 或 questionIds）（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/admin/qa/delete")
	public Result delete(@RequestBody RagQADelDTO dto) {
		ragService.deleteQA(dto);
		return Result.ok();
	}

	/**
	 * 更新某个 groupId 下所有问题的 answer（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/admin/qa/update-answer")
	public Result updateAnswer(@RequestBody RagQAUpdateAnswerDTO dto) {
		ragService.updateAnswer(dto);
		return Result.ok();
	}

	/**
	 * 更新某个 questionId 的 question（必须同步更新向量）（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@PostMapping("/admin/qa/update-question")
	public Result updateQuestion(@RequestBody RagQAUpdateQuestionDTO dto) {
		ragService.updateQuestion(dto);
		return Result.ok();
	}

	/**
	 * RAG 问答和原文片段搜索（仅 ADMIN）
	 */
	@RequirePermission({"ADMIN"})
	@GetMapping("/search")
	public Result search(@RequestParam String question) {
		List<RagSearchHit> results = ragService.search(question);
		return Result.ok(results);
	}
}
