# Development

For contributors. **Read [AGENTS.md](../AGENTS.md) first:** it has the purpose of the project, the security
contract, the package boundaries and the testing and documentation rules that every change is checked against.
The reasons behind the design are in [decisions.md](decisions.md).

```bash
./gradlew build            # compile + unit tests + bootJar
./gradlew test             # unit tests (everything except tag "integration")
./gradlew bootJar          # build/libs/*.jar
```

Unit tests run against an in-JVM fake Jenkins (`com.sun.net.httpserver`) and also assert that forbidden
requests never reach it.

### Integration tests against a real Jenkins

```bash
bash integration/jenkins/build-snapshot.sh            # once: builds jgw-test-jenkins:snapshot
docker compose -f compose.test.yaml up -d --wait       # Jenkins on http://127.0.0.1:18090
./gradlew integrationTest
docker compose -f compose.test.yaml down -v
```

The test Jenkins has fixed test credentials (see `compose.test.yaml`) and must never be exposed beyond
loopback. To use another local test Jenkins with `./gradlew integrationTest`, set the environment variables
`JGW_IT_JENKINS_URL`, `JGW_IT_USER` and `JGW_IT_TOKEN`. The system properties `jgw.it.jenkinsUrl`, `jgw.it.user`
and `jgw.it.token` work only if they are set on the test JVM itself, for example in the VM options of a JUnit run
configuration. Gradle does not pass its own `-D` options to the tests. Observed Jenkins API behaviour is recorded
in [integration/jenkins/API-NOTES.md](../integration/jenkins/API-NOTES.md). Skipped tests do not count as
passed.

The batch tests (`io.jgw.integration.BatchIntegrationTest`) launch, track, stop, rerun and download batches
against the test Jenkins. They use the jobs `demo/freestyle-batch`, `demo/serial` and `demo/drift-params` and the
seed builds of `demo/long-running`, so **rebuild the snapshot after changing anything in `integration/jenkins`**
(an old snapshot lacks these jobs). The rerun test changes `demo/drift-params` through the Jenkins script console
and restores it afterwards. The class takes a few minutes (it waits for real builds); to run only it:

```bash
./gradlew integrationTest --tests io.jgw.integration.BatchIntegrationTest
```

### Acceptance criteria

The tests are built around these criteria, and code and tests cite them by number ("acceptance criterion 10").
Do not renumber them; add new ones at the end.

1. `docker compose up` starts one container; the UI works without external assets; settings and the journal survive
   re-creation of the container.
2. The master password is not on disk. A wrong password, a damaged vault, a lock and a restart give access to no
   operation.
3. The Jenkins token is absent from API and UI responses, process logs, the journal, exceptions and the image.
4. An agent token cannot change the policy, read secrets, create an admin session or enable an operation. An admin
   session without the master password cannot change the policy.
5. A disabled operation and a job outside the allowlist are refused without a single request to Jenkins. Disabling
   an operation and revoking a token apply to the next request.
6. Allowlist bypasses fail: `..`, double encoding, empty segments, letter case, `%2F`, absolute URLs in parameters,
   an arbitrary artifact `path`.
7. A trigger is refused for an unknown parameter, an unsupported type, or a value outside `parameterConstraints`,
   including when the default value is not allowed.
8. A Jenkins redirect to another origin is not followed, and the `Authorization` header does not go there. An invalid
   certificate is rejected.
9. A request with a foreign `Host`, a UI request without a CSRF token, and an API `POST` with a type other than JSON
   are rejected.
10. Changing the SQLite files does not widen rights.
11. An agent that knows only the base address and the token can use `/api/v1/help` and `/api/v1/help/{id}` to
    complete this scenario: find a job, trigger it with parameters, wait for completion, find the cause of the
    failure in the log, download an artifact. The help index fits in 60 lines.
12. Reading a 100 MiB log does not exceed the memory and response size limits; truncation is marked.
13. `AGENT_API.md` and the help responses match the catalog in the code (checked by a test).
14. The requirement that the agent has no access to Docker is the first section of the README, and is present in
    `AGENTS.md`, on the initial setup screen and on the Agent -> Tokens screen; neither setup nor the creation of an agent
    token completes without the confirmation (decision A11). The example
    `settings.json` is verified on a real Claude Code session: `docker ps` from the agent session does not run, a
    request to the gateway succeeds. **The second part is not met** (decision G1).
