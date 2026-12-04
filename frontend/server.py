"""本地前端服务：复用 Java 静态资源并代理固定业务 API；生产使用 Spring Boot，测试通过 create_server 注入隔离后端。"""

from __future__ import annotations

import argparse
import http.client
import json
import logging
import mimetypes
from pathlib import Path
import re
import socket
import ssl
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[1]
STATIC = ROOT / "src/main/resources/static"
MAX_BODY = 3 * 1024 * 1024
MAX_RESPONSE = 16 * 1024 * 1024
LOG = logging.getLogger("taxiagent.frontend")
TOKEN = re.compile(r"Bearer [A-Za-z0-9_.-]{1,256}")
OPAQUE = r"[A-Za-z0-9_-]{1,64}"
IDENTIFIER = r"[1-9][0-9]{0,18}"
TICKET = r"[A-Za-z0-9_-]{1,16}"
ALLOWED = [
    ({"POST"}, r"/auth/(?:email-code|register|login/password|login/email-code|password/reset|logout)"),
    ({"GET"}, r"/auth/username/available"),
    ({"DELETE"}, r"/auth/account"),
    ({"GET"}, r"/user/(?:loc|current)"),
    ({"POST"}, r"/user/(?:loc|current/update|current/password/reset|admin/support/page|admin/create|admin/delete|admin/disable|admin/activate|admin/page|admin/update)"),
    ({"GET", "POST", "PUT"}, r"/user/poi"),
    ({"GET"}, r"/user/poi/order"),
    ({"GET", "DELETE"}, r"/user/poi/" + IDENTIFIER),
    ({"POST"}, r"/order(?:/(?:estimate|page))?"),
    ({"GET"}, r"/order/my/ongoing"),
    ({"GET"}, r"/order/" + IDENTIFIER),
    ({"POST"}, r"/order/" + IDENTIFIER + r"/(?:pay|cancel)"),
    ({"POST"}, r"/order/driver/(?:accept|arrive|start|finish|location|offline)"),
    ({"GET"}, r"/order/driver/(?:tasks|pool/page|location|current)"),
    ({"POST"}, r"/ticket/(?:submit|feedback|my/page|my/append|my/escalate|admin/page|admin/process|admin/reply|admin/escalate)"),
    ({"GET"}, r"/ticket/my/(?:unfinished|latest-unfinished)"),
    ({"POST"}, r"/ticket/cancel/" + TICKET),
    ({"GET"}, r"/ticket/detail/" + TICKET),
    ({"GET"}, r"/ticket/" + TICKET + "/chat"),
    ({"POST"}, r"/ticket/admin/(?:assign|reassign)/" + TICKET),
    ({"GET"}, r"/ticket/admin/statistics"),
    ({"POST"}, r"/rag/(?:qa/page|qa/add|qa/add-batch|admin/qa/delete|admin/qa/update-answer|admin/qa/update-question)"),
    ({"GET"}, r"/rag/search"),
    ({"GET", "POST"}, r"/rag/documents"),
    ({"GET"}, r"/rag/documents/" + OPAQUE + r"(?:/original)?"),
    ({"POST"}, r"/chat/v2/(?:c|r|lock)/" + OPAQUE),
    ({"GET"}, r"/chat/v2/tasks/" + OPAQUE),
    ({"GET", "POST"}, r"/chat/v2/restore"),
    ({"POST"}, r"/chat/v2/newuuid"),
    ({"GET"}, r"/chat/v2/requests/" + OPAQUE),
    ({"POST"}, r"/chat/v2/requests/" + OPAQUE + "/cancel"),
]
CSP = ("default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; "
       "img-src 'self' blob:; font-src 'self'; object-src 'none'; base-uri 'self'; "
       "form-action 'self'; frame-ancestors 'none'")


def backend_url(value: str):
    """上游只能由启动参数指定，拒绝凭据、查询和片段，不读取客户端给出的目标地址。"""
    parsed = urlsplit(value)
    if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username
            or parsed.password or parsed.query or parsed.fragment
            or not re.fullmatch(r"/[A-Za-z0-9_/-]*|", parsed.path)):
        raise ValueError("后端地址必须是无凭据的 HTTP/HTTPS 地址")
    if parsed.port is not None and not 1 <= parsed.port <= 65535:
        raise ValueError("后端端口不正确")
    return parsed


