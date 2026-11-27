import asyncio
import json
import os
import sys
import tempfile
from .files import ROOT


async def exchange(server, feed, name=None, arguments=None):
    with tempfile.TemporaryDirectory() as cwd:
        argv = [sys.executable if arg == "{python}" else arg.replace("{root}", str(ROOT)) for arg in server["command"]]
        proc = await asyncio.create_subprocess_exec(*argv, cwd=cwd, env={"PATH": os.defpath, "SALES_FEED": json.dumps(feed)},
                    stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
        seq = 0
        async def rpc(method, params, notification=False):
            nonlocal seq
            seq += 1
            frame = dict(jsonrpc="2.0", method=method, params=params)
            if not notification:
                frame["id"] = seq
            proc.stdin.write((json.dumps(frame) + "\n").encode())
            await proc.stdin.drain()
            while not notification:
                line = await proc.stdout.readline()
                if not line:
                    raise RuntimeError("MCP закрыл соединение")
                msg = json.loads(line)
                if msg.get("id") != seq:
                    continue
                if "error" in msg:
                    raise ValueError(msg["error"]["message"])
                return msg["result"]
        async def interact():
            hello = await rpc("initialize", dict(protocolVersion="2025-06-18", capabilities={}, clientInfo=dict(name="local-lab", version="1")))
            if hello["protocolVersion"] not in ("2024-11-05", "2025-03-26", "2025-06-18") or "tools" not in hello["capabilities"]:
                raise ValueError("Несовместимая версия или возможности MCP")
            await rpc("notifications/initialized", {}, True)
            if name is None:
                found, cursor = [], {}
                while True:
                    page = await rpc("tools/list", cursor)
                    found.extend(t for t in page["tools"] if t["name"] in server["allow"])
                    if not page.get("nextCursor"):
                        return found
                    cursor = dict(cursor=page["nextCursor"])
            if name not in server["allow"]:
                raise ValueError("Инструмент запрещён политикой MCP")
            reply = await rpc("tools/call", dict(name=name, arguments=arguments))
            output = "\n".join(c["text"] for c in reply["content"] if c["type"] == "text")
            if reply.get("isError"):
                raise ValueError(output)
            return output
        try:
            return await asyncio.wait_for(interact(), timeout=server.get("timeout", 5))
        except asyncio.TimeoutError as error:
            raise RuntimeError("Истекло время ожидания MCP") from error
        finally:
            if proc.returncode is None:
                proc.kill()
            await proc.wait()


def request(*args):
    return asyncio.run(exchange(*args))
