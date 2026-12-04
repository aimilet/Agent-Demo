"""隔离的界面验收后端：用内存实现正式接口形状与业务状态，供 HTTP/浏览器测试使用，不是应用演示模式。"""
from __future__ import annotations

from copy import deepcopy
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import threading
import time
from urllib.parse import parse_qs, urlsplit

PASSWORD = "fixture-only"
NOW = "2026-11-04T09:30:00"
IDS = {role: str(9100000000000000000 + index) for index, role in enumerate(("USER", "ADMIN", "SUPPORT", "DRIVER"), 1)}


class FixtureServer(ThreadingHTTPServer):
    """每个验收实例独立保有数据和故障注入标记，仅监听回环地址。"""
    daemon_threads = True

    def __init__(self):
        self.lock = threading.RLock()
        self.calls = []
        self.creations = {}
        self.drop_next_json = False
        self.drop_next_stream = False
        self.stream_gate = None
        self.users = [{"userId": IDS[r], "userName": {"USER": "小林", "ADMIN": "运营管理员", "SUPPORT": "客服小周", "DRIVER": "司机小陈"}[r],
                       "email": r.lower() + "@fixture.invalid", "role": r, "status": 1, "createTime": NOW} for r in IDS]
        self.orders = [self.order("9100000000000000501", 50), self.order("9100000000000000502", 20), self.order("9100000000000000503", 10)]
        self.places = [{"id": 9100000000000000701, "poiTag": "家", "poiName": "海淀家中", "poiAddress": "海淀区中关村", "longitude": 116.3, "latitude": 39.98}]
        self.location = None
        self.driver = {"online": False, "lng": None, "lat": None}
        self.tickets = [self.ticket("T260110400001", 0), self.ticket("T260110400002", 1), self.ticket("T260110400003", 2)]
        self.tickets[1]["handlerId"] = IDS["SUPPORT"]
        self.tickets[2]["handlerId"] = IDS["SUPPORT"]
        self.docs = [{"documentId": "doc_fixture_001", "fileName": "运营手册.md", "title": "运营服务手册",
                      "sizeBytes": 36, "textChars": 12, "lineCount": 3, "chunkCount": 1, "status": "READY",
                      "failure": None, "createdAt": NOW, "updatedAt": NOW}]
        self.originals = {"doc_fixture_001": "# 运营手册\n\n接单后的取消规则。".encode()}
        self.qa = [{"groupId": "9100000000000000801", "questionMap": {"9100000000000000802": "接单后可以取消吗？", "9100000000000000803": "取消订单怎么收费？"},
                    "answer": "行程开始前可以取消；费用由订单状态和接单时间核算。"}]
        self.requests = {}
        self.chats = {}
        self.next_number = 1000
        super().__init__(("127.0.0.1", 0), FixtureHandler)

    def number(self):
        """测试编号超过 JS 安全整数，迫使界面保持完整 Long。"""
        self.next_number += 1
        return str(9100000000000000000 + self.next_number)

    @staticmethod
    def order(id, status):
        return {"orderId": id, "userId": IDS["USER"], "driverId": None, "vehicleType": 1, "isReservation": 0,
                "isExpedited": 0, "orderStatus": status, "startAddress": "北京南站", "endAddress": "中关村软件园",
                "startLat": 39.86, "startLng": 116.38, "endLat": 40.04, "endLng": 116.28,
                "estPrice": 28.5, "realPrice": 32.8 if status >= 50 else None, "createTime": NOW, "scheduledTime": None,
                "estDistance": 12.3, "safetyCode": "1826", "priceBase": 13, "priceTime": 7.5,
                "priceDistance": 10.3, "priceExpedited": 0, "finishTime": NOW if status >= 50 else None}

    @staticmethod
    def ticket(id, status):
        return {"ticketId": id, "id": "9100000000000000601", "userId": IDS["USER"], "userType": 1, "orderId": "9100000000000000501",
                "ticketType": 2, "priority": 1, "ticketStatus": status, "handlerId": None, "title": "咨询行程费用",
                "content": "想了解这次行程的费用明细。", "contentSummary": "想了解行程费用。", "createdAt": NOW,
                "updatedAt": NOW, "chatHistory": [{"id": "1", "senderId": IDS["USER"], "senderRole": 1, "senderRoleDesc": "乘客",
                                                  "content": "请帮助核对。", "createdAt": NOW}]}


