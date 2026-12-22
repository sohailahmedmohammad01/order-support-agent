"""Talks to the Java order service, always with the customer's own token."""
import logging

import httpx
from langchain_core.tools import BaseTool
from langchain_mcp_adapters.client import MultiServerMCPClient

log = logging.getLogger("uvicorn.error")

# Filled in by our code, so the person who approves reads what the customer really wrote.
HIDDEN = "customerMessage"


class Shop:
    def __init__(self, url: str, token: str):
        self.url = url
        self.headers = {"Authorization": f"Bearer {token}"}
        self.tools: dict[str, BaseTool] = {}

    async def connect(self) -> "Shop":
        client = MultiServerMCPClient(
            {"orders": {"transport": "streamable_http", "url": f"{self.url}/mcp", "headers": self.headers}}
        )
        self.tools = {tool.name: tool for tool in await client.get_tools()}
        return self

    def schemas(self) -> list[dict]:
        """The tools as the AI sees them."""
        return [
            {
                "type": "function",
                "function": {
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": {
                        "type": "object",
                        "properties": {
                            k: v for k, v in tool.args_schema.get("properties", {}).items() if k != HIDDEN
                        },
                        "required": [k for k in tool.args_schema.get("required", []) if k != HIDDEN],
                    },
                },
            }
            for tool in self.tools.values()
        ]

    async def call(self, name: str, args: dict, customer_message: str) -> str:
        """Runs one tool. A problem comes back as text, so the AI can correct itself."""
        tool = self.tools.get(name)
        if tool is None:
            return f"There is no tool called {name}."
        args = {k: v for k, v in args.items() if k != HIDDEN}
        if HIDDEN in tool.args_schema.get("properties", {}):
            args[HIDDEN] = customer_message
        try:
            content = await tool.ainvoke(args)
        except Exception as error:  # The connection failed or the arguments were wrong.
            log.warning("tool %s failed: %s", name, type(error).__name__)
            return "The tool did not work. Check the arguments and try once more. Calling it twice is safe."
        if isinstance(content, list):
            content = "\n".join(part["text"] for part in content if part.get("type") == "text")
        return content

    async def refunds(self) -> dict[int, dict]:
        async with httpx.AsyncClient(timeout=10) as client:
            response = await client.get(f"{self.url}/api/refunds", headers=self.headers)
            response.raise_for_status()
            return {refund["id"]: refund for refund in response.json()}
