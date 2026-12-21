# HPG in VS Code Dev Containers (Windows, macOS, Linux)

The same setup as [GitHub Codespaces](codespaces.md), but on your own computer: VS Code opens the project inside a
container that has Java 21, Docker, Node and Claude Code, builds every service and starts the whole stack with
demo data by itself.

## 1. Before you start (once)

| Need | Why |
|---|---|
| **Docker Desktop** running (on Windows: the WSL 2 backend) | The dev container runs in it |
| **VS Code** with the **Dev Containers** extension | Opens the project inside the container |
| **16 GB RAM** in the computer, **8 GB or more** of it for Docker | The Maven build and the full stack (7 services, Kafka, Postgres, Redis) run inside the container |

**Windows memory:** the `.wslconfig` with `memory=3GB` from the README is for `start-hpg-lite.bat` only. With it,
the dev container's build fails or services stay *unhealthy*. Set `C:\Users\<you>\.wslconfig` to

```ini
[wsl2]
memory=8GB
swap=8GB
```

(more if the computer has it), then run `wsl --shutdown` and start Docker Desktop again.

Stop a stack started with `start-hpg.bat` first (`stop-hpg.bat`): it uses the same ports.

## 2. Open the project in the container

**Faster:** VS Code → F1 → **Dev Containers: Clone Repository in Container Volume…** →
`https://github.com/deepakgoli9640/docflow`. The code then lives inside Docker instead of on the Windows disk,
which makes the Maven build much faster.

**Or with an existing clone:** `git pull`, open the folder in VS Code → F1 → **Dev Containers: Reopen in Container**.

The first time takes **15–25 minutes**: the image is built, then `.devcontainer/post-create.sh` creates
`deploy/env/.env`, builds the services and their Docker images, and `.devcontainer/start.sh` starts everything
and loads demo data. The terminal ends with **"HPG is running."** Later opens only run `start.sh` (1–3 minutes).
`start.sh` also starts tracing (Jaeger on port 16686, Grafana, Prometheus; about 1 GB more): the dashboard shows
**View trace ↗** after each action. Short of memory? `HPG_OBS=0 bash .devcontainer/start.sh` leaves them out.

## 3. Check that it runs

In the **VS Code terminal** (the status bar shows *Dev Container: Healthcare Payment Gateway*):

```bash
docker compose -f deploy/docker-compose.yml ps --format "table {{.Service}}\t{{.Status}}"
```

Every service should show **(healthy)**. The stack runs on a Docker engine *inside* the dev container
(Docker-in-Docker): Docker Desktop shows only the dev container, and `docker` in PowerShell does not see HPG's
containers. Use the VS Code terminal for every command on this page.

## 4. Open it

VS Code forwards the ports to your computer, so `localhost` works in your own browser and Postman:

| Address | What |
|---|---|
| http://localhost:8090 | Dashboard |
| http://localhost:8080 | API gateway (Postman `baseUrl`) |
| http://localhost:8025 | Mailpit: the emails patients receive |

Demo sign-in details (hospital API key, operations secret): `cat .devcontainer/.state/seed-output.txt`

If a page does not open, check the **Ports** tab: the port must be listed (otherwise **Forward a Port**).

## 5. Databases

Double-click **`open-db.bat`** in the project folder on Windows (the dev container must be open in VS Code). It
finds HPG's Postgres (VS Code forwards port 5432; if a PostgreSQL installed on Windows already uses 5432, VS Code
picks the next free port and the script finds it), reads the password from `deploy\env\.env`, and shows a menu:
a number opens that database in psql, **P** starts pgAdmin with the password on the clipboard.
`open-db.bat payment_db` opens one database directly. It needs PostgreSQL or pgAdmin installed on Windows.

In pgAdmin, register the server once: host `localhost`, the port the script prints, maintenance database
`postgres`, user `postgres`. Look, but avoid editing rows by hand: services can get out of step.

Inside VS Code: the PostgreSQL extension (elephant icon) is installed; connect it as described in
[codespaces.md](codespaces.md#databases).

Without Windows tools, in the VS Code terminal:
`docker compose -f deploy/docker-compose.yml exec postgres psql -U postgres -d payment_db`

## 6. Postman

**Every request at once**, in the VS Code terminal: `./scripts/run-postman.sh` (should end with 0 failed).

**Postman desktop on your computer:**
1. Import `postman/HPG.postman_collection.json`.
2. Create an environment: `baseUrl` = `http://localhost:8080` (no `/` at the end), `opsClientId` = `ops-console`,
   `opsClientSecret` = the output of `grep '^HPG_OPS_CLIENT_SECRET=' deploy/env/.env | cut -d= -f2-`.
3. Select the environment and send **Get an operations token**: it returns 200 with an `access_token`.

Walkthrough of every request: [postman-guide.md](postman-guide.md).

## 7. Claude Code

The container has Claude Code: the Claude icon in the side bar opens its chat panel, `claude` runs it in the
terminal. When you sign in and the browser says it is done but VS Code keeps waiting, copy the code the browser
shows and paste it into the terminal or panel. The sign-in is kept across rebuilds.

## 8. Everyday commands (VS Code terminal)

| Task | Command |
|---|---|
| Status | `docker compose -f deploy/docker-compose.yml ps` |
| Logs of one service | `docker compose -f deploy/docker-compose.yml logs -f payment-service` |
| Paid payments to try refunds on | `./scripts/make-refundable-payment.sh` (prints `PAYMENT_ID=…`; `--count 10` for ten; amount optional, e.g. `1500.00`) |
| See every service, method and line a click runs | `./scripts/record-click.sh up`, then `start` / click / `stop` ([inspect-a-click.md](inspect-a-click.md)) |
| Restart HPG | `bash .devcontainer/start.sh` |
| After `git pull` (new code) | `bash .devcontainer/start.sh --rebuild` |
| Stop everything (data kept) | `docker compose -f deploy/docker-compose.yml --profile '*' stop && docker stop hook-receiver` |
| Fresh database | `docker compose -f deploy/docker-compose.yml --profile '*' down -v && rm -rf .devcontainer/.state && bash .devcontainer/start.sh` |
| Leave the container | F1 → **Dev Containers: Reopen Folder Locally** (HPG stops with the container) |

`--profile '*'` is needed because every service belongs to a profile: without it, `docker compose stop` stops nothing.

## 9. Troubleshooting

| Problem | Fix |
|---|---|
| Build stops with "Killed" or exit code 137, or services stay *unhealthy* | Docker has too little memory: section 1 |
| `Bind for 0.0.0.0:8080 failed: port is already allocated` | A stack from `start-hpg.bat` is still running: `stop-hpg.bat` |
| `Docker is not running` in the terminal | Wait a minute and run `bash .devcontainer/start.sh`, or F1 → **Dev Containers: Rebuild Container** |
| Postman: 404 or connection refused | `baseUrl` must be exactly `http://localhost:8080`, and port 8080 must be in the Ports tab |
| `open-db.bat`: database not reachable | Keep the dev container open; the Ports tab must list 5432 |
| Postman: 400 / 401 on the operations token | `opsClientSecret` is empty or wrong: copy it again from `deploy/env/.env` |
