# zeroGmCenter

[中文版](README.md)

zeroGmCenter is a self-hosted game operations console for support, live ops and data teams. When a player reports a missing reward, support can open the character’s operation history, follow the reward task and check the game’s receipt. Multiple games can share the console while keeping separate access scopes, endpoints and approval rules.

## Quick start

Run the commands from the repository root with Docker Compose v2 or later. Generate separate passwords and a data encryption key with Python 3 (`py -3` also works on Windows). Keep this private file. The generator refuses to overwrite it.

```sh
python deploy/local/make-env.py .env.local
```

### Try the console with H2

This starts one container serving both the UI and API. The H2 database lives in memory and resets when the application restarts.

```sh
docker compose --env-file .env.local -f compose.quick.yaml up -d --build
```

### Keep your data with MySQL

The full local stack adds MySQL 8.4 on a private Compose network. A one-shot installer runs Flyway and grants privileges before the app starts with a separate runtime account. Database and application files have separate persistent volumes.

```sh
docker compose --env-file .env.local -f compose.local.yaml up -d --build
docker compose --env-file .env.local -f compose.local.yaml ps -a
```

### First sign-in

Open the [console](http://127.0.0.1:8080) and sign in as `admin` with `GM_ADMIN_PASSWORD` from `.env.local`. Demo data is disabled. Create a game, then register a data source or your first GM endpoint. Both stacks default to port 8080. Set a different `GM_PORT` for the second stack if you run them together. Your game supplies the remote endpoints.

- Check [application health](http://127.0.0.1:8080/actuator/health). For startup problems, replace `up -d --build` in the same Compose command with `logs --tail=100`. Use `logs migrate` to inspect the database installation.
- After the first successful login on the persistent stack, add `GM_BOOTSTRAP_ADMIN=false` to the environment file and run `up -d` again. Back up the database, application volume and original encryption keys together. Use `down` with the matching Compose file to stop while keeping the volumes.
- To connect private game data sources, review which targets should be reachable, set `GM_ALLOW_PRIVATE=true` and recreate the app. This local stack uses loopback HTTP. For a network deployment, configure TLS, the production profile, secret storage and backups. [Private deployment](docs/private-deployment.md) · [Helm chart](deploy/helm/gm-web)

## Where it fits

| Team | A typical day |
| --- | --- |
| Support for one game | Pick a game and server, look up a character and their assets, then open a task from the character’s operation history to check its status. Support staff can have read-only access. |
| Live operations | Preview a reward batch, submit it for approval and track dispatch to the game gateway. After a connection drops, look up the original batch before submitting anything again. Mail, redeem codes and announcements have dedicated tools. |
| A studio with several games | Keep each game’s HTTP protocol, register its endpoints and route operations by game, environment, channel or server. Teams can reuse a page while keeping separate permissions and an audit trail for each action. |
| Analysts and operations leads | Map a table, collection or index to a business dataset. Pick fields, filter by date and server, group the results, save the query and add its chart to a dashboard. A shared query runs with the reader’s current permissions. |
| A shared operations platform | A central team manages tenants, roles, branding, approvals and a plugin catalog. Each title enables the modules it needs. Support tickets, game commands and reusable reports can live in the same workspace. |

**Connect a game.** Start with a read-only character lookup. Then connect reward, mail or announcement gateways as needed. The game implements authentication, idempotency and the receipt contract for each operation. For a scheduled announcement, for example, the gateway returns the original operation ID and publication status so the operator can reconcile the result. [Operations guide](docs/operations.md)

**Extend the console.** Import an OpenAPI description and review the mapping, or assemble a low-code page from forms, queries and actions. Versioned plugin manifests declare modules, dependencies and capabilities. Tenants can install, upgrade or disable modules, and the host checks permissions at execution time. [Plugin contract](docs/plugins.md)

**Give teams self-service data.** Connect MySQL, TimescaleDB, ClickHouse, MongoDB, Elasticsearch or a registered HTTP resource. An administrator previews the source with read-only credentials and sets field names, masking and scope. Operators can then filter, aggregate and export authorized datasets. Full HTTP exports require a verifiable end-of-pagination signal. Export approvals, access revocation and file retention apply along the way.

## Architecture and development

The React 19 / TypeScript frontend calls the Spring Boot 3.3 API. The backend checks tenant and role permissions, stores platform records in H2 or MySQL, and calls the configured game gateways. Business datasets use separate connections. [Architecture](docs/architecture.md) · [Access control](docs/rbac.md) · [Data platform](docs/data-platform-operations.md)

| Location | Contents |
| --- | --- |
| [src/](src/) | React entry point, pages, API clients and frontend tests |
| [src/main/](src/main/) · [src/test/](src/test/) | Java services, configuration, database migrations and backend tests |
| [deploy/](deploy/) · [scripts/](scripts/) | Deployment assets, development commands and release tooling |

For source development, install JDK 17, Maven 3.9+, Node.js 22.12+ and npm. From the repository root, run:

```sh
npm ci
npm run dev:all
```

Run `npm run check` for TypeScript, frontend and script tests, lint and formatting. Run `mvn test` for the backend.

### Build the image on the host

To use your local build caches, compile both components and package them with the JRE using the commands below. Generate `.env.local` as in the quick start before launching Compose.

```sh
npm ci
npm run build
mvn -DskipTests package
docker build -f Dockerfile.local -t zerogmcenter:local .
docker compose --env-file .env.local -f compose.local.yaml up -d --no-build
```

For an image with SBOMs and third-party notices, use the root [Dockerfile](Dockerfile). [Third-party notices](scripts/release/NOTICE.md) · [MIT License](LICENSE)