class FrontendServer(ThreadingHTTPServer):
    """限制本地代理活动连接；长 SSE 观察不会导致无限创建线程。"""
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, backend: str, timeout: int = 120):
        self.backend = backend_url(backend)
        self.upstream_timeout = timeout
        self.slots = threading.BoundedSemaphore(32)
        super().__init__(address, FrontendHandler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            data = b'{"code":503,"message":"Local proxy is busy","data":null}'
            try:
                request.sendall(b"HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: "
                                + str(len(data)).encode() + b"\r\n\r\n" + data)
            except OSError as failure:
                LOG.debug("繁忙连接已退出: type=%s", type(failure).__name__)
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


class FrontendHandler(BaseHTTPRequestHandler):
    """只发布固定静态根与允许的 API，不记录令牌、请求正文或原始查询参数。"""
    protocol_version = "HTTP/1.1"
    server_version = "TaxiAgentUI"
    sys_version = ""

    def setup(self):
        """空闲本地连接也有期限，避免占满活动线程。"""
        super().setup()
        self.connection.settimeout(30)

    def log_message(self, format, *args):
        """普通访问及 SSE 高频读取不写日志，异常由受控分支记录。"""

    def security_headers(self):
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", CSP)
        self.send_header("Cache-Control", "no-store")

    def error(self, code: int, message: str):
        """只返回稳定的公开错误，异常详情与连接地址不进入响应。"""
        data = json.dumps({"code": code, "message": message, "data": None}, ensure_ascii=False).encode()
        self.send_response(code)
        self.security_headers()
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if self.command != "HEAD":
            self.wfile.write(data)

    def origin_allowed(self) -> bool:
        """浏览器跨站写入直接拒绝；应用不用 Cookie，只转发显式 Bearer 身份。"""
        origin = self.headers.get("Origin")
        if not origin:
            return True
        try:
            source = urlsplit(origin)
            target = urlsplit("http://" + self.headers.get("Host", ""))
            return (source.scheme == "http" and not source.username and not source.password
                    and source.hostname == target.hostname and source.port == target.port
                    and source.hostname in ("127.0.0.1", "localhost", "::1"))
        except ValueError:
            return False

    def dispatch(self):
        """入口校验路径、Origin 和长度，再选择静态响应或固定上游代理。"""
        try:
            if re.search(r"[\x00-\x20\x7f]", self.path):
                return self.error(400, "请求路径不正确")
            uri = urlsplit(self.path)
            if uri.scheme or uri.netloc or len(self.path) > 16384:
                return self.error(400, "请求路径不正确")
            path = unquote(uri.path, errors="strict")
        except (ValueError, UnicodeError):
            return self.error(400, "请求路径不正确")
        if self.command not in ("GET", "HEAD") and not self.origin_allowed():
            return self.error(403, "不允许跨站提交")
        if path.startswith("/api/"):
            return self.proxy(path[4:], uri.query)
        if self.command not in ("GET", "HEAD"):
            return self.error(405, "该资源不接受此操作")
        if path == "/assets/config.js":
            data = '/** 本地服务的 API 前缀；生产资源直接使用 Java 同源接口。 */\nexport const API_PREFIX="/api";\n'.encode()
            return self.static_bytes(data, "text/javascript; charset=utf-8")
        if path == "/":
            path = "/index.html"
        if not re.fullmatch(r"/(?:index\.html|assets/[A-Za-z0-9_./-]+)", path):
            return self.error(404, "资源不存在")
        target = (STATIC / path.lstrip("/")).resolve()
        if not target.is_relative_to(STATIC.resolve()) or not target.is_file():
            return self.error(404, "资源不存在")
        content_type = mimetypes.guess_type(str(target))[0] or "application/octet-stream"
        if target.suffix in (".js", ".css", ".html"):
            content_type += "; charset=utf-8"
        return self.static_bytes(target.read_bytes(), content_type)

    def static_bytes(self, data: bytes, content_type: str):
        self.send_response(200)
        self.security_headers()
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def proxy(self, path: str, query: str):
        """上游写请求只发送一次；SSE 解码 chunk 后立即刷新，只有完整结束才发送结束块。"""
        if not any(self.command in methods and re.fullmatch(pattern, path) for methods, pattern in ALLOWED):
            return self.error(404, "该业务接口不在代理范围内")
        if self.headers.get("Transfer-Encoding"):
            return self.error(400, "不接受流式请求正文")
        if any(len(self.headers.get_all(name) or []) > 1 for name in
               ("Authorization", "Idempotency-Key", "Content-Type", "Origin", "Host")):
            return self.error(400, "请求头存在重复字段")
        lengths = self.headers.get_all("Content-Length") or ["0"]
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,10}", lengths[0]):
            return self.error(400, "正文长度不正确")
        length = int(lengths[0])
        if length > MAX_BODY:
            return self.error(413, "请求超过大小限制")
        auth = self.headers.get("Authorization")
        if auth and not TOKEN.fullmatch(auth):
            return self.error(400, "认证头格式不正确")
        key = self.headers.get("Idempotency-Key")
        if key and not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", key):
            return self.error(400, "幂等键格式不正确")
        content_type = self.headers.get("Content-Type", "")
        if length and not (content_type.startswith("application/json") or content_type.startswith("multipart/form-data;")):
            return self.error(415, "不支持该正文类型")
        self.connection.settimeout(30)
        try:
            body = self.rfile.read(length) if length else None
        except OSError as failure:
            LOG.warning("本地正文未完整接收: method=%s type=%s", self.command, type(failure).__name__)
            return self.error(408, "请求正文未完整接收")
        if length and len(body) != length:
            return self.error(400, "正文不完整")
        target = self.server.backend
        connection = (http.client.HTTPSConnection(target.hostname, target.port,
                      timeout=self.server.upstream_timeout, context=ssl.create_default_context())
                      if target.scheme == "https" else http.client.HTTPConnection(
                          target.hostname, target.port, timeout=self.server.upstream_timeout))
        sent = False
        try:
            headers = {"Accept": self.headers.get("Accept", "application/json")}
            for name in ("Authorization", "Idempotency-Key", "Content-Type"):
                value = self.headers.get(name)
                if value:
                    headers[name] = value
            upstream_path = target.path.rstrip("/") + path + ("?" + query if query else "")
            connection.request(self.command, upstream_path, body=body, headers=headers)
            response = connection.getresponse()
            is_stream = "text/event-stream" in response.getheader("Content-Type", "")
            response_length = response.getheader("Content-Length")
            if not is_stream and response_length and int(response_length) > MAX_RESPONSE:
                return self.error(502, "后端响应超过读取限制")
            self.send_response(response.status)
            self.security_headers()
            for name in ("Content-Type", "Content-Disposition"):
                value = response.getheader(name)
                if value and "\r" not in value and "\n" not in value:
                    self.send_header(name, value)
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            sent = True
            received = 0
            while True:
                part = response.read1(65536)
                if not part:
                    break
                received += len(part)
                if not is_stream and received > MAX_RESPONSE:
                    raise ValueError("响应超过限制")
                self.wfile.write(format(len(part), "X").encode() + b"\r\n" + part + b"\r\n")
                self.wfile.flush()
            if response.length not in (None, 0):
                raise http.client.IncompleteRead(b"", response.length)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (OSError, http.client.HTTPException, ValueError) as failure:
            LOG.warning("上游观察未完成: method=%s type=%s", self.command, type(failure).__name__)
            if not sent:
                self.error(502, "暂时无法连接后端；已提交的操作请核对结果后继续")
            else:
                self.close_connection = True
        finally:
            connection.close()

    do_GET = dispatch
    do_HEAD = dispatch
    do_POST = dispatch
    do_PUT = dispatch
    do_DELETE = dispatch

    def do_OPTIONS(self):
        self.error(403, "不提供跨站代理")


def create_server(backend="http://127.0.0.1:8080", port=5173):
    """本地默认只监听回环地址，测试可用 port=0 获得独立端口。"""
    return FrontendServer(("127.0.0.1", port), backend)


def main():
    parser = argparse.ArgumentParser(description="TaxiAgent 前端本地服务，无需安装依赖")
    parser.add_argument("--port", type=int, default=5173)
    parser.add_argument("--backend", default="http://127.0.0.1:8080")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("端口必须为 1～65535")
    try:
        server = create_server(args.backend, args.port)
    except ValueError as failure:
        parser.error(str(failure))
    logging.basicConfig(level=logging.WARNING, format="%(levelname)s %(message)s")
    print("前端：http://127.0.0.1:" + str(server.server_port), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("本地前端已停止", flush=True)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
