#!/bin/bash
# Start the whole project: ./run.sh   Stop it with Ctrl+C.
# Other uses: ./run.sh setup | test | evaluate | reset
set -euo pipefail
cd "$(dirname "$0")"

# Python, uv, Ollama and the model live inside this folder, so nothing on your system changes.
export UV_PYTHON_INSTALL_DIR="$PWD/.tools/python"
export LOCAL_MODEL="${LOCAL_MODEL:-qwen3:8b}"
if [ ! -x .tools/uv/bin/uv ]; then
  python3 -m venv .tools/uv
  .tools/uv/bin/pip install --quiet --disable-pip-version-check uv==0.14.0
fi
.tools/uv/bin/uv sync --quiet --locked

if [ ! -f .env ]; then
  (umask 077; sed -e "s/^JWT_SECRET=.*/JWT_SECRET=$(openssl rand -hex 32)/" \
      -e "s/^DEMO_PASSWORD=.*/DEMO_PASSWORD=demo-$(openssl rand -hex 6)/" .env.example > .env)
  echo "Created .env with a random secret and demo password."
fi
set -a; . ./.env; set +a

# Uses an Ollama that already runs, else one that is installed, else downloads it here (macOS only).
start_model() {
  [ -n "${GEMINI_API_KEY:-}" ] && return
  if ! curl -sf http://127.0.0.1:11434/api/version >/dev/null; then
    local ollama; ollama=$(command -v ollama || echo .tools/ollama/ollama)
    if [ ! -x "$ollama" ]; then
      [ "$(uname)" = Darwin ] || { echo "Install Ollama from https://ollama.com, then run this again."; exit 1; }
      echo "Downloading Ollama (195 MB)..."
      mkdir -p .tools/ollama
      curl -fL --progress-bar -o .tools/ollama.tgz \
        https://github.com/ollama/ollama/releases/download/v0.40.25/ollama-darwin.tgz
      echo "156f23311c9c6fe4c103f9f8dcbb9333856993d670991ab77205cfe23eadd988  .tools/ollama.tgz" | shasum -a 256 -c - >/dev/null
      tar -xzf .tools/ollama.tgz -C .tools/ollama && rm .tools/ollama.tgz
    fi
    OLLAMA_MODELS="$PWD/.tools/models" "$ollama" serve > .tools/ollama.log 2>&1 &
    until curl -sf http://127.0.0.1:11434/api/version >/dev/null; do sleep 1; done
  fi
  if ! curl -sf http://127.0.0.1:11434/api/show -d "{\"model\": \"$LOCAL_MODEL\"}" >/dev/null; then
    echo "Downloading the model $LOCAL_MODEL (5.2 GB for the default one). This happens once."
    curl -sf http://127.0.0.1:11434/api/pull -d "{\"model\": \"$LOCAL_MODEL\", \"stream\": false}" >/dev/null
  fi
}

case "${1:-start}" in
  setup) exit ;;
  reset) rm -f data/orders.mv.db data/orders.trace.db data/chats.db*; echo "Demo data cleared." ;;
  test)
    .venv/bin/python -m unittest
    (cd orders && ./mvnw -q -B verify)
    echo "All tests passed." ;;
  evaluate)
    trap 'kill $(jobs -p) 2>/dev/null || true' EXIT
    start_model
    (cd orders && ./mvnw -q -B -DskipTests package)
    .venv/bin/python -m evaluation.run "${@:2}" ;;
  start)
    trap 'kill $(jobs -p) 2>/dev/null || true' EXIT
    start_model
    (cd orders && ./mvnw -q -B -DskipTests package)
    java -jar orders/target/orders.jar &
    .venv/bin/uvicorn agent.api:app --host 127.0.0.1 --port 8000 &
    services=$(jobs -pr | wc -l)
    until curl -sf http://127.0.0.1:8000/health >/dev/null && curl -sf http://127.0.0.1:8080/ >/dev/null; do
      [ "$(jobs -pr | wc -l)" -eq "$services" ] || { echo "A service stopped. See the messages above."; exit 1; }
      sleep 1
    done
    echo; echo "Ready: http://localhost:8080   The password is DEMO_PASSWORD in .env"
    wait ;;
  *) echo "Use: ./run.sh [setup|test|evaluate|reset]"; exit 2 ;;
esac
