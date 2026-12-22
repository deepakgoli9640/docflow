#!/usr/bin/env bash
# Records exactly which lines of HPG code one click (or one API call) runs, in every service.
# Guide: docs/inspect-a-click.md
#
#   ./scripts/record-click.sh up       start HPG with recording + debug ports (deploy/docker-compose.inspect.yml)
#   ./scripts/record-click.sh start    forget everything recorded so far... now click the button
#   ./scripts/record-click.sh stop     collect what ran since "start" and write the report
#   ./scripts/record-click.sh status   which services are recording
#   ./scripts/record-click.sh down     back to normal HPG (no agent, no debug ports)
#
# The report: target/click-report/summary.txt (every file, method and line that ran, per service) and
# target/click-report/<service>/index.html (the source code with every line that ran in green).
# Needs Java 21 and Docker (both in the codespace / dev container). Runs `up` with HPG_TRACE_EXPORT and the
# obs profile when OBS=1, or when Jaeger is already running (the codespace starts it), so Jaeger shows the click.
set -euo pipefail
cd "$(dirname "$0")/.."

COMPOSE=(docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.inspect.yml)
PROFILES=(--profile infra --profile core --profile refund --profile transactions --profile notify --profile recon --profile dashboard)
LIB=deploy/inspect/lib
OUT=target/click-report
JACOCO_VERSION=$(sed -n 's:.*<jacoco.version>\(.*\)</jacoco.version>.*:\1:p' pom.xml | head -1)
# service = recording port on this machine (6080-6086); the debug port is the same minus 1000 (5080-5086)
SERVICES=(api-gateway=6080 merchant-service=6081 payment-service=6082 refund-service=6083
          transaction-service=6084 notification-service=6085 reconciliation-service=6086)

fail() { echo "error: $*" >&2; exit 1; }
cli() { java -jar "$LIB/jacococli.jar" "$@"; }

fetch_jars() {
  [[ -f "$LIB/jacocoagent.jar" && -f "$LIB/jacococli.jar" ]] && return
  command -v java >/dev/null || fail "Java is needed (it is in the codespace and the dev container)."
  echo "==> Downloading the JaCoCo agent and command line tool ($JACOCO_VERSION, once)"
  mkdir -p "$LIB"
  local tmp; tmp=$(mktemp -d)
  ./mvnw -B -q -ntp dependency:copy -Dartifact="org.jacoco:org.jacoco.agent:$JACOCO_VERSION:jar:runtime" -DoutputDirectory="$tmp"
  ./mvnw -B -q -ntp dependency:copy -Dartifact="org.jacoco:org.jacoco.cli:$JACOCO_VERSION:jar:nodeps" -DoutputDirectory="$tmp"
  mv "$tmp"/org.jacoco.agent-*-runtime.jar "$LIB/jacocoagent.jar"
  mv "$tmp"/org.jacoco.cli-*-nodeps.jar "$LIB/jacococli.jar"
  rm -rf "$tmp"
}

# Dumps (and resets) one service's recording; returns 1 when its agent is not reachable.
dump() { cli dump --address 127.0.0.1 --port "$2" --destfile "$3" --reset --quiet >/dev/null 2>&1; }

# Another start of HPG still running? The codespace starts HPG by itself (.devcontainer/start.sh) each time it
# opens. Two `docker compose up` at once replace each other's containers: services then stop with exit code 143
# and `up` fails. So wait for it (at most 10 minutes; WAIT_FOR_OTHER_START=0 skips this).
other_start() {
  # Only a shell running the script itself (not a command line that merely mentions it, like bash -c "...").
  pgrep -f '^(/\S*/)?(ba)?sh (\S*/)?\.devcontainer/start\.sh( |$)' >/dev/null 2>&1 ||
    pgrep -f '^(\S*/)?docker(-compose)? (compose )?.*deploy/docker-compose\.yml.* (up|down|stop|restart)( |$)' >/dev/null 2>&1
}

