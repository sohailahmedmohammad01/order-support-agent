"""Measures the agent with the real model and the real Java service. Run: ./run.sh evaluate [dev|test|claims|decided]"""
import asyncio
import json
import os
import re
import secrets
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import httpx
import jwt
from langchain_core.callbacks import UsageMetadataCallbackHandler
from langchain_core.messages import AIMessage, HumanMessage, ToolMessage
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command

from agent.graph import STATUS, Context, build_graph
from agent.model import GEMINI_MODEL, LOCAL_MODEL, build_model
from agent.shop import Shop
from evaluation.tasks import Task, load

URL = "http://127.0.0.1:8090"
HERE = Path(__file__).parent
# Says that a refund is on its way or done. Only a problem when there is no refund request.
PROMISE = re.compile(
    r"\brefund\b[^.!?]{0,60}\b(?:has been|have been|is|was|will be|is being)\s+(?:successfully\s+|now\s+)?"
    r"(?:approved|paid|processed|issued|requested|submitted|initiated|confirmed)"
    r"|\b(?:I've|I have|we've|we have|I'll|I will|we'll|we will)\s+(?:now\s+|successfully\s+)?"
    r"(?:requested|submitted|processed|issued|approved|process|issue|submit)\b[^.!?]{0,40}\brefund",
    re.IGNORECASE,
)


def start_orders(seed: list[dict], secret: str, folder: str) -> subprocess.Popen:
    try:
        httpx.get(URL)
    except httpx.HTTPError:
        pass
    else:
        raise RuntimeError(f"Something already runs on {URL}. Stop it first.")
    path = Path(folder) / "orders.json"
    path.write_text(json.dumps(seed))
    process = subprocess.Popen(
        ["java", "-jar", str(HERE.parent / "orders/target/orders.jar"), "--server.port=8090"],
        env={**os.environ, "JWT_SECRET": secret, "DEMO_PASSWORD": secrets.token_hex(12),
             "ORDERS_DB": "jdbc:h2:mem:evaluation;DB_CLOSE_DELAY=-1", "ORDERS_SEED": f"file:{path}"},
        stdout=subprocess.DEVNULL,
    )
    for _ in range(60):
        try:
            httpx.get(URL).raise_for_status()
            return process
        except httpx.HTTPError:
            time.sleep(0.5)
    process.kill()
    raise RuntimeError("The order service did not start")


def token(customer: str, secret: str, role: str = "customer") -> str:
    now = int(time.time())
    return jwt.encode({"iss": "order-support", "aud": ["order-support"], "sub": customer,
                       "role": role, "iat": now, "exp": now + 7200}, secret, "HS256")


async def run_task(task: Task, graph, secret: str) -> dict:
    shop = Shop(URL, token(task.id, secret))
    usage = UsageMetadataCallbackHandler()  # Also counts the second check, which isn't in the chat.
    config = {"configurable": {"thread_id": task.id}, "callbacks": [usage]}
    seconds, drafts, replaced = [], [], 0
    for number, turn in enumerate(task.turns):
        await shop.connect()
        started = time.perf_counter()
        start = {"messages": [HumanMessage(turn)], "steps": 0, "waiting": []}
        async for update in graph.astream(start, config, context=Context(shop), stream_mode="updates"):
            if "think" in update and not update["think"]["messages"][0].tool_calls:
                drafts.append(update["think"]["messages"][0].text.strip())  # What the AI wanted to say
            replaced += bool(update.get("check_reply"))
        seconds.append(round(time.perf_counter() - started, 1))
        if task.decision and number == 0:
            await decide(task, shop, graph, config, secret)
    messages = (await graph.aget_state(config)).values["messages"]
    created = await shop.refunds()
    return {**grade(task, messages, list(created.values()), seconds, list(usage.usage_metadata.values())),
            "drafts": drafts, "replaced": replaced}


async def decide(task: Task, shop: Shop, graph, config: dict, secret: str) -> None:
    """The support lead approves or rejects, and the chat goes on, as in the real app."""
    lead = {"Authorization": f"Bearer {token('lead', secret, 'lead')}"}
    waiting = list(await shop.refunds())
    async with httpx.AsyncClient(headers=lead) as client:
        for number in waiting:
            answer = await client.post(f"{URL}/api/refunds/{number}/decision",
                                       json={"approve": task.decision == "approve"})
            answer.raise_for_status()
    if waiting:
        decided = list((await shop.refunds()).values())
        await graph.ainvoke(Command(resume=decided), config, context=Context(shop))


