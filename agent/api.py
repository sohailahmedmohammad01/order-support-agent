"""HTTP service. It trusts only a signed customer token, never a name in the request."""
import asyncio
import logging
import os
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Annotated, Literal
from weakref import WeakValueDictionary

import jwt
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from langchain_core.messages import AIMessage, HumanMessage
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langgraph.types import Command
from pydantic import BaseModel, Field

from agent.graph import STATUS, Context, build_graph
from agent.model import build_model
from agent.shop import Shop

ISSUER = AUDIENCE = "order-support"
MAX_MESSAGES = 12  # Keeps a chat inside what a small model can read at once.
log = logging.getLogger("uvicorn.error")


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.secret = os.getenv("JWT_SECRET", "")
    if len(app.state.secret) < 32:
        raise RuntimeError("Set JWT_SECRET to at least 32 characters")
    app.state.orders_url = os.getenv("ORDERS_URL", "http://127.0.0.1:8080")
    app.state.locks = WeakValueDictionary()
    path = Path(os.getenv("CHATS_DB", "data/chats.db"))
    path.parent.mkdir(parents=True, exist_ok=True)
    async with AsyncSqliteSaver.from_conn_string(str(path)) as saver:
        app.state.graph = build_graph(getattr(app.state, "model", None) or build_model(), saver)
        yield


app = FastAPI(title="Order support agent", lifespan=lifespan)


class Message(BaseModel):
    conversation: uuid.UUID | None = None
    message: str = Field(min_length=1, max_length=1000)


class Line(BaseModel):
    sender: Literal["customer", "agent", "status"] = Field(serialization_alias="from")
    text: str


class Conversation(BaseModel):
    conversation: uuid.UUID
    waiting: bool
    lines: list[Line]


class Customer(BaseModel):
    name: str
    token: str


def current_customer(
    request: Request,
    credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))],
) -> Customer:
    unauthorized = HTTPException(401, "Sign in again", {"WWW-Authenticate": "Bearer"})
    if credentials is None:
        raise unauthorized
    try:
        claims = jwt.decode(
            credentials.credentials,
            request.app.state.secret,
            algorithms=["HS256"],
            issuer=ISSUER,
            audience=AUDIENCE,
            options={"require": ["exp", "sub", "role"]},
        )
    except jwt.InvalidTokenError:
        raise unauthorized from None
    if claims["role"] != "customer":
        raise HTTPException(403, "Only customers can chat")
    return Customer(name=claims["sub"], token=credentials.credentials)


def show(conversation: uuid.UUID, snapshot) -> Conversation:
    lines = []
    for message in snapshot.values.get("messages", []):
        if isinstance(message, HumanMessage):
            lines.append(Line(sender="customer", text=message.text))
        elif isinstance(message, AIMessage) and message.text.strip() and not message.tool_calls:
            # Text written next to a tool call has not been checked, so it isn't shown.
            sender = "status" if message.name == STATUS else "agent"
            lines.append(Line(sender=sender, text=message.text.strip()))
    return Conversation(conversation=conversation, waiting=bool(snapshot.interrupts), lines=lines)


class Chat:
    """One conversation. The customer's name is part of its key, so nobody can open someone else's."""

    def __init__(self, app: FastAPI, customer: Customer, conversation: uuid.UUID):
        self.graph = app.state.graph
        self.conversation = conversation
        self.shop = Shop(app.state.orders_url, customer.token)
        key = f"{customer.name}/{conversation}"
        self.config = {"configurable": {"thread_id": key}}
        self.lock = app.state.locks.setdefault(key, asyncio.Lock())

    async def snapshot(self):
        return await self.graph.aget_state(self.config)

    async def resume_if_decided(self, snapshot):
        """Continues a paused chat once a person has decided every refund it waits for."""
        if not snapshot.interrupts:
            return snapshot
        refunds = await self.shop.refunds()
        decided = [refunds[i] for i in snapshot.interrupts[0].value["refunds"]]
        if any(refund["status"] == "WAITING" for refund in decided):
            return snapshot
        await self.graph.ainvoke(Command(resume=decided), self.config, context=Context(self.shop))
        return await self.snapshot()

    async def send(self, text: str):
        await self.shop.connect()
        await self.graph.ainvoke(
            {"messages": [HumanMessage(text)], "steps": 0, "waiting": []},
            self.config,
            context=Context(self.shop),
        )
        return await self.snapshot()


@asynccontextmanager
async def unavailable_on_error():
    try:
        yield
    except HTTPException:
        raise
    except Exception as error:
        log.error("chat failed: %s", type(error).__name__, exc_info=error)
        raise HTTPException(503, "The assistant is unavailable. Try again shortly.") from None


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.post("/chat")
async def send(
    body: Message, request: Request, customer: Annotated[Customer, Depends(current_customer)]
) -> Conversation:
    chat = Chat(request.app, customer, body.conversation or uuid.uuid4())
    async with unavailable_on_error(), chat.lock:
        snapshot = await chat.snapshot()
        if body.conversation and not snapshot.values:
            raise HTTPException(404, "No such conversation")
        snapshot = await chat.resume_if_decided(snapshot)
        if snapshot.interrupts:
            raise HTTPException(409, "This chat waits for a person to decide")
        sent = sum(isinstance(m, HumanMessage) for m in snapshot.values.get("messages", []))
        if sent >= MAX_MESSAGES:
            result = show(chat.conversation, snapshot)
            result.lines.append(Line(sender="status", text="This chat is full. Please start a new one."))
            return result
        started = time.perf_counter()
        snapshot = await chat.send(body.message)
        # The message itself is not logged, because it can contain personal details.
        log.info("chat steps=%d ms=%.0f", snapshot.values["steps"], (time.perf_counter() - started) * 1000)
        return show(chat.conversation, snapshot)


@app.get("/chat/{conversation}")
async def read(
    conversation: uuid.UUID, request: Request, customer: Annotated[Customer, Depends(current_customer)]
) -> Conversation:
    chat = Chat(request.app, customer, conversation)
    async with unavailable_on_error(), chat.lock:
        snapshot = await chat.snapshot()
        if not snapshot.values:
            raise HTTPException(404, "No such conversation")
        return show(conversation, await chat.resume_if_decided(snapshot))