15. `logs.download` returns the complete log of a finished build byte for byte as Jenkins serves it, and of a running
    build the log up to its first read; a log that contains the Jenkins token or an agent token is withheld, and a log
    larger than the artifact size limit is refused before any byte, without the log being held in memory (decision
    D11).
16. `batches.draft` needs only the read right on every job and sends nothing to Jenkins but the reads of the job
    definitions; a refusal before the draft is stored saves nothing; the per-token draft limit holds, also for
    concurrent calls; the draft is launched only by the administrator in the web UI, with the master password or an
    open launch confirmation window (decision C26).
17. While a build runs, no prefix of the Jenkins token, the Basic credential or an agent token that ends its log is
    returned by `logs.get` (every mode), `logs.download`, `stages.log` or an archive; following a running build with
    `logs.get` range calls returns every byte exactly once, and a finished build's log is complete (decision D12).

### Jenkins requests

The gateway contacts only the origin stored in the vault and builds every path itself from validated parts
(AGENTS.md §2, invariant 8). These are all the Jenkins endpoints it uses; observed behaviour is recorded in
[API-NOTES.md](../integration/jenkins/API-NOTES.md). Paths are relative to the configured Jenkins URL (including
its context path); `/job/<…>` is the job's full name with every segment encoded separately, `<n>` a build number
(for the agent's read operations also a permalink such as `lastBuild`). "Batch launches" means launches from the UI
(also reruns and drafts) and the agent operations `batches.create` and `batches.rerun`; "batch stop" means Stop
batch in the UI and `batches.stop`; "archives" means Download… on a batch page and `batches.download`.

| Method and path | Used by |
| --- | --- |
| `GET /api/json?tree=jobs[…]` (one level) | `jobs.list` without `folder`; Jobs screen at the Jenkins root |
| `GET /api/json?tree=jobs[…jobs[…]]` (up to 8 levels, 20 000 items) | Jobs screen search, Settings -> Job display, "Count matching Jenkins items" on the Agent -> Job access screen, Grant access |
| `GET /job/<…>/api/json?tree=…` | Every request that names a job reads the job first and checks its `fullName` (decision B3): all agent operations with a `job` parameter, `batches.params`, `batches.create`, `batches.draft`, `batches.rerun`, batch launches, tracking, batch stop, stage logs and archives. With `jobs[…]`: `jobs.list` with `folder` and folder browsing on the Jobs screen. With parameter definitions: `jobs.get`, `builds.trigger`, `batches.create`, `batches.draft` (which sends nothing else, decision C26), the launch form, the cart, search results, drift checks before reruns and "Check the jobs in Jenkins" on the Templates screen. With `builds[number,queueId]`: tracking, for a run whose queue item Jenkins has forgotten. With `builds[…]`: `builds.list` |
| `GET /job/<…>/<n>/api/json?tree=…` | `builds.get` (polled while `waitSeconds` lasts), `builds.stop`, `logs.get`, `logs.download`, `tests.get`, `stages.list`, `stages.log`, `artifacts.list`, `artifacts.download`; tracking (status, test summary), batch stop, archives (artifact lists) |
| `POST /job/<…>/build` (job without parameters) or `POST /job/<…>/buildWithParameters` | `builds.trigger`, batch launches; the queue id is read from `Location` |
| `GET /queue/item/<id>/api/json?tree=…` | `queue.get`, `builds.trigger` with `waitForStartSeconds`, tracking, batch stop (before a cancel: the item must still wait for the run's job, taken from `task.url`) |
| `POST /queue/cancelItem?id=<id>` | Batch stop only, for queue items the gateway created for that batch (decision H7) |
| `POST /job/<…>/<n>/stop` | `builds.stop`, batch stop (also when a later tracking pass stops a run of a stopped batch) |
| `HEAD` and `GET /job/<…>/<n>/logText/progressiveText?start=<offset>` | `logs.get` (`HEAD` learns the log size); `HEAD` only: `logs.download` and archives (whether the build still writes its log, decision D12) |
| `GET /job/<…>/<n>/consoleText` | `logs.download` and archives (the `console.log` of each run); read twice, scanned and counted first, then copied (decisions D9, D11); `<n>` is always a number here, never followed by a redirect |
| `GET /job/<…>/<n>/artifact/<relativePath>` | `artifacts.download`, archives; `relativePath` only from Jenkins' own list for that build |
| `GET /job/<…>/<n>/testReport/api/json?tree=…` | `tests.get` |
| `GET /job/<…>/<n>/wfapi/describe` | `stages.list`, `stages.log`, tracking (the stage grid of a batch page), stage log pages |
| `GET /job/<…>/<n>/execution/node/<id>/wfapi/describe` and `GET …/execution/node/<id>/wfapi/log` | `stages.log`, stage log pages |
| `GET /job/<…>/wfapi/runs` | Tracking: the "slower than usual" mark |
| `GET /whoAmI/api/json?tree=…` | Test connection and Save on Settings -> Jenkins connection |
| `GET /crumbIssuer/api/json?tree=…` | Any of the `POST` requests above, only after Jenkins answered it with a 403 crumb challenge |

### Regenerating AGENT_API.md

`AGENT_API.md` is generated from `io.jgw.core.OperationCatalog`; a test fails when it is out of date.
After changing the catalog or the help renderer:

```bash
UPDATE_AGENT_API=true ./gradlew cleanTest test --tests io.jgw.web.help.AgentApiDocumentTest
```

(In the IDE: run `AgentApiDocumentTest` with `-DupdateAgentApi=true`.)

### Multi-arch image

The Dockerfile builds the jar on the build host's platform and picks the SQLite native library per
`TARGETARCH`:

```bash
docker buildx build --platform linux/amd64,linux/arm64 -t jenkins-ai-gateway .
```

Loading a multi-platform image into the local image store needs the containerd image store (Docker
Desktop setting); otherwise add `--push` with a registry tag, or build one platform at a time with
`--load`.

### Repository layout

| Path | Content |
| --- | --- |
| `src/main/java/io/jgw/core` | Contracts: operation catalog, policy, limits, errors (plain Java) |
| `src/main/java/io/jgw/vault` | Encrypted vault, lock lifecycle, admin service |
| `src/main/java/io/jgw/jenkins` | Jenkins client and the Jenkins operations |
| `src/main/java/io/jgw/history` | SQLite journal |
| `src/main/java/io/jgw/batch` | Batches, templates, drafts, reruns, background tracking, archives (`batches.db`) and the batch operations; depends only on `core` (checked by `ArchitectureTest`) |
| `src/main/java/io/jgw/web` | API and UI controllers, security, help |
| `integration/jenkins` | Disposable test Jenkins (image, jobs, API notes) |
| `docs/` | User and contributor documentation; `docs/decisions.md` is the log of design decisions |

## Running from the IDE / `./gradlew bootRun`

Requires JDK 25 (the Gradle toolchain is set to 25). Environment variables:
[reference.md](reference.md#environment-variables).

The bootRun defaults (`127.0.0.1:8090`) match the default allowed hosts, so `./gradlew bootRun` works as is at
`http://127.0.0.1:8090`. If you change the port, add it to `GATEWAY_ALLOWED_HOSTS` (and set
`GATEWAY_PUBLIC_BASE_URL` accordingly). Keep the data directory and the checkout
**outside the workspace of the agent that consumes the gateway**:

```bash
GATEWAY_DATA_DIR=../jenkins-gateway-dev-data ./gradlew bootRun
# or, PowerShell:
#   $env:GATEWAY_DATA_DIR='..\jenkins-gateway-dev-data'; .\gradlew.bat bootRun
```

The setup code is then in `<GATEWAY_DATA_DIR>/setup-code` (the path is also logged at startup). In the IDE,
run `io.jgw.GatewayApplication` with the variables from `config/gateway.example.env` (copy it to e.g.
`config/gateway.local.env`; `*.env` files other than `config/*.example.env` are git-ignored) and the JVM
options `--enable-native-access=ALL-UNNAMED -XX:+DisableAttachMechanism -XX:-HeapDumpOnOutOfMemoryError
-XX:-UsePerfData` (bootRun sets them).

If the data directory is inside the process working directory (for example the default `./data` of a run
from the checkout), the gateway logs a `WARNING` at startup: set `GATEWAY_DATA_DIR` to a directory outside
the checkout and outside every agent workspace.

Only one process may use a data directory at a time (`.lock`); a second one fails at startup.