class FixtureHandler(BaseHTTPRequestHandler):
    """返回受控的内存状态；认证与处理人检查用于验证前端角色行为，全部账号只在测试中有效。"""
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        """不记录测试请求正文或令牌。"""

    def result(self, data=None, code=200, message="success"):
        payload = json.dumps({"code": code, "message": message, "data": data}, ensure_ascii=False).encode()
        if self.server.drop_next_json and self.path == "/order" and code == 200:
            self.server.drop_next_json = False
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload) + 100))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(payload)
            self.wfile.flush()
            self.close_connection = True
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def page(self, rows, body):
        page, size = int(body.get("current", body.get("page", 1))), int(body.get("size", 20))
        return {"page": page, "size": size, "total": len(rows), "records": deepcopy(rows[(page-1)*size:page*size])}

    def dispatch(self):
        """只接受测试账号，按方法与路径改变对应内存业务，不调用外部服务。"""
        parsed = urlsplit(self.path)
        path, params = parsed.path, parse_qs(parsed.query)
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        content_type = self.headers.get("Content-Type", "")
        body = json.loads(raw) if raw and content_type.startswith("application/json") else {}
        role = self.headers.get("Authorization", "").removeprefix("Bearer fixture_")
        with self.server.lock:
            self.server.calls.append({"method": self.command, "path": path, "body": deepcopy(body),
                                      "key": self.headers.get("Idempotency-Key"), "role": role})
            if path == "/auth/login/password":
                role = body.get("login", "").rsplit("#", 1)[-1] if "#" in body.get("login", "") else "USER"
                if role not in IDS or body.get("password") != PASSWORD:
                    return self.result(code=401, message="测试账号密码不正确")
                return self.result({"token": "fixture_"+role, "expiresInSec": 3600, "role": role, "userId": IDS[role]})
            if path == "/auth/login/email-code":
                return self.result({"token": "fixture_USER", "expiresInSec": 3600, "role": "USER", "userId": IDS["USER"]})
            if path in ("/auth/email-code", "/auth/password/reset", "/auth/logout"):
                return self.result()
            if path == "/auth/register":
                return self.result(self.server.number())
            if role not in IDS:
                return self.result(code=401, message="请使用隔离测试账号登录")
            uid = IDS[role]
            admin_path = path.startswith("/user/admin") or path.startswith("/rag")
            if admin_path and role != "ADMIN":
                return self.result(code=403, message="无此角色权限")
            if path.startswith("/ticket/admin") and role not in ("ADMIN", "SUPPORT"):
                return self.result(code=403, message="无此角色权限")
            if path.startswith("/order/driver") and role != "DRIVER":
                return self.result(code=403, message="无此角色权限")
            if path == "/user/current":
                user = next(u for u in self.server.users if u["userId"] == uid)
                return self.result({**deepcopy(user), "username": user["userName"], "lastLoginTime": NOW})
            if path == "/user/current/update":
                user = next(u for u in self.server.users if u["userId"] == uid)
                user.update(userName=body["username"], email=body["email"])
                return self.result()
            if path == "/user/current/password/reset":
                return self.result()
            if path == "/user/loc":
                if self.command == "POST":
                    self.server.location = body
                    return self.result()
                return self.result(self.server.location, 200 if self.server.location else 404, "尚未保存位置")
            if path == "/user/poi":
                if self.command == "POST":
                    self.server.places.append({"id": int(self.server.number()), **body})
                    return self.result()
                if self.command == "PUT":
                    target = next(p for p in self.server.places if str(p["id"]) == body["id"])
                    target.update(body)
                    return self.result()
                return self.result(self.server.places)
            if path.startswith("/user/poi/") and self.command == "DELETE":
                id = path.rsplit("/", 1)[1]
                self.server.places = [p for p in self.server.places if str(p["id"]) != id]
                return self.result()
            if path.startswith("/user/admin"):
                return self.users(path, body)
            if path.startswith("/order"):
                return self.orders(path, body, role, uid, params)
            if path.startswith("/ticket"):
                return self.tickets(path, body, role, uid, params)
            if path.startswith("/rag"):
                return self.knowledge(path, body, raw, content_type, params)
            if path.startswith("/chat/v2"):
                return self.chat(path, body, uid, params)
            return self.result(code=404, message="隔离后端未定义此接口")

    def users(self, path, body):
        """提供后台真实 DTO 形状，包括用户名别名和受影响行数。"""
        rows = self.server.users
        if path == "/user/admin/page":
            filtered = [u for u in rows if bool(u.get("deleted", False)) == bool(body.get("deleted", False))
                        and (not body.get("role") or u["role"] == body["role"])
                        and (not body.get("username") or body["username"] in u["userName"])]
            return self.result(self.page(filtered, body))
        if path == "/user/admin/support/page":
            return self.result(self.page([u for u in rows if u["role"] == "SUPPORT"], body))
        if path == "/user/admin/create":
            id = self.server.number()
            rows.append({"userId": id, "userName": body["userName"], "role": body["role"], "email": None, "status": 1, "createTime": NOW})
            return self.result(id)
        if path == "/user/admin/update":
            user = next(u for u in rows if u["userId"] == body["userId"])
            user.update(userName=body["username"], email=body["email"], role=body["role"])
            return self.result()
        action = path.rsplit("/", 1)[1]
        changed = [u for u in rows if u["userId"] in body.get("userIds", [])]
        for user in changed:
            if action == "delete":
                user["deleted"] = True
            else:
                user["status"] = 1 if action == "activate" else 0
        return self.result(len(changed))

    def create(self, kind, body):
        """测试稳定键复用：同键和不同正文产生冲突，不重新创建实体。"""
        key = (kind, self.headers.get("Idempotency-Key"))
        if key in self.server.creations:
            previous, id = self.server.creations[key]
            if previous != body:
                self.result(code=409, message="原提交内容不一致")
                return None
            return id
        id = self.server.number() if kind == "order" else "T"+str(self.server.next_number).zfill(12)
        self.server.next_number += kind == "ticket"
        self.server.creations[key] = (deepcopy(body), id)
        if kind == "order":
            self.server.orders.insert(0, {**self.server.order(id, 10), **body})
        else:
            self.server.tickets.insert(0, {**self.server.ticket(id, 0), **body})
        return id

    def orders(self, path, body, role, uid, params):
        """订单状态随真实写操作变化，司机只有一个当前服务订单。"""
        if path == "/order":
            id = self.create("order", body)
            return self.result(id) if id else None
        if path == "/order/estimate":
            return self.result({"estPrice": 28.5, "estPriceBase": 13, "estPriceTime": 7.5, "estPriceDistance": 8, "estPriceExpedited": 0})
        if path == "/order/page":
            rows = self.server.orders
            if role == "DRIVER":
                rows = [o for o in rows if o["driverId"] == uid]
            elif role == "USER":
                rows = [o for o in rows if o["userId"] == uid]
            if body.get("statusList"):
                rows = [o for o in rows if o["orderStatus"] in body["statusList"]]
            return self.result(self.page(rows, body))
        if path == "/order/driver/location":
            if self.command == "POST":
                self.server.driver = {"online": True, **body}
                return self.result(True)
            return self.result(self.server.driver)
        if path == "/order/driver/offline":
            self.server.driver["online"] = False
            return self.result(True)
        if path == "/order/driver/current":
            return self.result(next((o for o in self.server.orders if o["driverId"] == uid and o["orderStatus"] in (20, 30, 40)), None))
        if path == "/order/driver/pool/page":
            return self.result(self.page([dict(o, distanceKm=2.3) for o in self.server.orders if o["orderStatus"] == 10], {k: v[0] for k, v in params.items()}))
        if path == "/order/driver/tasks":
            finished = params.get("isFinished") == ["true"]
            return self.result([o for o in self.server.orders if o["driverId"] == uid and (o["orderStatus"] in (50, 60)) == finished])
        if path.startswith("/order/driver/"):
            order = next(o for o in self.server.orders if o["orderId"] == body["orderId"])
            action = path.rsplit("/", 1)[1]
            if action == "accept":
                if order["orderStatus"] != 10 or any(o["driverId"] == uid and o["orderStatus"] in (20, 30, 40) for o in self.server.orders):
                    return self.result(False)
                order.update(driverId=uid, orderStatus=20)
            elif action in ("arrive", "start"):
                order["orderStatus"] = 30 if action == "arrive" else 40
            elif action == "finish":
                order.update(orderStatus=50, realPrice=32.8, finishTime=NOW)
                return self.result({"orderId": order["orderId"], "realPrice": 32.8, "priceBase": 13, "priceTime": 7.5, "priceDistance": 12.3, "priceExpedited": 0})
            return self.result(True)
        match = re.fullmatch(r"/order/(\d+)(?:/(pay|cancel))?", path)
        if match:
            order = next((o for o in self.server.orders if o["orderId"] == match[1]), None)
            if not order:
                return self.result(code=404, message="订单不存在")
            if match[2] == "pay":
                order["orderStatus"] = 60
                return self.result(True)
            if match[2] == "cancel":
                order.update(orderStatus=90, cancelReason=body["cancelReason"])
                return self.result("3.50")
            return self.result(order)
        return self.result(code=404, message="隔离订单接口不存在")

    def tickets(self, path, body, role, uid, params):
        """工单的认领、处理人与状态检查在同一个测试锁中执行。"""
        rows = self.server.tickets
        if path == "/ticket/submit":
            id = self.create("ticket", body)
            return self.result(id) if id else None
        if path in ("/ticket/my/page", "/ticket/admin/page"):
            filtered = [t for t in rows if path.startswith("/ticket/admin") or t["userId"] == uid]
            for key, column in (("status", "ticketStatus"), ("type", "ticketType"), ("handlerId", "handlerId")):
                if body.get(key) is not None:
                    filtered = [t for t in filtered if str(t[column]) == str(body[key])]
            if body.get("keyword"):
                filtered = [t for t in filtered if body["keyword"] in t["title"] or body["keyword"] in t["content"]]
            return self.result(self.page(filtered, body))
        if path == "/ticket/admin/statistics":
            return self.result({"pendingAssignCount": sum(t["ticketStatus"] == 0 for t in rows),
                                "processingCount": sum(t["ticketStatus"] == 1 for t in rows),
                                "todayCreatedCount": len(rows), "todayCompletedCount": sum(t["ticketStatus"] == 3 for t in rows)})
        id = body.get("ticketId") or path.rsplit("/", 1)[1]
        t = next((t for t in rows if t["ticketId"] == id), None)
        if not t:
            return self.result(code=404, message="工单不存在")
        if path.startswith("/ticket/detail/"):
            if role not in ("ADMIN", "SUPPORT") and t["userId"] != uid:
                return self.result(code=403, message="无权访问此工单")
            return self.result(t)
        if path.startswith(("/ticket/admin/assign/", "/ticket/admin/reassign/")):
            if "/reassign/" in path and role != "ADMIN":
                return self.result(code=403, message="只有管理员可重新分配")
            if "/assign/" in path and t["ticketStatus"] != 0:
                return self.result(False)
            t.update(handlerId=params.get("handlerId", [uid])[0], ticketStatus=1)
            return self.result(True)
        if path == "/ticket/admin/process":
            if t["handlerId"] != uid:
                return self.result(code=403, message="只有当前处理人可以处理")
            action = body["actionType"]
            if action == "RESOLVE":
                t["ticketStatus"] = 2
            elif action == "TRANSFER":
                t.update(ticketStatus=0, handlerId=None)
            elif action == "REJECT":
                t["ticketStatus"] = 4
            t["chatHistory"].append({"id": str(len(t["chatHistory"])+1), "senderId": uid, "senderRole": 3, "senderRoleDesc": "客服", "content": body["content"], "createdAt": NOW})
            return self.result(True)
        if path == "/ticket/my/append":
            t["chatHistory"].append({"id": str(len(t["chatHistory"])+1), "senderId": uid, "senderRole": 1, "senderRoleDesc": "乘客", "content": body["content"], "createdAt": NOW})
            return self.result(True)
        if path == "/ticket/feedback":
            if t["userId"] != uid or t["ticketStatus"] != 2:
                return self.result(False)
            t["ticketStatus"] = 3
            return self.result(True)
        if path.startswith("/ticket/cancel/"):
            t["ticketStatus"] = 4
            return self.result(True)
        if path.endswith("/escalate"):
            t["priority"] = body["targetLevel"]
            return self.result(True)
        return self.result(code=404, message="隔离工单接口不存在")

    def knowledge(self, path, body, raw, content_type, params):
        """保留上传的真实字节；构建轮询只在此测试实例推进，不伪装生产索引结果。"""
        if path == "/rag/documents" and self.command == "POST":
            message = BytesParser(policy=default).parsebytes(("Content-Type: "+content_type+"\r\nMIME-Version: 1.0\r\n\r\n").encode()+raw)
            parts = {p.get_param("name", header="content-disposition"): p for p in message.iter_parts()}
            file, title = parts["file"], parts.get("title")
            name, data = file.get_filename(), file.get_payload(decode=True)
            title = title.get_payload(decode=True).decode() if title else name.rsplit(".", 1)[0]
            reused = next((d for d in self.server.docs if d["fileName"] == name and d["title"] == title and self.server.originals[d["documentId"]] == data), None)
            if reused:
                return self.result({"document": reused, "reused": True})
            doc = {"documentId": "doc_"+self.server.number(), "fileName": name, "title": title, "sizeBytes": len(data),
                   "textChars": len(data.decode()), "lineCount": data.count(b"\n")+1, "chunkCount": 0,
                   "status": "QUEUED", "failure": None, "createdAt": NOW, "updatedAt": NOW, "visits": 0}
            self.server.docs.insert(0, doc)
            self.server.originals[doc["documentId"]] = data
            return self.result({"document": doc, "reused": False})
        if path == "/rag/documents":
            for doc in self.server.docs:
                if doc["status"] != "READY":
                    doc["visits"] += 1
                    doc.update(status="READY" if doc["visits"] > 1 else "INDEXING", chunkCount=1)
            return self.result(self.page(self.server.docs, {k: v[0] for k, v in params.items()}))
        if path.startswith("/rag/documents/"):
            id = path.split("/")[3]
            doc = next(d for d in self.server.docs if d["documentId"] == id)
            if path.endswith("/original"):
                data = self.server.originals[id]
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Disposition", 'attachment; filename="fixture.md"')
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return
            return self.result(doc)
        if path == "/rag/qa/page":
            rows = [q for q in self.server.qa if not body.get("groupId") or q["groupId"] == body["groupId"]]
            return self.result(self.page(rows, body))
        if path == "/rag/qa/add":
            self.server.qa.insert(0, {"groupId": self.server.number(), "answer": body["answer"],
                                     "questionMap": {self.server.number(): q for q in body["questions"]}})
            return self.result()
        if path == "/rag/admin/qa/update-answer":
            next(q for q in self.server.qa if q["groupId"] == body["groupId"])["answer"] = body["answer"]
            return self.result()
        if path == "/rag/admin/qa/update-question":
            for q in self.server.qa:
                if body["questionId"] in q["questionMap"]:
                    q["questionMap"][body["questionId"]] = body["question"]
            return self.result()
        if path == "/rag/admin/qa/delete":
            self.server.qa = [q for q in self.server.qa if q["groupId"] not in body.get("groupIds", [])]
            for q in self.server.qa:
                q["questionMap"] = {k: v for k, v in q["questionMap"].items() if k not in body.get("questionIds", [])}
            return self.result()
        if path == "/rag/search":
            return self.result([{"kind": "QA", "id": "qa_hit", "content": "行程开始前可取消，收费由当前订单状态决定。", "score": 0.1,
                                 "source": {"groupId": self.server.qa[0]["groupId"], "question": "取消规则"}},
                                {"kind": "DOCUMENT", "id": "doc_hit", "content": "<script>window.__fixture_xss=1</script>\n这是原文资料。",
                                 "score": 0.09, "source": {"documentId": self.server.docs[0]["documentId"], "fileName": self.server.docs[0]["fileName"],
                                                         "title": self.server.docs[0]["title"], "section": "取消规则", "startLine": 1, "endLine": 3}}])
        return self.result(code=404, message="隔离知识接口不存在")

    def chat(self, path, body, uid, params):
        """模拟持久化 SSE 及 cursor，保留用户原话，只有独立明确确认才增加订单。"""
        if path == "/chat/v2/newuuid":
            return self.result("chat_"+self.server.number())
        if path == "/chat/v2/restore":
            candidates = [c for c in self.server.chats.values() if c["uid"] == uid and any(t["intent"] == "ORDER" and t["status"] == "WAITING_CONFIRMATION" for t in c["tasks"])]
            if self.command == "GET":
                return self.result(bool(candidates))
            if not candidates:
                return self.result(code=404, message="没有可恢复的对话")
            c = candidates[-1]
            return self.result({"chatId": c["id"], "messages": c["messages"], "tasks": c["tasks"]})
        if path.startswith("/chat/v2/tasks/"):
            chat = self.server.chats.get(path.rsplit("/", 1)[1])
            if chat and chat["uid"] != uid:
                return self.result(code=403, message="会话不属于当前用户")
            return self.result(chat["tasks"] if chat else [])
        if path.startswith("/chat/v2/requests/"):
            id = path.split("/")[4]
            request = self.server.requests.get(id)
            if not request or request["uid"] != uid:
                return self.sse([{"type": "error", "payload": "原请求不存在或无访问权"}])
            if path.endswith("/cancel"):
                return self.result()
            after = int(params.get("after", ["0"])[0])
            events = request["events"][after:] + [{"type": "cursor", "payload": {"requestId": id, "after": len(request["events"])}}]
            return self.sse(events)
        chat_id = path.rsplit("/", 1)[1]
        chat = self.server.chats.setdefault(chat_id, {"id": chat_id, "uid": uid, "tasks": [], "messages": []})
        if chat["uid"] != uid:
            return self.sse([{"type": "error", "payload": "会话不属于当前用户"}])
        request_id, prompt = body["requestId"], body["prompt"]
        if request_id in self.server.requests:
            previous = self.server.requests[request_id]
            if previous["body"] != body:
                return self.sse([{"type": "error", "payload": "原请求内容不一致"}])
            return self.sse(previous["events"]+[{"type": "cursor", "payload": {"requestId": request_id, "after": len(previous["events"])}}])
        events = [{"type": "request", "payload": {"requestId": request_id, "status": "RUNNING"}}]
        target = next((t for t in chat["tasks"] if t["taskId"] == body.get("taskId")), None)
        status, reply, show_quote = "COMPLETED", "", False
        if "/r/" in path:
            if not target or target["status"] != "WAITING_CONFIRMATION" or target.get("confirmationId") != body.get("confirmationId"):
                return self.sse([{"type": "error", "payload": "报价已失效"}])
            if prompt == "确认这单":
                order_id = self.server.number()
                self.server.orders.insert(0, self.server.order(order_id, 10))
                target.update(status="COMPLETED", orderId=order_id)
                target.pop("confirmationId", None)
                reply = "订单已创建，订单号 "+order_id+"。"
            elif prompt == "取消草稿":
                target.update(status="CANCELLED")
                target.pop("confirmationId", None)
                reply = "当前下单草稿已取消。"
            else:
                target.update(version=target["version"]+1, confirmationId=request_id)
                status, reply, show_quote = "WAITING_CONFIRMATION", "草稿已修改，请核对新报价。", True
        elif body.get("intentHint") == "ORDER_QUERY" and target and target["status"] == "WAITING_CONFIRMATION":
            reply, show_quote = "这份下单草稿尚未创建订单。", True
        elif body.get("intentHint") == "ORDER" or any(w in prompt for w in ("打车", "安排出行", "去北京南站")):
            target = {"taskId": "task_"+self.server.number(), "intent": "ORDER", "status": "WAITING_CONFIRMATION", "version": 1, "confirmationId": request_id, "facts": {}}
            chat["tasks"].append(target)
            status, reply, show_quote = "WAITING_CONFIRMATION", "行程已准备好，请核对报价。", True
        elif "天气" in prompt:
            target = {"taskId": "task_"+self.server.number(), "intent": "WEATHER", "status": "COMPLETED", "version": 0, "facts": {}}
            chat["tasks"].append(target)
            reply = "北京今天晴，适合出行。"
            if "规则" in prompt:
                events.append({"type": "plan", "payload": {"steps": [{"intent": "WEATHER"}, {"intent": "RULES"}]}})
                events.append({"type": "task_run", "payload": {"nodeIndex": 0, "taskId": target["taskId"], "status": "COMPLETED",
                                                              "intent": "WEATHER", "reply": reply, "task": deepcopy(target)}})
                reply += "\n行程开始前可以取消。"
        else:
            target = {"taskId": "task_"+self.server.number(), "intent": body.get("intentHint") or "DAILY", "status": "COMPLETED", "version": 0, "facts": {}}
            chat["tasks"].append(target)
            reply = "可以继续询问行程、天气或订单规则。"
        events.append({"type": "message", "payload": reply})
        if target:
            events.append({"type": "task", "payload": deepcopy(target)})
        if show_quote:
            quote = {"VEHICLE_TYPE": "1", "IS_RESERVATION": "0", "IS_EXPEDITED": "0", "START_ADDRESS": "北京南站",
                     "START_LAT": "39.86", "START_LNG": "116.38", "END_ADDRESS": "中关村软件园", "END_LAT": "40.04",
                     "END_LNG": "116.28", "EST_PRICE": "28.50", "EST_DISTANCE_KM": "12.3", "EST_TIME": "28"}
            events.append({"type": "confirm", "payload": json.dumps(quote, ensure_ascii=False)})
        events.append({"type": "request", "payload": {"requestId": request_id, "status": status}})
        if target:
            events.append({"type": "task", "payload": deepcopy(target)})
        self.server.requests[request_id] = {"uid": uid, "body": deepcopy(body), "events": events}
        chat["messages"].extend([{"role": "USER", "content": prompt}, {"role": "ASSISTANT", "content": reply}])
        return self.sse(events+[{"type": "cursor", "payload": {"requestId": request_id, "after": len(events)}}])

    def sse(self, events):
        """可控首块暂停及中途断开，用于验证代理立即 flush 和浏览器只读重连。"""
        parts = [("data:"+json.dumps(e, ensure_ascii=False)+"\n\n").encode() for e in events]
        data = b"".join(parts)
        drop = self.server.drop_next_stream
        self.server.drop_next_stream = False
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if drop:
            cut = next((i+1 for i, e in enumerate(events) if e["type"] == "message"), 1)
            self.wfile.write(b"".join(parts[:cut]))
            self.wfile.flush()
            return
        if self.server.stream_gate:
            self.wfile.write(parts[0])
            self.wfile.flush()
            self.server.stream_gate.wait(5)
            parts = parts[1:]
        for part in parts:
            self.wfile.write(part)
            self.wfile.flush()

    do_GET = dispatch
    do_POST = dispatch
    do_PUT = dispatch
    do_DELETE = dispatch


def start_fixture():
    """返回新后端及服务线程，由测试负责 shutdown 与 server_close。"""
    server = FixtureServer()
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    thread.start()
    return server, thread
