FROM python:3.12-slim
RUN pip install --no-cache-dir uv==0.14.0
WORKDIR /app
COPY pyproject.toml uv.lock .python-version ./
RUN uv sync --locked --no-dev
COPY agent ./agent
ENV PATH=/app/.venv/bin:$PATH CHATS_DB=/data/chats.db
RUN useradd --no-create-home app && mkdir /data && chown app /data
USER app
EXPOSE 8000
CMD ["uvicorn", "agent.api:app", "--host", "0.0.0.0", "--port", "8000"]
