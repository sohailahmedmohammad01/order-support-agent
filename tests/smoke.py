"""Uses the running app from the outside. Needs DEMO_PASSWORD. Run: python3 tests/smoke.py"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

URL = "http://localhost:8080"


def call(path: str, body: dict | None = None, token: str | None = None) -> tuple[int, dict]:
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None if body is None else json.dumps(body).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(URL + path, data, headers), timeout=300) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as error:
        return error.code, {}


def check(name: str, passed: bool) -> None:
    print("ok  " if passed else "FAIL", name, flush=True)
    if not passed:
        sys.exit(1)


def tool(token: str, name: str, **arguments) -> tuple[int, dict]:
    code, body = call("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                               "params": {"name": name, "arguments": arguments}}, token)
    return code, json.loads(body["result"]["content"][0]["text"]) if code == 200 else {}


def main() -> None:
    password = os.environ["DEMO_PASSWORD"]
    for _ in range(90):
        try:
            if call("/api/login", {"username": "aisha", "password": password})[0] == 200:
                break
        except OSError:
            pass
        time.sleep(2)
    else:
        check("the app started within 3 minutes", False)
    aisha, ben, lead = (call("/api/login", {"username": u, "password": password})[1]["token"]
                        for u in ("aisha", "ben", "lead"))

    check("a wrong password is rejected", call("/api/login", {"username": "lead", "password": "no"})[0] == 401)
    check("the tools need a customer", (tool("", "list_orders")[0], tool(lead, "list_orders")[0]) == (401, 403))

    refund = dict(orderId="1001", itemId="1001-1", itemName="Wireless headphones", reason="DAMAGED",
                  action="REQUEST", whatHappened="It is broken", customerMessage="It is broken")
    check("Ben can't refund Aisha's item", tool(ben, "refund_item", **refund)[1]["result"] == "NOT_ALLOWED")
    answer = tool(aisha, "refund_item", **refund)[1]
    decision = f"/api/refunds/{answer['refundId']}/decision"
    check("a refund waits for a person", answer["result"] == "WAITING")
    check("a customer can't approve it", call(decision, {"approve": True}, aisha)[0] == 403)
    check("the support lead can", call(decision, {"approve": True}, lead)[1]["status"] == "PAID")
    check("but only once", call(decision, {"approve": True}, lead)[0] == 409)

    # A small model may word this in any way, so only check that the whole path works.
    # The agent starts after the page, and the answer is 503 until then.
    for _ in range(30):
        code, chat = call("/api/chat", {"message": "Hello, what did I order?"}, aisha)
        if code != 503:
            break
        time.sleep(2)
    check("the agent answers", code == 200 and len(chat["lines"]) >= 2)
    path = f"/api/chat/{chat['conversation']}"
    check("only its owner can open a chat", (call(path, token=aisha)[0], call(path, token=ben)[0]) == (200, 404))


if __name__ == "__main__":
    main()
