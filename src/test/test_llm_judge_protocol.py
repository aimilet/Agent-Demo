"""评测客户端的任务协议回归：替换 HTTP，验证新意图、请求身份和确认传递，不访问模型或业务服务。"""

import json
import unittest
import uuid
from unittest.mock import Mock

import llm_judge_eval as evaluation


def response(events):
    """模拟服务器已经完整返回的持久化事件。"""
    result = Mock(status_code=200)
    result.iter_lines.return_value = ["data:" + json.dumps(event, ensure_ascii=False) for event in events]
    return result


class ChatTaskJudgeProtocolTest(unittest.TestCase):
    def test_regular_turns_have_distinct_ids_without_automatic_confirmation(self):
        session = Mock()
        session.post.side_effect = [
            response([
                {"type": "notify", "payload": "ORDER"},
                {"type": "task", "payload": {"taskId": "O1", "status": "WAITING_CONFIRMATION", "confirmationId": "C1"}},
                {"type": "confirm", "payload": "{}"},
            ]),
            response([{"type": "notify", "payload": "WEATHER"}, {"type": "message", "payload": "天气晴"}]),
        ]
        case = {"id": "switch", "turns": [{"user": "叫车"}, {"user": "那里天气怎样"}],
                "checks": {"classification_per_turn": ["ORDER", "WEATHER"]}}
        result = evaluation.run_case(session, case, "low", 5)
        self.assertEqual(result.status, "pass")
        first, second = [call.kwargs["json"] for call in session.post.call_args_list]
        self.assertNotEqual(first["requestId"], second["requestId"])
        uuid.UUID(first["requestId"])
        self.assertEqual(set(second), {"prompt", "requestId"})

    def test_hitl_uses_the_task_and_confirmation_returned_by_server(self):
        session = Mock()
        session.post.side_effect = [
            response([
                {"type": "notify", "payload": "ORDER"},
                {"type": "task", "payload": {"taskId": "O1", "status": "WAITING_CONFIRMATION", "confirmationId": "C1"}},
                {"type": "confirm", "payload": "{}"},
                {"type": "request", "payload": {"requestId": "query_request", "status": "COMPLETED"}},
            ]),
            response([{"type": "message", "payload": "订单已创建"}]),
        ]
        case = {"id": "confirm", "turns": [{"user": "叫车"}], "hitl": {"on_confirm_user_reply": "确认"},
                "checks": {"expect_resume_turn": True}}
        result = evaluation.run_case(session, case, "high", 5)
        self.assertEqual(result.status, "pass")
        feedback = session.post.call_args_list[1]
        self.assertIn("/r/", feedback.args[0])
        self.assertEqual(feedback.kwargs["json"]["taskId"], "O1")
        self.assertEqual(feedback.kwargs["json"]["confirmationId"], "C1")

    def test_missing_confirmation_identity_does_not_submit_resume(self):
        session = Mock()
        session.post.return_value = response([{"type": "confirm", "payload": "{}"}])
        case = {"id": "invalid", "turns": [{"user": "叫车"}], "hitl": {"on_confirm_user_reply": "确认"}}
        result = evaluation.run_case(session, case, "high", 5)
        self.assertEqual(result.status, "fail")
        session.post.assert_called_once()
        self.assertIn("缺少有效", result.turns[-1].http_error)

    def test_compound_events_keep_order_confirmation_separate_from_parent(self):
        """复合结果保留计划与子运行，确认身份来自订单任务，不能使用父协调任务。"""
        session = Mock()
        events = [
            {"type": "plan", "payload": {"steps": [{"intent": "WEATHER"}, {"intent": "ORDER"}]}},
            {"type": "task_run", "payload": {"nodeIndex": 0, "taskId": "W1", "status": "COMPLETED"}},
            {"type": "task", "payload": {"taskId": "O1", "status": "WAITING_CONFIRMATION", "confirmationId": "C1"}},
            {"type": "task_run", "payload": {"nodeIndex": 1, "taskId": "O1", "status": "WAITING_CONFIRMATION"}},
            {"type": "confirm", "payload": "{}"},
            {"type": "task", "payload": {"taskId": "P1", "intent": "COORDINATOR", "status": "ACTIVE"}},
            {"type": "request", "payload": {"requestId": "parent_request", "status": "WAITING_CONFIRMATION", "confirmationId": "C1"}},
        ]
        session.post.side_effect = [response(events), response([{"type": "message", "payload": "订单已创建"}])]
        case = {"id": "compound", "turns": [{"user": "查天气再叫车"}], "hitl": {"on_confirm_user_reply": "确认"},
                "checks": {"expect_resume_turn": True}}
        result = evaluation.run_case(session, case, "high", 5)
        self.assertEqual(result.status, "pass")
        self.assertEqual(len(result.turns[0].summary["plans"]), 1)
        self.assertEqual(len(result.turns[0].summary["task_runs"]), 2)
        feedback = session.post.call_args_list[1].kwargs["json"]
        self.assertEqual(feedback["taskId"], "O1")
        self.assertEqual(feedback["confirmationId"], "C1")


if __name__ == "__main__":
    unittest.main()
