# zeroGmCenter

[中文版](README.md)

zeroGmCenter is an open-source operations platform for teams running multiple games. It centralizes identity, permissions, approvals and auditing while letting each game keep its own APIs and data model. Start with one title and reuse pages, workflows and reports as you connect more games to the same console.

## Platform capabilities and use cases

| Use case | What the platform provides |
| --- | --- |
| Set up a single game | Docker Compose provides a single-container H2 setup for evaluation and a persistent MySQL setup. The console includes character lookup, mail, announcements, redeem codes and support tickets. Game-specific operations call the endpoints you configure. |
| Manage several titles | Configure endpoint routing and data access by game, environment, channel and server. A platform team maintains tenants, roles and approval workflows. Each project uses the shared tools within its own access scope. |
| Build custom views | Combine forms, tables and action buttons into pages backed by registered endpoints or saved queries. Published pages let users view data and run authorized actions in the selected game and environment. |
| Analyze operational data | Map tables, collections or indexes to datasets, then define field names, masking and access rules. Users can filter and group authorized data, save queries as report views and add charts to dashboards. |
| Extend the console | Import endpoints from OpenAPI descriptions and review the field mappings. Versioned plugin manifests declare module dependencies and permissions. Each tenant can install, upgrade or disable modules. |

## Data sources and metadata mapping

MySQL, TimescaleDB, ClickHouse, MongoDB and Elasticsearch expose a common query interface through business datasets. An administrator inspects source metadata, maps physical columns or document fields to stable business fields, and sets display names, descriptions, access rules and game scope. Reports express filters, groups and metrics in those business fields. The platform selects a route for the current scope, and its connector runs the aggregation at the source.

For example, two games can expose the same character fields with the following mappings:

| Business field | Game A · ClickHouse column | Game B · MongoDB field |
| --- | --- | --- |
| Character level (integer) | `role_level` | `level` |
| Sample time (timestamp) | `snapshot_at` | `sampleTime` |
| Online status (boolean) | `is_online` | `online` |

Both games can then filter by character level and group by sample time and online status. Each query runs against the selected game's route within the reader's authorized scope. Registered HTTP GET endpoints can also supply detail records and support full exports when they signal the last page. The five database connectors listed above support grouped aggregation. [Data sources and routing](docs/data-platform-operations.md)

## Worked example: share a daily character status report

A local integration check used 24 MySQL sample records to answer two questions for one game server. How many online and offline records were there each day, and how many had a recorded balance?

1. **Define the metrics.** The administrator restricted the dataset to server 11. The report author selected characters at level 15 or above, grouped by UTC day and online status, and counted both records and non-null balances. The sample produced two groups of two records each. Their non-null balance counts were one and two.
2. **Save the view.** The author saved a line chart with a title, units and display precision. Reopening it restored the chart. Switching back to the table exposed the underlying values, and drilling into a group retained the server restriction.
3. **Share with a team.** The author can choose team sharing when saving the query. Members open the view from the query library, run it with their current project, data and field permissions, or save a personal copy. In the integration check, revoking data access caused the next preview to return HTTP 403. Revoking project sharing removed the original view from the recipient's library.

[Saving and sharing queries](docs/data-platform-operations.md#保存共享与重复使用查询) · [Page and operation contracts](docs/operations.md) · [Plugin extensions](docs/plugins.md)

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
