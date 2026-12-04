"""本地代理回归：真实 HTTP 验证固定上游、静态根、头/大小/Origin 边界、即时流转发和断流，不访问业务数据库。"""
from __future__ import annotations

import http.client
import json
from pathlib import Path
import socket
import threading
import time
import unittest

from frontend.server import MAX_BODY, backend_url, create_server
from frontend.tests.fixture_backend import IDS, PASSWORD, start_fixture


class FrontendServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            cls.backend, cls.backend_thread = start_fixture()
        except PermissionError:
            raise unittest.SkipTest("当前环境禁止创建本地网络套接字，真实 HTTP 联调未运行")
        cls.front = create_server("http://127.0.0.1:"+str(cls.backend.server_port), 0)
        cls.front_thread = threading.Thread(target=cls.front.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        cls.front_thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.front.shutdown()
        cls.front.server_close()
        cls.backend.shutdown()
        cls.backend.server_close()
        cls.front_thread.join(2)
        cls.backend_thread.join(2)

    def call(self, method, path, body=None, headers=None):
        """辅助函数仍经实际套接字，失败响应保留真实 HTTP 状态。"""
        connection = http.client.HTTPConnection("127.0.0.1", self.front.server_port, timeout=5)
        request_headers = {"Authorization": "Bearer fixture_USER", **(headers or {})}
        if isinstance(body, dict):
            body = json.dumps(body, ensure_ascii=False).encode()
            request_headers.setdefault("Content-Type", "application/json")
        try:
            connection.request(method, path, body=body, headers=request_headers)
            response = connection.getresponse()
            return response.status, dict(response.getheaders()), response.read()
        finally:
            connection.close()

    def raw(self, request):
        with socket.create_connection(("127.0.0.1", self.front.server_port), timeout=5) as connection:
            connection.sendall(request)
            chunks = []
            while True:
                data = connection.recv(65536)
                if not data:
                    break
                chunks.append(data)
            return b"".join(chunks)

    def test_static_and_local_config(self):
        status, headers, body = self.call("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(b"/assets/app.js", body)
        self.assertEqual(headers["X-Content-Type-Options"], "nosniff")
        self.assertIn("frame-ancestors 'none'", headers["Content-Security-Policy"])
        status, headers, body = self.call("GET", "/assets/config.js")
        self.assertIn(b'API_PREFIX="/api"', body)
        self.assertEqual(status, 200)
        status, headers, body = self.call("HEAD", "/assets/app.js")
        self.assertEqual(status, 200)
        self.assertEqual(body, b"")
        self.assertGreater(int(headers["Content-Length"]), 100)

    def test_static_root_and_directory_listing_are_not_exposed(self):
        for path in ("/assets/../../.git/config", "/assets/%2e%2e/%2e%2e/README.md",
                     "/assets/", "/frontend/server.py", "/README.md"):
            with self.subTest(path=path):
                self.assertEqual(self.call("GET", path)[0], 404)

    def test_anonymous_demo_and_arbitrary_target_are_not_proxied(self):
        before = len(self.backend.calls)
        for path in ("/api/order/chat/test", "/api/http://example.com", "/api/user/rebuild", "/api/internal/keys"):
            with self.subTest(path=path):
                self.assertEqual(self.call("POST", path, {})[0], 404)
        self.assertEqual(len(self.backend.calls), before)

    def test_result_and_bearer_reach_fixed_backend(self):
        status, _, raw = self.call("GET", "/api/user/current")
        result = json.loads(raw)
        self.assertEqual(status, 200)
        self.assertEqual(result["code"], 200)
        self.assertEqual(result["data"]["userId"], IDS["USER"])
        self.assertEqual(self.backend.calls[-1]["path"], "/user/current")
        self.assertEqual(self.backend.calls[-1]["role"], "USER")

    def test_cross_origin_write_is_rejected_before_backend(self):
        before = len(self.backend.calls)
        status, _, _ = self.call("POST", "/api/auth/login/password", {"login": "fixture", "password": PASSWORD}, {"Origin": "https://foreign.invalid"})
        self.assertEqual(status, 403)
        self.assertEqual(len(self.backend.calls), before)
        origin = "http://127.0.0.1:"+str(self.front.server_port)
        self.assertEqual(self.call("POST", "/api/auth/login/password", {"login": "fixture", "password": PASSWORD}, {"Origin": origin})[0], 200)

    def test_oversized_body_is_rejected_without_waiting_for_bytes(self):
        payload = ("POST /api/order HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: "
                   +str(MAX_BODY+1)+"\r\nConnection: close\r\n\r\n").encode()
        start = time.monotonic()
        self.assertIn(b" 413 ", self.raw(payload).split(b"\r\n", 1)[0])
        self.assertLess(time.monotonic()-start, 1)

    def test_ambiguous_request_framing_and_duplicate_identity_are_rejected(self):
        for extra in (b"Content-Length: 0\r\nContent-Length: 0\r\n",
                      b"Transfer-Encoding: chunked\r\n",
                      b"Authorization: Bearer fixture_USER\r\nAuthorization: Bearer fixture_ADMIN\r\n",
                      b"Idempotency-Key: key1\r\nIdempotency-Key: key2\r\n"):
            with self.subTest(header=extra.split(b":", 1)[0]):
                request = b"POST /api/order HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"+extra+b"\r\n"
                self.assertIn(b" 400 ", self.raw(request).split(b"\r\n", 1)[0])

    def test_credential_format_and_untyped_body_are_rejected(self):
        self.assertEqual(self.call("GET", "/api/user/current", headers={"Authorization": "Basic fixture"})[0], 400)
        self.assertEqual(self.call("POST", "/api/order", b"{}", {"Content-Type": "text/plain"})[0], 415)
        self.assertEqual(self.call("POST", "/api/order", {}, {"Idempotency-Key": "invalid key"})[0], 400)

    def test_sse_first_chunk_is_forwarded_before_upstream_finishes(self):
        gate = threading.Event()
        self.backend.stream_gate = gate
        connection = http.client.HTTPConnection("127.0.0.1", self.front.server_port, timeout=3)
        body = json.dumps({"prompt": "天气怎样", "requestId": "proxy_stream_001"}).encode()
        start = time.monotonic()
        try:
            connection.request("POST", "/api/chat/v2/c/proxy_chat_001", body,
                               {"Content-Type": "application/json", "Authorization": "Bearer fixture_USER"})
            response = connection.getresponse()
            first = response.read1(65536)
            self.assertIn(b'"type": "request"', first)
            self.assertFalse(gate.is_set())
            self.assertLess(time.monotonic()-start, 1)
            gate.set()
            tail = response.read()
            self.assertIn(b'"type": "cursor"', tail)
        finally:
            gate.set()
            self.backend.stream_gate = None
            connection.close()

    def test_truncated_upstream_stays_truncated_and_is_not_retried(self):
        body = {"startAddress": "北门", "endAddress": "南站"}
        before = len([c for c in self.backend.calls if c["path"] == "/order"])
        self.backend.drop_next_json = True
        with self.assertLogs("taxiagent.frontend", level="WARNING"):
            with self.assertRaises(http.client.IncompleteRead):
                self.call("POST", "/api/order", body, {"Idempotency-Key": "proxy_drop"})
        after = len([c for c in self.backend.calls if c["path"] == "/order"])
        self.assertEqual(after-before, 1)
        self.assertIn(("order", "proxy_drop"), self.backend.creations)

    def test_multipart_and_authenticated_original_download(self):
        boundary = "FixtureBoundary"
        data = b"# Rules\nCancel before departure.\n"
        body = (b"--FixtureBoundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"rules.txt\"\r\n"
                b"Content-Type: text/plain\r\n\r\n"+data+b"\r\n--FixtureBoundary--\r\n")
        status, _, raw = self.call("POST", "/api/rag/documents", body,
                                  {"Authorization": "Bearer fixture_ADMIN", "Content-Type": "multipart/form-data; boundary="+boundary})
        self.assertEqual(status, 200)
        id = json.loads(raw)["data"]["document"]["documentId"]
        status, headers, original = self.call("GET", "/api/rag/documents/"+id+"/original",
                                              headers={"Authorization": "Bearer fixture_ADMIN"})
        self.assertEqual(status, 200)
        self.assertEqual(original, data)
        self.assertIn("attachment", headers["Content-Disposition"])

    def test_backend_cli_rejects_credentials_and_client_controlled_urls(self):
        for url in ("ftp://127.0.0.1", "http://name:secret@127.0.0.1:8080", "http://127.0.0.1:8080?target=other",
                    "http://127.0.0.1:8080/#fragment", "http://127.0.0.1:99999"):
            with self.subTest(url=url.split("@")[-1]):
                with self.assertRaises(ValueError):
                    backend_url(url)


if __name__ == "__main__":
    unittest.main()