wait_for_other_start() {
  [[ "${WAIT_FOR_OTHER_START:-1}" == 0 ]] && return
  command -v pgrep >/dev/null || return 0
  other_start || return 0
  echo "==> HPG is still being started by something else (the codespace start script?); waiting for it"
  local waited=0
  while other_start; do
    (( waited >= 600 )) && fail "still busy after 10 minutes; check with: ps aux | grep '[d]ocker compose'"
    sleep 5; waited=$((waited + 5))
    (( waited % 60 == 0 )) && echo "   ... still waiting (${waited}s)"
  done
  echo "   done; continuing"
}

compose_failed() {
  echo >&2
  echo "error: some services did not start. See why with: docker logs hpg-<service>-1 --tail 50" >&2
  echo "       Exit code 143 means another start replaced it: wait a minute and run this again." >&2
  exit 1
}

# Tracing on? OBS=1 asks for it; a running Jaeger (started by .devcontainer/start.sh) keeps it on, so that
# up/down do not restart the services with trace export off behind its back. OBS=0 turns it off.
tracing_on() {
  [[ "${OBS:-}" == 1 ]] && return 0
  [[ "${OBS:-}" == 0 ]] && return 1
  [[ -n "$(docker compose -f deploy/docker-compose.yml --profile obs ps -q --status running jaeger 2>/dev/null)" ]]
}

cmd_up() {
  fetch_jars
  wait_for_other_start
  # The add-on replaces the images' JAVA_TOOL_OPTIONS, so it must repeat them (memory, UTC timezone).
  local image_opts
  image_opts=$(sed -n 's/^ENV JAVA_TOOL_OPTIONS="\(.*\)"$/\1/p' services/payment-service/Dockerfile)
  if [[ -n "$image_opts" ]] && ! grep -qF -- "$image_opts" deploy/docker-compose.inspect.yml; then
    echo "warning: deploy/docker-compose.inspect.yml no longer repeats the images' JAVA_TOOL_OPTIONS:" >&2
    echo "         $image_opts" >&2
  fi
  local extra=()
  local tracing=0
  if tracing_on; then tracing=1; export HPG_TRACE_EXPORT=true; extra=(--profile obs); fi
  [[ -d services/payment-service/target/classes ]] || { echo "==> Building the services"; ./mvnw -B -q -DskipTests package; }
  echo "==> Starting HPG with recording and debug ports (1-3 minutes)"
  "${COMPOSE[@]}" "${PROFILES[@]}" "${extra[@]}" up -d --wait || compose_failed
  cmd_status
  [[ $tracing == 1 ]] && print_links
  echo
  echo "Next: ./scripts/record-click.sh start, click the button, ./scripts/record-click.sh stop"
}

# Where to open the dashboard and Jaeger: the codespace's forwarded addresses, or localhost.
url_for() {
  if [[ -n "${CODESPACE_NAME:-}" && -n "${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN:-}" ]]; then
    echo "https://${CODESPACE_NAME}-$1.${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN}"
  else
    echo "http://localhost:$1"
  fi
}

print_links() {
  echo
  echo "==> Trace a click: do something in the dashboard, then click \"View trace\" (bottom left)"
  echo "   Dashboard: $(url_for 8090)"
  echo "   Jaeger:    $(url_for 16686)"
  # Jaeger takes a few seconds after "up"; give it up to 30 s before saying it is not answering.
  local ok=0
  for _ in $(seq 1 15); do
    curl -s -o /dev/null --max-time 2 http://localhost:16686/ && { ok=1; break; }
    sleep 2
  done
  if [[ $ok == 0 ]]; then
    echo "   warning: Jaeger is not answering on port 16686 yet; check: docker compose -f deploy/docker-compose.yml ps jaeger" >&2
  fi
  if [[ -n "${CODESPACE_NAME:-}" ]]; then
    echo "   Jaeger link shows \"HTTP ERROR 404\"? The port is not forwarded: Ports tab > Add Port > 16686"
    echo "   (codespaces created before Jaeger was added do not forward it by themselves)."
  fi
}

