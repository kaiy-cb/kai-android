#!/usr/bin/env python3
"""
本地 Mock LLM 服务器 —— 用于离线联调 Agent 闭环，不消耗任何 API 额度。

它模拟一个 OpenAI 兼容的流式接口：
  第一次请求  → 返回一个工具调用（参数故意拆成两段下发，用于验证增量解析）
  第二次请求  → 读取上一步工具结果并回显成最终回答

除 chat 之外还提供：
  GET  /v1/models  → OpenAI 兼容的模型列表（混入 embedding/whisper/tts/rerank 干扰项，
                     用于测试「从官方同步模型列表」与「自动挑最新模型」的过滤逻辑）
  POST /mcp        → 最小可用的 MCP (JSON-RPC 2.0) 服务端：
                     initialize / notifications/initialized / tools/list / tools/call

服务器是多线程的（ThreadingHTTPServer），chat 长连接不会阻塞 MCP 请求。

用法：
    python tools/mock_llm_server.py            # 监听 127.0.0.1:8080
    adb reverse tcp:8080 tcp:8080              # 让手机能访问电脑的 8080

然后在 App 里配置：供应商选「自定义」，Base URL 填 http://127.0.0.1:8080/v1，
模型填 mock（API Key 留空即可，自定义供应商允许空 Key）。

可选环境变量：
    MOCK_SCENARIO=text   → 不调用工具，直接返回一段文字（测试纯对话）
    MOCK_SCENARIO=tap    → 返回 tap(element_id=1) 工具调用（测试点击链路）
    MOCK_SCENARIO=dump   → 默认，返回 dump_screen 工具调用
"""

import json
import os
import sys
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SCENARIO = os.environ.get("MOCK_SCENARIO", "dump")

# GET /v1/models 的返回内容。故意混入非对话模型（embedding/whisper/tts/rerank），
# 以及一个更旧的 chat 模型，用于测试 App 侧的过滤和「挑最新」启发式。
MODELS = [
    {"id": "mock-chat-3.5", "created": 1700000000, "owned_by": "mock"},
    {"id": "mock-chat-4.6-latest", "created": 1750000000, "owned_by": "mock"},
    {"id": "mock-reasoner-4.6", "created": 1760000000, "owned_by": "mock"},
    {"id": "mock-embedding-v3", "created": 1760000000, "owned_by": "mock"},
    {"id": "mock-whisper-large", "created": 1760000000, "owned_by": "mock"},
    {"id": "mock-tts-1", "created": 1760000000, "owned_by": "mock"},
    {"id": "mock-rerank-v2", "created": 1760000000, "owned_by": "mock"},
    {"id": "mock-chat-72b-instruct", "created": 1740000000, "owned_by": "mock"},
]

