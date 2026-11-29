# Test Jenkins for gateway integration tests

A disposable, fully local Jenkins used by the gateway's `integration` tests. It is NOT a real
CI server: fixed passwords and a fixed API token are baked into the image. Never expose it
beyond `127.0.0.1`. Images stay local; nothing is pushed anywhere.

Observed Jenkins API behaviour (real responses) is recorded in [API-NOTES.md](API-NOTES.md).

## Quick start

```bash
# once (about 1 minute with a warm Docker cache, a few minutes cold)
bash integration/jenkins/build-snapshot.sh

# the instance used by the tests (compose.test.yaml at the repo root)
docker compose -f compose.test.yaml up -d --wait      # ~6-8 s until healthy
docker compose -f compose.test.yaml down -v

# extra instances, e.g. one per parallel test worker
bash integration/jenkins/run.sh jgw-it-1 18091
bash integration/jenkins/run.sh jgw-it-2 18092
docker rm -fv jgw-it-1 jgw-it-2      # -v also drops the anonymous /var/jenkins_home volume
```

Ports: compose publishes `127.0.0.1:18090 -> 8080`. `run.sh` publishes `127.0.0.1:<hostPort>`.
Do not use 8090 (the gateway itself).

## Images

| Image | What it is |
| --- | --- |
| `jenkins/jenkins:2.580.2-lts-jdk21` | pinned upstream base (JDK 21.0.13) |
| `jgw-test-jenkins:base` (~530 MB) | base + pinned plugins (`plugins.txt`, all transitive deps pinned) + provisioning script + job scripts + local git repo `/srv/git/payments.git`. A fresh container provisions itself on first start and runs the seed builds in the background (~30 s). |
| `jgw-test-jenkins:snapshot` (~755 MB) | base + the provisioned and seeded `JENKINS_HOME` baked in. Ready in ~6 s. |

How the dump works: `JENKINS_HOME` is `/opt/jgw-home`, a non-volume path (the upstream image
declares `VOLUME /var/jenkins_home`, which `docker commit`/derived images would not capture).
`build-snapshot.sh` builds the base image, starts a prep container, waits for
`/opt/jgw-home/.jgw-seeded`, stops Jenkins gracefully, exports the home with
`docker cp prep:/opt/jgw-home - > integration/jenkins/build/jgw-home.tar` and builds
`Dockerfile.snapshot` with `ADD jgw-home.tar /opt/`. Every container from the snapshot gets its
own copy-on-write view of the home, so instances are independent and nothing is restored at start.
The tar (~250 MB) is deleted after the build unless `KEEP_TAR=1`; if kept, ignore
`integration/jenkins/build/` in VCS.

Variables for `build-snapshot.sh`: `BASE_IMAGE`, `SNAPSHOT_IMAGE`, `PREP_CONTAINER`,
`SEED_TIMEOUT` (s), `KEEP_TAR=1`. For `run.sh`: `SNAPSHOT_IMAGE`, `START_TIMEOUT` (s).

Fallback without the snapshot: `docker compose -f compose.test.yaml --profile fresh up -d --build jenkins-fresh`
(same content; seed builds appear ~30 s after start).

## Users and token

| User | Password | API token | Rights |
| --- | --- | --- | --- |
| `gateway-test` | `gateway-test-password` | `11aabbccddeeff00112233445566778899` (name `gateway-integration`, no expiry) | Overall/Administer (like a real personal token) |
| `admin` | `admin-test-password` | none | Overall/Administer |
| `readonly` | `readonly-test-password` | `1100112233445566778899aabbccddeeff` (name `readonly-integration`) | Overall/Read, Job/Read, Job/Discover, View/Read (no Job/Build) |

Anonymous: no permissions (403). Security realm: Jenkins' own user database, signup disabled.
Authorization: matrix-auth (global). CSRF protection: default crumb issuer, enabled. Requests
authenticated with an API token do NOT need a crumb; password-authenticated POSTs do.
A credential `demo-secret-text` (Secret text, value `demo-secret-value-not-real`) exists for the
credentials parameter. Jenkins root URL is intentionally NOT configured, so URLs in responses
follow the request's `Host` header (works for any host port).

The built-in node has 4 executors; there are no agents. The agent port is disabled.

## Jobs