cmd_status() {
  fetch_jars
  local tmp; tmp=$(mktemp)
  for entry in "${SERVICES[@]}"; do
    local name=${entry%=*} port=${entry#*=}
    # A dump without --reset only reads; it does not disturb a recording in progress.
    if cli dump --address 127.0.0.1 --port "$port" --destfile "$tmp" --quiet >/dev/null 2>&1; then
      printf '   %-24s recording   (debug port %s)\n' "$name" "$((port - 1000))"
    else
      printf '   %-24s not recording\n' "$name"
    fi
  done
  rm -f "$tmp"
}

cmd_start() {
  fetch_jars
  local ok=0 tmp; tmp=$(mktemp)
  for entry in "${SERVICES[@]}"; do
    dump "${entry%=*}" "${entry#*=}" "$tmp" && ok=$((ok + 1))
  done
  rm -f "$tmp"
  [[ $ok -gt 0 ]] || fail "no service is recording. Start HPG with: ./scripts/record-click.sh up"
  mkdir -p "$OUT"; date +%s > "$OUT/.started"
  echo "Recording in $ok services. Click the button now (keep it short: background jobs are recorded too),"
  echo "then run: ./scripts/record-click.sh stop"
}

cmd_stop() {
  fetch_jars
  [[ -f "$OUT/.started" ]] || fail "run ./scripts/record-click.sh start first."
  local seconds=$(( $(date +%s) - $(cat "$OUT/.started") ))
  sleep 2   # let Kafka consumers in other services finish reacting to the click
  rm -rf "$OUT"/*/ "$OUT/summary.txt"; mkdir -p "$OUT/exec"
  local args=() platform_classes=() platform_sources=()
  for m in platform/*/; do
    [[ -d "$m/target/classes" ]] && platform_classes+=(--classfiles "$m/target/classes")
    [[ -d "$m/src/main/java" ]] && platform_sources+=(--sourcefiles "$m/src/main/java")
  done
  for entry in "${SERVICES[@]}"; do
    local name=${entry%=*} port=${entry#*=} exec="$OUT/exec/${entry%=*}.exec"
    dump "$name" "$port" "$exec" || { echo "   $name: not recording, skipped"; continue; }
    [[ -d "services/$name/target/classes" ]] || { echo "   $name: no compiled classes (run ./mvnw package), skipped"; continue; }
    mkdir -p "$OUT/$name"
    cli report "$exec" --classfiles "services/$name/target/classes" "${platform_classes[@]}" \
        --sourcefiles "services/$name/src/main/java" "${platform_sources[@]}" \
        --html "$OUT/$name" --xml "$OUT/$name/report.xml" --name "$name: one click" --quiet >/dev/null
    args+=("$name=$OUT/$name/report.xml")
  done
  [[ ${#args[@]} -gt 0 ]] || fail "no service is recording. Start HPG with: ./scripts/record-click.sh up"
  {
    echo "What ran in HPG during ${seconds}s of recording ($(date '+%Y-%m-%d %H:%M:%S'))."
    echo "Line numbers are in each service's source files. Open $OUT/<service>/index.html to see the code."
    java scripts/lib/ClickSummary.java "${args[@]}"
  } | tee "$OUT/summary.txt"
  rm -f "$OUT/.started"
  echo
  echo "Saved: $OUT/summary.txt and $OUT/<service>/index.html (green lines ran, red did not)."
}

cmd_down() {
  wait_for_other_start
  tracing_on && export HPG_TRACE_EXPORT=true
  echo "==> Restarting HPG without recording and debug ports"
  docker compose -f deploy/docker-compose.yml "${PROFILES[@]}" up -d --wait --force-recreate \
    api-gateway merchant-service payment-service refund-service transaction-service notification-service \
    reconciliation-service || compose_failed
}

case "${1:-}" in
  up) cmd_up ;;
  start) cmd_start ;;
  stop) cmd_stop ;;
  status) cmd_status ;;
  down) cmd_down ;;
  *) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