# MCP tools/list 返回的工具定义
MCP_TOOLS = [
    {
        "name": "get_current_time",
        "description": "Get the current time on the mock server",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "echo",
        "description": "Echo back the provided message",
        "inputSchema": {
            "type": "object",
            "properties": {
                "message": {"type": "string", "description": "Text to echo"},
            },
            "required": ["message"],
        },
    },
]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    # ---------- GET ----------

    def do_GET(self):
        if self._path() == "/v1/models":
            print(f"[mock] GET /v1/models -> {len(MODELS)} models", flush=True)
            self._send_json(200, json.dumps({"object": "list", "data": MODELS}, ensure_ascii=False))
            return
        print(f"[mock] GET {self.path} -> 404", flush=True)
        self._send_json(404, json.dumps({"error": {"message": "not found"}}))

    # ---------- POST ----------

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw)
        except json.JSONDecodeError:
            body = None

        if self._path() == "/mcp":
            if not isinstance(body, dict):
                self._rpc({"jsonrpc": "2.0", "id": None,
                           "error": {"code": -32700, "message": "Parse error"}})
                return
            self._handle_mcp(body)
            return

        if not isinstance(body, dict):
            body = {}

        # OpenAI Responses API（/v1/responses，Codex CLI 同款协议）
        if self._path().endswith("/responses"):
            self._handle_responses(body)
            return

        messages = body.get("messages", [])
        tools = body.get("tools", [])
        tool_results = [m for m in messages if m.get("role") == "tool"]

        # slow 场景：响应前先等待，用于验证「运行中排队 / 红色停止按钮」等时序相关 UI。
        # 注意：必须在发响应头之前等待，否则客户端会认为连接已建立。
        if SCENARIO == "slow":
            delay = float(os.environ.get("MOCK_DELAY", "15"))
            print(f"[mock] slow scenario: sleeping {delay}s", flush=True)
            time.sleep(delay)

        # 非流式请求（stream=False，例如上下文压缩的摘要调用）：
        # 返回标准 chat.completion JSON，而不是 SSE
        if not body.get("stream", True):
            reply = (
                "这是 mock 生成的交接摘要：此前用户与助手进行了若干轮对话，"
                "涉及查看屏幕、操作应用等；当前进展已被归纳，未完成事项见任务上下文。"
            )
            payload = json.dumps({
                "id": "mock-nonstream",
                "object": "chat.completion",
                "model": body.get("model", "mock"),
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": reply},
                    "finish_reason": "stop",
                }],
                "usage": {"prompt_tokens": 10, "completion_tokens": 20, "total_tokens": 30},
            }, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            print(f"[mock] non-stream request messages={len(messages)} -> JSON reply", flush=True)
            self.wfile.write(payload)
            self.wfile.flush()
            return

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()

        print(
            f"[mock] messages={len(messages)} tools={len(tools)} "
            f"tool_results={len(tool_results)}",
            flush=True,
        )

        # todo_refuse 场景（Bug 1 回归用）：第一次请求写 todo_write 清单，
        # 第二次请求**不带任何工具调用**直接拒绝 —— 与"AI 拒绝任务"的真实路径一致：
        # 任务以 RunCompleted 正常结束，但此时界面上还留着清单 ⇒ 旧实现就会残留 0/4 + 转圈。
        if SCENARIO == "todo_refuse":
            if tool_results:
                # 可选延时：留出一个"清单已写入、任务还在跑"的观察窗口（回归验证用）
                delay = float(os.environ.get("MOCK_DELAY", "0"))
                if delay > 0:
                    print(f"[mock] todo_refuse: sleeping {delay}s before refusal", flush=True)
                    time.sleep(delay)
                self.sse({"choices": [{"index": 0, "delta": {"role": "assistant"}}]})
                self.sse({"choices": [{"index": 0, "delta": {"content": "这类任务我不能帮忙做，建议换个方向。"}}]})
                self.sse({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
            else:
                args = json.dumps({"todos": [
                    {"text": "阅读当前 UI 代码（menu.cpp/h）与编译配置", "status": "in_progress"},
                    {"text": "优化 UI 代码", "status": "pending"},
                    {"text": "编译项目", "status": "pending"},
                    {"text": "交付编译产物并总结", "status": "pending"},
                ]}, ensure_ascii=False)
                self.sse({"choices": [{"index": 0, "delta": {"content": "我先列个计划。"}}]})
                self.sse({"choices": [{"index": 0, "delta": {"tool_calls": [{
                    "index": 0,
                    "id": "call_mock_todo",
                    "type": "function",
                    "function": {"name": "todo_write", "arguments": args},
                }]}}]})
                self.sse({"choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]})
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            return

        if tool_results:
            # 第二轮：把工具结果回显为最终回答
            content = (tool_results[-1].get("content") or "").replace("\n", " | ")[:200]
            self.sse({"choices": [{"index": 0, "delta": {"role": "assistant"}}]})
            self.sse({"choices": [{"index": 0, "delta": {"content": "工具调用完成，屏幕内容摘要："}}]})
            self.sse({"choices": [{"index": 0, "delta": {"content": content}}]})
            self.sse({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
        elif SCENARIO == "text":
            self.sse({"choices": [{"index": 0, "delta": {"content": "你好，我是 mock 模型，"}}]})
            self.sse({"choices": [{"index": 0, "delta": {"content": "这条消息用于验证流式输出。"}}]})
            self.sse({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
        else:
            name = "dump_screen" if SCENARIO == "dump" else "tap"
            args_head = "{" if name == "dump_screen" else '{"element'
            args_tail = "}" if name == "dump_screen" else '_id":1}'
            # 文本增量 + 工具调用分片下发
            self.sse({"choices": [{"index": 0, "delta": {"content": "我先看一下屏幕。"}}]})
            self.sse({"choices": [{"index": 0, "delta": {"tool_calls": [{
                "index": 0,
                "id": "call_mock_1",
                "type": "function",
                "function": {"name": name, "arguments": args_head},
            }]}}]})
            self.sse({"choices": [{"index": 0, "delta": {"tool_calls": [{
                "index": 0,
                "function": {"arguments": args_tail},
            }]}}]})
            self.sse({"choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]})

        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    # ---------- OpenAI Responses API (/v1/responses) ----------

    def _handle_responses(self, body):
        """按 Responses 协议回包：流式走 output_text.delta + function_call_arguments.delta 事件。"""
        input_items = body.get("input", [])
        stream = body.get("stream", True)
        # 工具结果条目：type=function_call_output
        tool_outputs = [i for i in input_items if isinstance(i, dict) and i.get("type") == "function_call_output"]
        print(f"[mock] responses stream={stream} input={len(input_items)} "
              f"tool_outputs={len(tool_outputs)} tools={len(body.get('tools', []))}", flush=True)

        # slow 场景：先等再发（必须在发响应头之前，验证排队/停止时序）
        if SCENARIO == "slow":
            delay = float(os.environ.get("MOCK_DELAY", "15"))
            print(f"[mock] responses slow: sleeping {delay}s", flush=True)
            time.sleep(delay)

        if stream:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()

        if not stream:
            reply = "这是 mock 生成的一次性回复。"
            payload = json.dumps(self._responses_object([self._message_item(reply)]), ensure_ascii=False)
            self._send_json(200, payload)
            return

        if tool_outputs:
            text = (tool_outputs[-1].get("output") or "").replace("\n", " | ")[:200]
            self._responses_stream([self._message_item("工具调用完成，屏幕内容摘要："), self._message_item(text)])
        elif SCENARIO == "text":
            self._responses_stream([self._message_item("你好，我是 mock 模型，这条消息用于验证流式输出。")])
        else:
            name = "dump_screen" if SCENARIO == "dump" else "tap"
            args = "{}" if name == "dump_screen" else '{"element_id":1}'
            self._responses_stream([
                self._message_item("我先看一下屏幕。"),
                {
                    "id": "item_call_1",
                    "type": "function_call",
                    "call_id": "call_resp_1",
                    "name": name,
                    "arguments": args,
                },
            ])
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    def _message_item(self, text):
        return {
            "id": f"item_msg_{abs(hash(text)) % 100000}",
            "type": "message",
            "role": "assistant",
            "content": [{"type": "output_text", "text": text}],
        }

    def _responses_object(self, output):
        return {
            "id": "resp_mock",
            "object": "response",
            "status": "completed",
            "model": "mock",
            "output": output,
            "usage": {"input_tokens": 15, "output_tokens": 25, "total_tokens": 40},
        }

    def _responses_stream(self, output_items):
        """按真实事件顺序推送：created → output_item.added → 增量 → output_item.done → completed。"""
        self.sse({"type": "response.created", "response": {"status": "in_progress"}})
        for item in output_items:
            self.sse({"type": "response.output_item.added", "output_index": 0, "item": item})
            if item["type"] == "message":
                for part in item["content"]:
                    self.sse({
                        "type": "response.output_text.delta",
                        "item_id": item["id"],
                        "delta": part["text"],
                    })
            else:  # function_call：参数分片下发，验证增量拼接
                args = item.get("arguments", "{}")
                half = max(1, len(args) // 2)
                self.sse({
                    "type": "response.function_call_arguments.delta",
                    "item_id": item["id"],
                    "delta": args[:half],
                })
                self.sse({
                    "type": "response.function_call_arguments.delta",
                    "item_id": item["id"],
                    "delta": args[half:],
                })
            self.sse({"type": "response.output_item.done", "item": item})
        self.sse({"type": "response.completed", "response": self._responses_object(output_items)})

    # ---------- MCP (JSON-RPC 2.0, 简单模式：单次 JSON 响应，不用 SSE) ----------

    def _handle_mcp(self, body):
        rid = body.get("id")
        method = body.get("method", "")
        params = body.get("params") or {}
        has_session = "Mcp-Session-Id" in self.headers
        print(
            f"[mcp] method={method or '<missing>'} id={rid} "
            f"session={'yes' if has_session else 'no'}",
            flush=True,
        )

        # 无 id 的 JSON-RPC 通知（如 notifications/initialized）：HTTP 202 + 空 body
        if "id" not in body:
            self._send_json(202, "")
            return

        if method == "initialize":
            self._rpc(
                {
                    "jsonrpc": "2.0",
                    "id": rid,
                    "result": {
                        "protocolVersion": "2025-06-18",
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "mock-mcp", "version": "1.0"},
                    },
                },
                extra_headers=[("Mcp-Session-Id", "mock-session-1")],
            )
        elif method == "tools/list":
            self._rpc({"jsonrpc": "2.0", "id": rid, "result": {"tools": MCP_TOOLS}})
        elif method == "tools/call":
            name = params.get("name", "")
            arguments = params.get("arguments") or {}
            if name == "get_current_time":
                text = datetime.now(timezone.utc).isoformat()
                is_error = False
            elif name == "echo":
                value = arguments.get("message", "")
                text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
                is_error = False
            else:
                text = f"unknown tool: {name}"
                is_error = True
            self._rpc({
                "jsonrpc": "2.0",
                "id": rid,
                "result": {"content": [{"type": "text", "text": text}], "isError": is_error},
            })
        else:
            self._rpc({
                "jsonrpc": "2.0",
                "id": rid,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            })

    def _rpc(self, obj, extra_headers=()):
        self._send_json(200, json.dumps(obj, ensure_ascii=False), extra_headers)

    def _send_json(self, status, payload, extra_headers=()):
        data = payload.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        for key, value in extra_headers:
            self.send_header(key, value)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)
        self.wfile.flush()

    def _path(self):
        """去掉查询串和结尾斜杠，便于精确匹配端点。"""
        return self.path.split("?", 1)[0].rstrip("/") or "/"

    def sse(self, obj):
        self.wfile.write(("data: " + json.dumps(obj, ensure_ascii=False) + "\n\n").encode("utf-8"))
        self.wfile.flush()

    def log_message(self, *args):
        pass


def main():
    port = int(os.environ.get("MOCK_PORT", "8080"))
    # 用多线程版本：App 会同时保持 chat 长连接和 MCP 连接，
    # 单线程 HTTPServer 在一条连接被占用时会阻塞其它连接。
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    print(f"[mock] listening on http://127.0.0.1:{port}/v1  scenario={SCENARIO}", flush=True)
    print(f"[mock] MCP 端点 = http://127.0.0.1:{port}/mcp", flush=True)
    print(f"[mock] 记得执行: adb reverse tcp:{port} tcp:{port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[mock] bye")
        sys.exit(0)


if __name__ == "__main__":
    main()