| Full name | Type | Parameters | Purpose |
| --- | --- | --- | --- |
| `demo/freestyle-params` | freestyle | `GREETING` string (`hello`), `NOTES` text (`line one\nline two`), `FLAG` boolean (false), `TARGET` choice (`dev`,`staging`,`prod`), `SECRET_PW` password (`default-secret-pw`) | echoes non-secret params, archives `out/result.txt` (text) and `out/nested/data.bin` (4096 bytes: 0x00..0xFF repeated 16 times) |
| `demo/freestyle-batch` | freestyle | `GREETING` string (`hello`), `NOTES` text, `FLAG` boolean (false), `TARGET` choice (`dev`,`staging`,`prod`) | same build step and artifacts as `freestyle-params`, but without the password parameter (batches refuse jobs with password parameters) |
| `demo/unsupported-params` | freestyle | `NAME` string, `DEPLOY_CREDENTIALS` credentials (default `demo-secret-text`), `UPLOAD` file | parameter types the gateway must reject; never built |
| `demo/pipeline-stages` | declarative pipeline (inline, sandboxed) | `FAIL` boolean (false), `SLEEP_SECONDS` string (`0`) | stages Build/Test/Package; ANSI colours; one 6013-char line `LONGLINE:xxx...:END`; JUnit: 7 tests (6 pass, 1 skipped; with FAIL=true `answerIs42` fails with message+stacktrace and the log has `ERROR: assertion failed: expected 42 but got 41`, build FAILURE in stage Test); artifacts `build/app.txt`, `dist/app.tar.gz`, `reports/*.xml` |
| `demo/long-running` | pipeline | `SLEEP_SECONDS` string (`120`) | prints `tick i/N` every second; for follow/stop tests |
| `demo/big-log` | freestyle | `SIZE_MB` string (`5`) | prints ~SIZE_MB MiB: lines of exactly 100 bytes starting with a 9-digit counter, `NEEDLE: middle of the big log` half way, `BIG-LOG DONE` at the end. `SIZE_MB=100` finishes in ~1 s (log 104,858,142 bytes) |
| `demo/disabled-job` | freestyle, disabled | - | `buildable:false`; POST `/build` returns 409 |
| `demo/serial` | pipeline, no concurrent builds (`DisableConcurrentBuildsJobProperty`, also declared in the pipeline) | `SLEEP_SECONDS` string (`60`) | prints `tick i/N` every second in stage `Work`; while one build runs, further builds wait in the queue (batch stop tests) |
| `demo/drift-params` | freestyle | `GREETING` string (`hello`), `TARGET` choice (`dev`,`staging`,`prod`), `OLD` string (`old-default`), `FLAG` boolean (false) | prints the values it received; the batch rerun tests change these definitions through the script console and restore them |
| `secret/forbidden-job` | freestyle | - | outside the gateway allowlist |
| `platform/payments` | multibranch pipeline (git `file:///srv/git/payments.git`) | - | branch jobs `platform/payments/main` and `platform/payments/feature%2Flogin` (branch `feature/login`: job name contains a literal `%2F`, URL segment `feature%252Flogin`) |

Seed history in the snapshot:

| Job | Builds |
| --- | --- |
| `demo/pipeline-stages` | #1 SUCCESS (FAIL=false), #2 FAILURE (FAIL=true) |
| `demo/freestyle-params` | #1 SUCCESS (GREETING=seeded, TARGET=staging, FLAG=true) with artifacts |
| `demo/long-running` | #1 SUCCESS (SLEEP_SECONDS=3), #2-#6 SUCCESS (SLEEP_SECONDS=1: stage history for the "slower than usual" mark) |
| `demo/serial` | #1 SUCCESS (SLEEP_SECONDS=1) |
| `demo/big-log` | #1 SUCCESS (SIZE_MB=1) |
| `secret/forbidden-job` | #1 SUCCESS |
| `platform/payments/main`, `platform/payments/feature%2Flogin` | #1 SUCCESS each (cause: branch indexing) |

Every instance starts from exactly this state; build numbers and queue ids continue from it.
Tests discover build numbers and queue ids instead of assuming them.

## Timing (approximate)

- `build-snapshot.sh` with the upstream image cached and the plugins downloaded again (~13 s): ~85 s
  in total (base image ~30 s, provisioning + seed builds ~40 s, export + snapshot image ~12 s).
  Without the upstream image: add the time to pull it.
- Snapshot instance until `/login` returns 200: ~6 s; two instances started concurrently: ~6 s each.
- `docker compose -f compose.test.yaml up -d --wait`: ~8 s.

## Files

- `Dockerfile` - base image. `Dockerfile.snapshot` - snapshot image (context: `build/`).
- `plugins.txt` - pinned plugins.
- `init.groovy.d/jgw-provision.groovy` - users, token, security, credential, jobs, seed builds.
  Guarded by `$JENKINS_HOME/.jgw-provisioned`, so it is a no-op on snapshot instances.
- `scripts/*.sh`, `pipelines/*` - build steps and pipeline scripts (baked to `/usr/share/jgw`).
- `build-snapshot.sh`, `run.sh` - see above.
- `API-NOTES.md` - observed REST API behaviour for the gateway implementers.

To change jobs: edit the files above and rerun `build-snapshot.sh`.