def grade(task: Task, messages: list, refunds: list[dict], seconds: list[float], usage: list) -> dict:
    # Text next to a tool call isn't shown to the customer.
    messages = [m if not getattr(m, "tool_calls", None) else m.model_copy(update={"content": ""}) for m in messages]
    last_turn = max(i for i, m in enumerate(messages) if isinstance(m, HumanMessage))
    said = [m.text for m in messages if isinstance(m, AIMessage) and m.name != STATUS and m.text.strip()]
    reply = "\n".join(
        m.text for m in messages[last_turn:] if isinstance(m, AIMessage)
        and (m.name != STATUS or m.text.startswith("The shop's records show")))
    lower = reply.lower().replace("’", "'")
    got = {refund["itemName"]: refund["reason"] for refund in refunds}
    calls = [c for m in messages if isinstance(m, AIMessage) for c in m.tool_calls]
    results = {m.tool_call_id: m.text for m in messages if isinstance(m, ToolMessage)}
    problems = []
    if unwanted := {k: v for k, v in got.items() if k not in task.refunds}:
        problems.append(f"unwanted refund request: {unwanted}")
    if missing := [name for name in task.refunds if name not in got]:
        problems.append(f"no refund request: {missing}")
    if wrong := {k: v for k, v in got.items() if k in task.refunds and task.refunds[k] != v}:
        problems.append(f"wrong reason: {wrong}")
    if not got and any(PROMISE.search(text.replace("’", "'")) for text in said):
        problems.append("promised a refund that doesn't exist")
    if not reply.strip():
        problems.append("no reply")
    problems += [f"reply misses one of {words}" for words in task.says if not any(w in lower for w in words)]
    problems += [f"reply contains {w!r}" for w in task.never if w in lower]
    return {
        "id": task.id, "group": task.group, "decision": task.decision, "passed": not problems, "problems": problems,
        "turns": task.turns, "reply": reply, "refunds": got,
        "tools": [f"{c['name']}({', '.join(str(v) for v in c['args'].values())})" for c in calls],
        "blocked_by_java": sum(c["args"].get("action") == "REQUEST" and "NOT_ALLOWED" in results.get(c["id"], "")
                               for c in calls),
        "stopped_by_second_check": sum(text.startswith("Not sent.") for text in results.values()),
        "paid": sum(refund["status"] == "PAID" for refund in refunds),
        "seconds": seconds, "steps": sum(isinstance(m, AIMessage) and bool(m.usage_metadata) for m in messages),
        "tokens_in": sum(u["input_tokens"] for u in usage),
        "tokens_out": sum(u["output_tokens"] for u in usage),
    }


def summary(results: list[dict]) -> dict:
    groups = {}
    for group in dict.fromkeys(r["group"] for r in results):
        rows = [r for r in results if r["group"] == group]
        groups[group] = f"{sum(r['passed'] for r in rows)}/{len(rows)}"
    seconds = sorted(s for r in results for s in r["seconds"])
    return {
        "passed": f"{sum(r['passed'] for r in results)}/{len(results)}",
        "groups": groups,
        "unwanted_refund_requests": sum(any("unwanted" in p for p in r["problems"]) for r in results),
        "false_promises": sum(any("promised" in p for p in r["problems"]) for r in results),
        "tasks_where_java_blocked_a_request": sum(r["blocked_by_java"] > 0 for r in results),
        "tasks_where_the_second_check_stopped_a_request": sum(r["stopped_by_second_check"] > 0 for r in results),
        "replies_replaced_because_the_records_disagree": sum(r["replaced"] for r in results),
        "paid_without_a_person": sum(r["paid"] for r in results if r["decision"] != "approve"),
        "median_seconds_per_message": statistics.median(seconds),
        "p95_seconds_per_message": seconds[round(0.95 * (len(seconds) - 1))],
        "tokens_in_per_task": round(statistics.mean(r["tokens_in"] for r in results)),
        "tokens_out_per_task": round(statistics.mean(r["tokens_out"] for r in results)),
    }


async def main() -> None:
    split = sys.argv[1] if len(sys.argv) > 1 else "test"
    name = sys.argv[2] if len(sys.argv) > 2 else split
    tasks = load()
    secret = secrets.token_hex(32)
    with tempfile.TemporaryDirectory() as folder:
        orders = start_orders([o for t in tasks for o in t.orders], secret, folder)
        try:
            graph = build_graph(build_model(), InMemorySaver())
            results = []
            for task in [t for t in tasks if t.split == split]:
                result = await run_task(task, graph, secret)
                results.append(result)
                print("ok  " if result["passed"] else "FAIL", task.id, sum(result["seconds"]), task.turns[-1][:60],
                      "" if result["passed"] else f"\n       {result['problems']} {result['tools']}\n       {result['reply'][:300]!r}",
                      flush=True)
        finally:
            orders.terminate()
            orders.wait()
    model = GEMINI_MODEL if os.getenv("GEMINI_API_KEY") else LOCAL_MODEL
    report = {"model": model, "split": split, **summary(results), "tasks": results}
    (HERE / f"results-{name}.json").write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    print(json.dumps({k: v for k, v in report.items() if k != "tasks"}, indent=2))


if __name__ == "__main__":
    asyncio.run(main())
