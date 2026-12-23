"""TLS mock OpenAI-compatible LLM server with connection diagnostics."""
import contextlib
import json
import os
import ssl
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG = "C:/Users/12196/.pi/mock_llm.log"
CERT = "C:/Users/12196/.pi/ck-test-ca/default.crt"
KEY = "C:/Users/12196/.pi/ck-test-ca/default.key"


def log(msg):
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(f"{time.strftime('%H:%M:%S')} {msg}\n")
    except OSError as exc:  # 日志写入失败不应影响服务
        sys.stderr.write(f"log write failed: {exc!r}\n")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _send(self, code, body: bytes, ctype="application/json", headers=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _chat(self):
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        raw = self.rfile.read(n) if n else b""
        key = (self.headers.get("Authorization") or "").removeprefix("Bearer ").strip()
        log(f"REQ key={key!r} len={n} body={raw[:250]!r}")
        try:
            req = json.loads(raw) if raw else {}
        except Exception:
            req = {}
        msgs = req.get("messages") or []
        has_tool_result = any(m.get("role") == "tool" for m in msgs)
        model = str(req.get("model", ""))
        wants_tools = bool(req.get("tools"))

        # R09：模型维度的分项行为（优先级高于 key）
        if model == "unknown-model-x":
            log("model unknown-model-x -> 404 model_not_found")
            self._send(404, json.dumps({"error": {"message": "The model does not exist",
                                                  "type": "invalid_request_error",
                                                  "code": "model_not_found"}}).encode())
            return
        if model == "no-tool-support" and wants_tools:
            log("model no-tool-support -> 200 content only (ignores tools)")
            self._send(200, json.dumps({"id": "c", "object": "chat.completion", "created": 5,
                                        "model": model,
                                        "choices": [{"index": 0, "finish_reason": "stop",
                                                     "message": {"role": "assistant",
                                                                 "content": "我不支持工具调用。"}}],
                                        "usage": {"prompt_tokens": 6, "completion_tokens": 5,
                                                  "total_tokens": 11}}).encode())
            return

        if key == "sk-ok":
            if not has_tool_result:
                body = {"id": "c1", "object": "chat.completion", "created": 1, "model": req.get("model", "mock"),
                        "choices": [{"index": 0, "finish_reason": "tool_calls",
                                     "message": {"role": "assistant", "content": "",
                                                 "tool_calls": [{"id": "call_1", "type": "function",
                                                                 "function": {"name": "get_weather",
                                                                              "arguments": "{\"city\": \"北京\"}"}}]}}],
                        "usage": {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20}}
            else:
                body = {"id": "c2", "object": "chat.completion", "created": 2, "model": req.get("model", "mock"),
                        "choices": [{"index": 0, "finish_reason": "stop",
                                     "message": {"role": "assistant", "content": "北京今天晴，25 度。"}}],
                        "usage": {"prompt_tokens": 30, "completion_tokens": 10, "total_tokens": 40}}
            self._send(200, json.dumps(body).encode())
        elif key == "sk-slow":
            log("sk-slow sleeping 120s")
            time.sleep(120)
            self._send(200, json.dumps({"id": "c", "object": "chat.completion", "created": 3, "model": "mock",
                                        "choices": [{"index": 0, "finish_reason": "stop",
                                                     "message": {"role": "assistant", "content": "慢回复"}}],
                                        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}).encode())
        elif key == "sk-limit":
            log("sk-limit -> 429")
            self._send(429, json.dumps({"error": {"message": "Rate limit reached", "type": "rate_limit_error",
                                                  "code": "rate_limit"}}).encode(), headers={"Retry-After": "2"})
        elif key == "sk-quota":
            log("sk-quota -> 402")
            self._send(402, json.dumps({"error": {"message": "Insufficient Balance: quota exceeded",
                                                  "type": "insufficient_quota", "code": "insufficient_quota"}}).encode())
        elif key == "sk-malformed":
            log("sk-malformed -> bad json")
            self._send(200, b'{"choices":[{"message":{"role":"assistant","content":"x"}}')
        elif key == "sk-empty":
            log("sk-empty -> null content")
            self._send(200, json.dumps({"id": "c", "object": "chat.completion", "created": 4, "model": "mock",
                                        "choices": [{"index": 0, "finish_reason": "stop",
                                                     "message": {"role": "assistant", "content": None}}],
                                        "usage": {"prompt_tokens": 5, "completion_tokens": 0, "total_tokens": 5}}).encode())
        elif key == "sk-http500":
            log("sk-http500")
            self._send(500, json.dumps({"error": {"message": "boom", "type": "server_error"}}).encode())
        else:
            log(f"unknown key {key!r} -> 401")
            self._send(401, json.dumps({"error": {"message": "Incorrect API key", "type": "invalid_request_error",
                                                  "code": "invalid_api_key"}}).encode())

    def do_POST(self):
        try:
            if self.path.rstrip("/").endswith("chat/completions"):
                self._chat()
            else:
                self._send(404, b'{"error":{"message":"not found"}}')
        except Exception as e:
            log(f"handler error: {e!r}")

    def do_GET(self):
        if self.path == "/healthz":
            self._send(200, b"ok", ctype="text/plain")
        else:
            self._send(404, b"nf", ctype="text/plain")

    def log_message(self, format, *args):  # noqa: A002 - 匹配基类签名
        pass


class TLSServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, addr, handler, ctx):
        self.ctx = ctx
        super().__init__(addr, handler)

    def get_request(self):
        sock, addr = self.socket.accept()
        log(f"TCP accept from {addr}")
        try:
            wrapped = self.ctx.wrap_socket(sock, server_side=True)
            log(f"TLS handshake OK, cipher={wrapped.cipher()[0]}")
            return wrapped, addr
        except Exception as e:
            log(f"TLS handshake FAILED from {addr}: {e!r}")
            with contextlib.suppress(OSError):
                sock.close()
            raise

    def handle_error(self, request, client_address):
        log(f"handler error for {client_address}: {sys.exc_info()[1]!r}")


if __name__ == "__main__":
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(CERT, KEY)
    # 仅测试装置：绑定全部接口以便模拟器/adb reverse 访问，非生产服务。
    bind_host = os.environ.get("CK_MOCK_HOST", "0.0.0.0")  # noqa: S104
    srv = TLSServer((bind_host, 8888), Handler, ctx)
    log(f"TLS mock up 0.0.0.0:8888 cert={CERT}")
    srv.serve_forever()
