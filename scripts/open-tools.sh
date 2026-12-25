#!/usr/bin/env bash
# Opens the developer tools in one go (Linux, macOS, Git Bash on Windows). Windows: open-tools.bat.
#   1. Kafka UI  (http://localhost:8089): topics, events, consumer groups and lag
#   2. DBeaver   with HPG's databases, connected, SQL editor open (scripts/open-dbeaver.sh)
#
#   ./scripts/open-tools.sh                all six databases
#   ./scripts/open-tools.sh payment_db     only that database in DBeaver
#
# Needs the stack running and DBeaver installed. If one of the two cannot open, the other still does.
set -uo pipefail
cd "$(dirname "$0")/.."
DATABASE=${1:-all}
KAFKA_UI=http://localhost:8089
problems=()
step() { printf '\n==> %s\n' "$1"; }

open_url() {
    if command -v xdg-open >/dev/null 2>&1 && [[ -n ${DISPLAY:-}${WAYLAND_DISPLAY:-} ]]; then xdg-open "$1" >/dev/null 2>&1 &
    elif [[ $(uname) == Darwin ]]; then open "$1"
    elif command -v cmd.exe >/dev/null 2>&1; then cmd.exe /c start "" "$1"
    else echo "Open $1 in your browser (in a Codespace: Ports tab, port 8089)."
    fi
}

step "Starting Kafka UI"
if docker compose -f deploy/docker-compose.yml --profile kafka-ui up -d kafka-ui; then kafka_started=true
else kafka_started=false; problems+=("Kafka UI did not start. Is Docker running?"); fi

step "Opening the databases in DBeaver"
./scripts/open-dbeaver.sh "$DATABASE" || problems+=("DBeaver did not open (see the message above).")

if $kafka_started; then
    step "Waiting for Kafka UI at $KAFKA_UI"
    up=false
    for _ in $(seq 1 60); do
        if curl -fs --noproxy '*' -o /dev/null "$KAFKA_UI"; then up=true; break; fi
        sleep 2
    done
    if $up; then echo "Kafka UI is up."; open_url "$KAFKA_UI"
    else problems+=("Kafka UI did not answer yet. Open $KAFKA_UI in a minute, or: docker compose -f deploy/docker-compose.yml logs kafka-ui"); fi
fi

echo
if (( ${#problems[@]} == 0 )); then
    echo "Done: Kafka UI at http://localhost:8089 and the databases in DBeaver."
else
    printf '%s\n' "${problems[@]}"
    exit 1
fi
