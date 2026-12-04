"""真实浏览器验收入口：标准库启动隔离 HTTP 后端及 Chrome/Edge 专用资料，通过 CDP 检查四角色页面并保存截图。"""
from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import logging
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from urllib.parse import urlsplit
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from frontend.server import create_server
from frontend.tests.fixture_backend import PASSWORD, start_fixture


class Cdp:
    """仅连接本次专用浏览器的回环 WebSocket，按 RFC 6455 掩码帧发送 CDP 请求。"""
    def __init__(self, url):
        parsed = urlsplit(url)
        if parsed.scheme != "ws" or parsed.hostname not in ("127.0.0.1", "localhost", "::1"):
            raise ValueError("验收只能连接本地专用浏览器")
        self.socket = socket.create_connection((parsed.hostname, parsed.port), timeout=30)
        key = base64.b64encode(uuid.uuid4().bytes).decode()
        request = ("GET "+parsed.path+" HTTP/1.1\r\nHost: "+parsed.netloc
                   +"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "+key+"\r\n\r\n")
        self.socket.sendall(request.encode())
        header = b""
        while b"\r\n\r\n" not in header:
            part = self.socket.recv(4096)
            if not part:
                raise EOFError("浏览器握手连接已结束")
            header += part
            if len(header) > 16384:
                raise RuntimeError("浏览器握手头部过长")
        raw, self.buffer = header.split(b"\r\n\r\n", 1)
        accept = base64.b64encode(hashlib.sha1((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest())
        if b" 101 " not in raw.split(b"\r\n", 1)[0] or accept not in raw:
            raise RuntimeError("浏览器 WebSocket 握手失败")
        self.serial = 0
        self.errors = []

    def exact(self, size):
        while len(self.buffer) < size:
            part = self.socket.recv(max(4096, size-len(self.buffer)))
            if not part:
                raise EOFError("浏览器连接已结束")
            self.buffer += part
        value, self.buffer = self.buffer[:size], self.buffer[size:]
        return value

    def send(self, data, opcode=1):
        mask = uuid.uuid4().bytes[:4]
        length = len(data)
        header = bytes([0x80 | opcode])
        header += bytes([0x80 | length]) if length < 126 else bytes([0x80 | 126])+struct.pack("!H", length) if length < 65536 else bytes([0x80 | 127])+struct.pack("!Q", length)
        self.socket.sendall(header+mask+bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def receive(self):
        """合并文本续帧，响应截图同样通过普通 JSON 文本返回。"""
        content = b""
        while True:
            first, second = self.exact(2)
            opcode, length = first & 15, second & 127
            if length == 126:
                length = struct.unpack("!H", self.exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self.exact(8))[0]
            if length > 16 * 1024 * 1024:
                raise RuntimeError("浏览器帧超过读取限制")
            mask = self.exact(4) if second & 128 else None
            payload = self.exact(length)
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 8:
                raise EOFError("浏览器主动关闭连接")
            if opcode == 9:
                self.send(payload, 10)
                continue
            if opcode in (0, 1):
                content += payload
                if first & 128:
                    return json.loads(content)

    def call(self, method, params=None):
        self.serial += 1
        id = self.serial
        self.send(json.dumps({"id": id, "method": method, "params": params or {}}).encode())
        while True:
            response = self.receive()
            if response.get("method") == "Runtime.exceptionThrown":
                self.errors.append(response["params"]["exceptionDetails"].get("text", "JavaScript 异常"))
            if response.get("id") == id:
                if "error" in response:
                    raise RuntimeError("浏览器命令失败："+response["error"]["message"])
                return response.get("result", {})

    def evaluate(self, expression):
        result = self.call("Runtime.evaluate", {"expression": expression, "returnByValue": True, "awaitPromise": True})
        if result.get("exceptionDetails"):
            detail=result["exceptionDetails"]
            description=detail.get("exception",{}).get("description",detail.get("text","页面脚本异常"))
            raise AssertionError(description.splitlines()[0])
        return result.get("result", {}).get("value")

    def wait(self, expression, timeout=15):
        deadline = time.monotonic()+timeout
        while time.monotonic() < deadline:
            if self.evaluate(expression):
                return
            time.sleep(0.1)
        raise AssertionError("页面未达到预期状态："+expression)

    def click(self, label, scope="document"):
        self.wait("(()=>{const root="+scope+";return !!root&&Array.from(root.querySelectorAll('button')).some(b=>b.textContent==="+json.dumps(label)+"&&!b.disabled);})()")
        self.evaluate("(()=>{const b=Array.from("+scope+".querySelectorAll('button')).find(b=>b.textContent==="+json.dumps(label)+"&&!b.disabled);if(!b)throw Error('未找到按钮');b.click();})()")

    def click_visible(self, label, scope="document"):
        """核对控件在视口中且未被遮挡，再发送真实鼠标事件，不能靠脚本点击屏幕外按钮通过验收。"""
        lookup = "Array.from(root.querySelectorAll('button')).find(b=>b.textContent==="+json.dumps(label)+"&&!b.disabled)"
        self.wait("(()=>{const root="+scope+";return !!root&&!!("+lookup+");})()")
        self.evaluate("(()=>{const root="+scope+",b="+lookup+";b.scrollIntoView({block:'nearest',inline:'nearest'});})()")
        self.wait("(()=>{const root="+scope+";if(!root)return false;const b="+lookup+";if(!b)return false;const r=b.getBoundingClientRect(),hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);return r.width>0&&r.height>0&&r.top>=0&&r.left>=0&&r.bottom<=innerHeight&&r.right<=innerWidth&&(hit===b||b.contains(hit));})()")
        point = self.evaluate("(()=>{const root="+scope+",r=("+lookup+").getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2};})()")
        self.call("Input.dispatchMouseEvent", {"type": "mouseMoved", **point})
        self.call("Input.dispatchMouseEvent", {"type": "mousePressed", "button": "left", "clickCount": 1, **point})
        self.call("Input.dispatchMouseEvent", {"type": "mouseReleased", "button": "left", "clickCount": 1, **point})

    def fill(self, name, value, scope="document"):
        selector = '[name="'+name+'"]'
        self.evaluate("(()=>{const i="+scope+".querySelector("+json.dumps(selector)+");if(!i)throw Error('未找到控件');i.value="+json.dumps(value)+";i.dispatchEvent(new Event('input',{bubbles:true}));i.dispatchEvent(new Event('change',{bubbles:true}));})()")

    def screenshot(self, path):
        path.write_bytes(base64.b64decode(self.call("Page.captureScreenshot", {"format": "png"})["data"]))


def native_path(path, windows):
    if not windows:
        return str(path)
    return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()


def browser_binary(value):
    if value:
        if Path(value).is_file():
            return value
        raise ValueError("指定的浏览器文件不存在")
    for name in ("google-chrome", "chromium", "chromium-browser"):
        if found := shutil.which(name):
            return found
    for path in ("/mnt/c/Program Files/Google/Chrome/Application/chrome.exe",
                 "/mnt/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"):
        if Path(path).is_file():
            return path
    raise ValueError("需要已安装的 Chrome / Chromium / Edge，可用 --chrome 指定路径")


def debug_page(profile, process):
    """校验 DevToolsActivePort 的浏览器身份，防止误连其他已打开的浏览器。"""
    deadline = time.monotonic()+15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("专用浏览器未能启动，查看验收目录中的 chrome.log")
        active = profile / "DevToolsActivePort"
        if active.is_file():
            lines = active.read_text().splitlines()
            if len(lines) >= 2:
                port = int(lines[0])
                connection = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    connection.request("GET", "/json/version")
                    version = json.loads(connection.getresponse().read())
                    if urlsplit(version["webSocketDebuggerUrl"]).path != lines[1]:
                        raise RuntimeError("调试端口不属于本次专用浏览器")
                    connection.request("GET", "/json/list")
                    pages = json.loads(connection.getresponse().read())
                    return port, next(p["webSocketDebuggerUrl"] for p in pages if p["type"] == "page")
                finally:
                    connection.close()
        time.sleep(0.1)
    raise RuntimeError("浏览器调试端口未就绪")


def run_smoke(cdp, url, output):
    """只操作隔离的内存后端，截图与日志不包含生产账号。"""
    cdp.call("Page.enable")
    cdp.call("Runtime.enable")
    cdp.call("Emulation.setDeviceMetricsOverride", {"width": 1440, "height": 1000, "deviceScaleFactor": 1, "mobile": False})
    cdp.call("Page.navigate", {"url": url})
    checks = []
    for role, page in (("USER", "chat"), ("ADMIN", "knowledge"), ("SUPPORT", "tickets"), ("DRIVER", "driver")):
        cdp.wait("!!document.querySelector('[name=login]')")
        cdp.fill("login", "fixture")
        cdp.fill("password", PASSWORD)
        cdp.fill("role", role)
        cdp.click("登录")
        cdp.wait("!!document.querySelector('.nav-list')")
        cdp.evaluate("location.hash="+json.dumps("/"+page))
        cdp.wait("document.querySelector('.nav-link.active')?.getAttribute('href')==="+json.dumps("#/"+page))
        cdp.wait("!document.querySelector('.loading')")
        if role == "USER":
            cdp.fill("prompt", "我想打车")
            cdp.click("发送消息 ↑")
            cdp.wait("Array.from(document.querySelectorAll('.current-draft button')).some(b=>b.textContent==='查看并确认'&&!b.disabled)")
            cdp.click_visible("查看并确认", "document.querySelector('.current-draft')")
            cdp.wait("document.querySelector('dialog[open] .draft-footer')!==null")
            cdp.screenshot(output / "user-quote-desktop.png")
            cdp.evaluate("document.querySelector('dialog[open]').close()")
            cdp.fill("prompt", "那边天气怎样")
            cdp.click("发送消息 ↑")
            cdp.wait("document.querySelector('.chat-scroll').textContent.includes('北京今天晴')")
            cdp.wait("Array.from(document.querySelectorAll('.current-draft button')).some(b=>b.textContent==='查看并确认'&&!b.disabled)")
            cdp.click_visible("查看并确认", "document.querySelector('.current-draft')")
            for height in (844, 568):
                cdp.call("Emulation.setDeviceMetricsOverride", {"width": 390, "height": height, "deviceScaleFactor": 1, "mobile": True})
                time.sleep(0.25)
                visible = cdp.evaluate("(()=>{const footer=document.querySelector('dialog[open] .draft-footer');return !!footer&&Array.from(footer.querySelectorAll('button')).every(b=>{const r=b.getBoundingClientRect();return r.top>=0&&r.bottom<=innerHeight&&r.left>=0&&r.right<=innerWidth;})&&document.documentElement.scrollWidth<=innerWidth;})()")
                if not visible:
                    raise AssertionError("报价弹窗操作区在手机尺寸中不可见")
                if height == 568 and not cdp.evaluate("(()=>{const d=document.querySelector('dialog[open] .draft-details');return d.scrollHeight>d.clientHeight;})()"):
                    raise AssertionError("小屏报价应只滚动详情，底部操作保持可见")
                cdp.screenshot(output / ("user-quote-mobile-"+str(height)+".png"))
            cdp.click_visible("确认下单", "document.querySelector('dialog[open] .draft-footer')")
            cdp.wait("document.querySelector('.chat-scroll').textContent.includes('订单已创建')")
            cdp.wait("document.querySelector('.current-draft')===null")
            cdp.call("Emulation.setDeviceMetricsOverride", {"width": 1440, "height": 1000, "deviceScaleFactor": 1, "mobile": False})
            cdp.click_visible("查看历史报价", "document.querySelector('.quote-card')")
            cdp.wait("Array.from(document.querySelectorAll('dialog[open] .draft-footer button')).filter(b=>b.textContent==='确认下单').every(b=>b.disabled)")
            cdp.evaluate("document.querySelector('dialog[open]').close()")
            checks.append("普通用户：顶部草稿、天气切换、桌面与手机可见操作、鼠标确认与历史报价失效")
        elif role == "ADMIN":
            cdp.wait("document.querySelector('table')?.textContent.includes('运营服务手册')")
            cdp.click("上传原始文档")
            cdp.evaluate("(()=>{const t=new DataTransfer();t.items.add(new File(['# 验收手册\\n\\n出行规则。'],'验收手册.md',{type:'text/markdown'}));document.querySelector('dialog [name=file]').files=t.files;})()")
            cdp.click("上传文档", "document.querySelector('dialog[open]')")
            cdp.wait("document.querySelector('table')?.textContent.includes('验收手册')")
            cdp.click("检索验证")
            cdp.fill("question", "取消规则")
            cdp.click("检索知识库")
            cdp.wait("document.querySelector('.search-evidence')!==null")
            if cdp.evaluate("typeof window.__fixture_xss!=='undefined'"):
                raise AssertionError("检索正文被执行成脚本")
            checks.append("管理员：原文上传、构建列表与安全检索展示")
        elif role == "SUPPORT":
            cdp.wait("document.querySelector('table')!==null")
            cdp.click("查看工单")
            cdp.click("认领工单")
            cdp.click("确认", "document.querySelector('dialog[open]:last-of-type')")
            cdp.wait("Array.from(document.querySelectorAll('dialog button')).some(b=>b.textContent==='回复 / 处理')")
            cdp.click("回复 / 处理")
            scope = "document.querySelector('dialog[open]:last-of-type')"
            cdp.fill("content", "已为你核对费用。", scope)
            cdp.fill("actionType", "RESOLVE", scope)
            cdp.click("提交处理", scope)
            cdp.wait("document.querySelector('dialog')?.textContent.includes('已为你核对费用')")
            checks.append("客服：认领、处理人与结单状态")
        else:
            cdp.fill("lng", "116.38")
            cdp.fill("lat", "39.86")
            cdp.click("上线 / 更新位置")
            cdp.wait("document.querySelector('.location-card').textContent.includes('你已在线')")
            cdp.wait("Array.from(document.querySelectorAll('button')).some(b=>b.textContent==='接单')")
            cdp.click("接单")
            cdp.click("确认", "document.querySelector('dialog[open]')")
            cdp.wait("Array.from(document.querySelectorAll('button')).some(b=>b.textContent==='已到达上车点')")
            checks.append("司机：上线位置、附近订单与接单")
        cdp.screenshot(output / (role.lower()+"-desktop.png"))
        for _ in range(4):
            if not cdp.evaluate("document.querySelector('dialog[open]')!==null"):
                break
            cdp.evaluate("document.querySelector('dialog[open]').close()")
        cdp.call("Emulation.setDeviceMetricsOverride", {"width": 390, "height": 844, "deviceScaleFactor": 1, "mobile": True})
        time.sleep(0.2)
        if cdp.evaluate("document.documentElement.scrollWidth>window.innerWidth"):
            raise AssertionError(role+" 手机布局存在页面横向溢出")
        cdp.screenshot(output / (role.lower()+"-mobile.png"))
        cdp.call("Emulation.setDeviceMetricsOverride", {"width": 1440, "height": 1000, "deviceScaleFactor": 1, "mobile": False})
        cdp.click("退出")
        cdp.wait("!!document.querySelector('[name=login]')")
    if cdp.errors:
        raise AssertionError("浏览器出现未捕获异常："+", ".join(cdp.errors))
    return checks


def main():
    parser = argparse.ArgumentParser(description="隔离 HTTP 与真实浏览器验收，无需安装 Python 包")
    parser.add_argument("--chrome", help="已安装的 Chrome/Chromium/Edge 可执行文件")
    args = parser.parse_args()
    backend = front = process = cdp = None
    output = ROOT / ".frontend-preview" / ("browser-"+uuid.uuid4().hex[:8])
    try:
        binary = browser_binary(args.chrome)
        backend, backend_thread = start_fixture()
        front = create_server("http://127.0.0.1:"+str(backend.server_port), 0)
        front_thread = threading.Thread(target=front.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        front_thread.start()
        profile = output / "profile"
        profile.mkdir(parents=True)
        windows = binary.lower().endswith(".exe")
        with (output / "chrome.log").open("wb") as log:
            process = subprocess.Popen([binary, "--headless=new", "--disable-gpu", "--no-first-run",
                                        "--no-default-browser-check", "--disable-background-networking",
                                        "--disable-extensions", "--disable-component-update", "--disable-sync",
                                        "--remote-debugging-port=0", "--remote-debugging-address=127.0.0.1",
                                        "--user-data-dir="+native_path(profile, windows), "about:blank"],
                                       stdout=subprocess.DEVNULL, stderr=log)
            _, page = debug_page(profile, process)
            cdp = Cdp(page)
            checks = run_smoke(cdp, "http://127.0.0.1:"+str(front.server_port), output)
            (output / "report.json").write_text(json.dumps({"checks": checks, "api": "隔离内存后端", "screenshots": sorted(p.name for p in output.glob("*.png"))}, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
            print("浏览器验收通过，截图与记录："+str(output))
    except PermissionError:
        print("当前环境禁止本地网络套接字，真实 HTTP/浏览器验收未运行。", file=sys.stderr)
        return 2
    except (OSError, ValueError, RuntimeError, AssertionError, StopIteration, EOFError) as failure:
        if cdp:
            try:
                output.mkdir(parents=True, exist_ok=True)
                state = cdp.evaluate("({title:document.title,hash:location.hash,text:document.body.innerText,errors:Array.from(document.querySelectorAll('.form-error,.notice.error')).map(n=>n.textContent)})")
                state["runtime_errors"] = cdp.errors
                (output / "failure.json").write_text(json.dumps(state, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
                cdp.screenshot(output / "failure.png")
            except (OSError, EOFError, RuntimeError, AssertionError) as capture_failure:
                logging.getLogger("taxiagent.browser-test").warning("验收失败诊断无法保存: type=%s", type(capture_failure).__name__)
        print("浏览器验收未通过："+str(failure), file=sys.stderr)
        return 1
    finally:
        if cdp:
            try:
                cdp.call("Browser.close")
            except (OSError, EOFError) as failure:
                logging.getLogger("taxiagent.browser-test").debug("专用浏览器连接已结束，继续清理: type=%s", type(failure).__name__)
            cdp.socket.close()
        if process:
            try:
                process.wait(5)
            except subprocess.TimeoutExpired:
                process.terminate()
        for server in (front, backend):
            if server:
                server.shutdown()
                server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
