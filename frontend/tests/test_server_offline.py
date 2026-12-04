"""代理离线边界回归：用内存输入/上游替身验证拒绝路径与分块出口；真实 HTTP/浏览器验收另行运行。"""
from __future__ import annotations

import http.client
from email.message import Message
import io
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from frontend.server import FrontendHandler, backend_url, MAX_BODY


class CaptureHandler(FrontendHandler):
    """绕过套接字构造，保持正式 dispatch/proxy 实现，只捕获其响应出口。"""
    def __init__(self, method, path, headers=(), body=b""):
        self.command = method
        self.path = path
        self.headers = Message()
        for key, value in headers:
            self.headers[key] = value
        self.rfile = io.BytesIO(body)
        self.wfile = io.BytesIO()
        self.connection = SimpleNamespace(settimeout=lambda value: None)
        self.server = SimpleNamespace(backend=backend_url("http://127.0.0.1:8080"), upstream_timeout=120)
        self.status = None
        self.output_headers = {}

    def send_response(self, code, message=None):
        self.status = code

    def send_header(self, key, value):
        self.output_headers[key] = value

    def end_headers(self):
        """出口头部已单独捕获，正文继续写入 wfile。"""


class MemoryResponse:
    """明确的上游替身可提供完整或中途结束的字节序列，不建立任何真实连接。"""
    status = 200

    def __init__(self, incomplete=False):
        self.parts = [b'{"code":200,', b'"data":true}']
        self.length = sum(map(len, self.parts)) + (1 if incomplete else 0)

    def getheader(self, name, default=None):
        return {"Content-Type": "application/json", "Content-Length": str(self.length)}.get(name, default)

    def read1(self, size):
        if not self.parts:
            return b""
        part = self.parts.pop(0)
        self.length -= len(part)
        return part


class OfflineProxyTest(unittest.TestCase):
    def test_static_assets_and_security_headers(self):
        handler = CaptureHandler("GET", "/")
        handler.dispatch()
        self.assertEqual(handler.status, 200)
        self.assertIn(b"/assets/app.js", handler.wfile.getvalue())
        self.assertIn("frame-ancestors 'none'", handler.output_headers["Content-Security-Policy"])
        handler = CaptureHandler("GET", "/assets/config.js")
        handler.dispatch()
        self.assertIn(b'API_PREFIX="/api"', handler.wfile.getvalue())

    def test_traversal_and_non_public_files_are_rejected(self):
        for path in ("/assets/../../.git/config", "/frontend/server.py", "/assets/%2e%2e/%2e%2e/README.md"):
            handler = CaptureHandler("GET", path)
            handler.dispatch()
            self.assertEqual(handler.status, 404)

    def test_cross_site_and_invalid_proxy_paths_are_rejected(self):
        handler = CaptureHandler("POST", "/api/order", [("Host", "localhost:5173"), ("Origin", "https://foreign.invalid")])
        handler.dispatch()
        self.assertEqual(handler.status, 403)
        handler = CaptureHandler("POST", "/api/order/chat/test")
        handler.dispatch()
        self.assertEqual(handler.status, 404)

    def test_ambiguous_headers_and_body_sizes_are_rejected(self):
        cases = [
            ([("Content-Length", "0"), ("Content-Length", "0")], 400),
            ([("Transfer-Encoding", "chunked")], 400),
            ([("Authorization", "Bearer fixture_USER"), ("Authorization", "Bearer fixture_ADMIN")], 400),
            ([("Content-Length", str(MAX_BODY+1))], 413),
            ([("Content-Length", "2"), ("Content-Type", "text/plain")], 415),
        ]
        for headers, status in cases:
            handler = CaptureHandler("POST", "/api/order", headers)
            handler.dispatch()
            self.assertEqual(handler.status, status)

    def test_incomplete_local_body_is_rejected(self):
        handler = CaptureHandler("POST", "/api/order", [("Content-Type", "application/json"), ("Content-Length", "2")], b"{")
        handler.dispatch()
        self.assertEqual(handler.status, 400)

    def proxy_response(self, incomplete=False):
        """在真实 proxy 实现中注入内存上游，核对一次写入与完整/不完整结束块。"""
        response = MemoryResponse(incomplete)
        connection = SimpleNamespace(request=lambda *a, **k: None, getresponse=lambda: response, close=lambda: None)
        body = b"{}"
        headers = [("Content-Type", "application/json"), ("Content-Length", str(len(body))),
                   ("Authorization", "Bearer fixture_USER"), ("Idempotency-Key", "original_key")]
        handler = CaptureHandler("POST", "/api/order", headers, body)
        with patch("frontend.server.http.client.HTTPConnection", return_value=connection) as factory:
            handler.dispatch()
            self.assertEqual(factory.call_count, 1)
            factory.assert_called_once_with("127.0.0.1", 8080, timeout=120)
        return handler

    def test_complete_upstream_gets_chunked_end_marker(self):
        handler = self.proxy_response()
        self.assertEqual(handler.status, 200)
        self.assertEqual(handler.output_headers["Transfer-Encoding"], "chunked")
        self.assertTrue(handler.wfile.getvalue().endswith(b"0\r\n\r\n"))

    def test_incomplete_upstream_is_not_disguised_as_successful_end(self):
        with self.assertLogs("taxiagent.frontend", level="WARNING"):
            handler = self.proxy_response(True)
        self.assertFalse(handler.wfile.getvalue().endswith(b"0\r\n\r\n"))
        self.assertTrue(handler.close_connection)

    def test_cli_upstream_cannot_contain_credentials_or_query(self):
        for value in ("ftp://127.0.0.1", "http://user:pass@127.0.0.1", "http://127.0.0.1?target=other", "http://127.0.0.1:99999"):
            with self.assertRaises(ValueError):
                backend_url(value)


if __name__ == "__main__":
    unittest.main()
