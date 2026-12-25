#!/usr/bin/env bash
# Opens HPG's Postgres databases in DBeaver (Linux, macOS, Git Bash on Windows). Windows: open-dbeaver.bat.
#
#   ./scripts/open-dbeaver.sh                 menu: pick one database, or all six
#   ./scripts/open-dbeaver.sh payment_db      straight to payment_db (SQL editor open)
#   ./scripts/open-dbeaver.sh all             all six databases
#
# Each database opens as a temporary DBeaver connection in an "HPG" folder, connected, with an SQL editor, as the
# Postgres superuser "postgres" (password from deploy/env/.env). Nothing is saved in DBeaver, so running this again
# never piles up duplicate connections. Uses DBeaver's documented "-con" command-line option.
# Needs the stack running and DBeaver installed. Set DBEAVER=/path/to/dbeaver if it is not found.
set -euo pipefail
cd "$(dirname "$0")/.."

DATABASES=(merchant_db payment_db refund_db transaction_db notification_db recon_db)
fail() { printf '\nERROR: %s\n' "$1" >&2; exit 1; }

# Password (superuser "postgres")
[[ -f deploy/env/.env ]] || fail "deploy/env/.env not found. Start the project first."
PASSWORD=$(grep '^POSTGRES_PASSWORD=' deploy/env/.env | head -1 | cut -d= -f2- | tr -d '\r')
[[ -n $PASSWORD ]] || fail "deploy/env/.env has no POSTGRES_PASSWORD. Start the project first."

# Postgres reachable?
if ! (exec 3<>/dev/tcp/127.0.0.1/5432) 2>/dev/null; then
    fail "Nothing is listening on localhost:5432. Start the project first."
fi

# DBeaver
find_dbeaver() {
    if [[ -n ${DBEAVER:-} ]]; then echo "$DBEAVER"; return; fi
    local c
    for c in dbeaver dbeaver-ce; do command -v "$c" >/dev/null 2>&1 && { command -v "$c"; return; }; done
    for c in /Applications/DBeaver.app/Contents/MacOS/dbeaver /snap/bin/dbeaver-ce /usr/share/dbeaver-ce/dbeaver \
             /opt/dbeaver/dbeaver "/c/Program Files/DBeaver/dbeaver.exe" \
             "${LOCALAPPDATA:-/nonexistent}/DBeaver/dbeaver.exe"; do
        [[ -x $c ]] && { echo "$c"; return; }
    done
    return 1
}
DBEAVER_BIN=$(find_dbeaver) || fail "DBeaver not found. Install it (https://dbeaver.io/download/) or set DBEAVER=/path/to/dbeaver."

# Which databases?
target=${1:-}
if [[ -z $target ]]; then
    echo "Open which HPG database in DBeaver?"
    for i in "${!DATABASES[@]}"; do echo "  $((i + 1)). ${DATABASES[$i]}"; done
    echo "  7. all of them"
    read -r -p "Number: " choice
    case $choice in
        7) target=all ;;
        [1-6]) target=${DATABASES[$((choice - 1))]} ;;
        *) fail "No such choice: $choice" ;;
    esac
fi
if [[ $target == all ]]; then
    selected=("${DATABASES[@]}")
elif [[ " ${DATABASES[*]} " == *" $target "* ]]; then
    selected=("$target")
else
    fail "Unknown database '$target'. Use one of: ${DATABASES[*]} all"
fi

running() { pgrep -x dbeaver >/dev/null 2>&1 || pgrep -x dbeaver-ce >/dev/null 2>&1; }
was_running=false; running && was_running=true
first=true
for db in "${selected[@]}"; do
    echo "Opening $db ..."
    con="driver=postgresql|host=localhost|port=5432|database=$db|user=postgres|password=$PASSWORD|name=HPG $db|folder=HPG|openConsole=true"
    nohup "$DBEAVER_BIN" -con "$con" -bringToFront >/dev/null 2>&1 &
    if $first && ! $was_running && (( ${#selected[@]} > 1 )); then
        # The first call starts DBeaver; the others are handed to that running instance.
        echo "Waiting for DBeaver to start..."
        sleep "${DBEAVER_START_WAIT:-25}"
    elif (( ${#selected[@]} > 1 )); then
        sleep 2
    fi
    first=false
done
echo
echo "In DBeaver: Database Navigator > HPG > the database > Schemas > public > Tables."
echo "The connections are temporary: they disappear when DBeaver closes; run this again to reopen them."
echo "You are connected as the 'postgres' superuser: you can change data, so be careful."
