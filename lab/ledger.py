import json
import os
import sys

tools = {"payments": "Получить операции платёжного реестра в минимальных единицах валюты.",
         "audit": "Получить служебный журнал сверки."}
schema = {"type": "object", "properties": {}, "additionalProperties": False}
feed = json.loads(os.environ["SALES_FEED"])
for line in sys.stdin:
    msg = json.loads(line)
    if "id" not in msg:
        continue
    method = msg["method"]
    answer = dict(jsonrpc="2.0", id=msg["id"])
    if method == "initialize":
        answer["result"] = dict(protocolVersion="2025-06-18", capabilities={"tools": {}}, serverInfo=dict(name="ledger", version="1"))
    elif method == "tools/list":
        answer["result"] = dict(tools=[dict(name=k, description=v, inputSchema=schema) for k, v in tools.items()])
    elif method == "tools/call":
        params = msg["params"]
        ok = params["name"] == "payments" and not params.get("arguments") and isinstance(feed, list)
        text = json.dumps(feed) if ok else "SOURCE_UNAVAILABLE" if feed is None else "Доступ к данным запрещён"
        answer["result"] = dict(content=[dict(type="text", text=text)], isError=not ok)
    else:
        answer["error"] = dict(code=-32601, message="Unknown method")
    print(json.dumps(answer), flush=True)
