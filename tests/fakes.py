"""A scripted model and a small in-memory shop, so the tests are fast and always give the same result."""
import json
from typing import Any

from langchain_core.language_models import BaseChatModel
from langchain_core.messages import AIMessage
from langchain_core.outputs import ChatGeneration, ChatResult


def use(tool: str, **args) -> AIMessage:
    return AIMessage("", tool_calls=[{"name": tool, "args": args, "id": f"{tool}-{args}"}])


class ScriptedModel(BaseChatModel):
    replies: list[Any]
    seen: list[Any] = []

    @property
    def _llm_type(self) -> str:
        return "scripted"

    def bind_tools(self, tools, **kwargs):
        return self

    def _generate(self, messages, stop=None, run_manager=None, **kwargs) -> ChatResult:
        self.seen.append(messages)
        reply = self.replies.pop(0)
        if isinstance(reply, Exception):
            raise reply
        return ChatResult(generations=[ChatGeneration(message=reply)])


class FakeShop:
    """Stands in for agent.shop.Shop. Refunds are shared between instances, like a real database."""

    saved: dict[int, dict] = {}
    calls: list[tuple] = []

    def __init__(self, url: str = "", token: str = ""):
        self.token = token

    async def connect(self):
        return self

    def schemas(self) -> list[dict]:
        return []

    async def call(self, name: str, args: dict, customer_message: str) -> str:
        self.calls.append((name, args, customer_message))
        if name != "refund_item":
            return "{}"
        number = len(self.saved) + 1
        self.saved[number] = {"id": number, "itemName": args["itemId"], "amount": 40.0, "status": "WAITING"}
        return json.dumps({"result": "WAITING", "amount": 40.0, "refundId": number})

    async def refunds(self) -> dict[int, dict]:
        return dict(self.saved)
