"""Chooses the AI model: free and local by default, Gemini when a key is set."""
import os

from langchain_core.language_models import BaseChatModel

LOCAL_MODEL = os.getenv("LOCAL_MODEL", "qwen3:8b")
GEMINI_MODEL = os.getenv("GEMINI_MODEL", "gemini-3.5-flash-lite")


def build_model() -> BaseChatModel:
    if os.getenv("GEMINI_API_KEY"):
        from langchain_google_genai import ChatGoogleGenerativeAI

        return ChatGoogleGenerativeAI(model=GEMINI_MODEL, temperature=0, timeout=60)
    from langchain_ollama import ChatOllama

    return ChatOllama(
        model=LOCAL_MODEL,
        base_url=os.getenv("OLLAMA_URL", "http://127.0.0.1:11434"),
        temperature=0,
        seed=0,
        num_ctx=8192,
        num_predict=1024,
        reasoning=os.getenv("THINKING") == "on",
        keep_alive="30m",
    )
