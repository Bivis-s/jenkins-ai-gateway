# Jenkins AI Gateway

A personal, local application for one person and one Jenkins. It runs in Docker on your own machine, is reachable
only from it, and has two equal purposes:

- **A restricted API for a coding agent.** A coding agent (for example Claude Code) gets a documented HTTP API to
  Jenkins and a token of its own. Your Jenkins API token stays in the **vault**, an encrypted file that also holds the
  access policy. The agent reaches only the jobs you allow and the operations you enable. Everything is off by
  default, and every policy change asks for the **master password**, which cannot be recovered.
- **A web UI to launch jobs together.** You put several Jenkins jobs into one batch, fill one merged parameter form
  and launch them with one confirmation. Then you follow the batch stage by stage, stop it, rerun it, save it as a
  template, and download its logs and artifacts as one archive.

Use either purpose alone or both. The UI never grants the agent anything.

![A batch page in the web UI: five runs of four demo jobs with their status and pipeline stages](docs/images/batch-page.png)

*A finished batch on the demo Jenkins used by the tests: every run with its result and pipeline stages.*

## Requirement: the agent must have no access to Docker

**If the agent can reach Docker in any way, do not use the gateway with it.** This is a condition, not a
recommendation. With Docker access the agent can:

- get root in the VM that runs the gateway and read the decrypted Jenkins token from its memory;
- replace the gateway with a modified copy that captures your master password;
- read and change files shared with Docker Desktop, and so leave its sandbox.

Container hardening does not help: the Docker daemon grants any rights on request. Any of these counts as access:

- `docker`, `docker-compose`, `colima`, `podman`, `nerdctl` or `limactl` runs from the agent session, also via
  `sandbox.excludedCommands`;
- the Docker socket is open to the agent (`sandbox.network.allowUnixSockets` or `allowAllUnixSockets`);
- the agent may re-run commands outside the sandbox (`sandbox.allowUnsandboxedCommands` is not `false`);
- an MCP server, plugin or other tool gives it a shell or Docker outside the sandbox;
- the agent runs without a sandbox or in `bypassPermissions` mode.

**Check before the agent gets a token and after every change of its settings:** ask the agent to run `docker ps`. If
it lists containers or asks to run outside the sandbox, do not use the gateway. A refused `docker ps` alone proves
nothing, so check the whole list ([isolation check](docs/agent-isolation.md#isolation-check)). **The gateway cannot
verify any of this.** It only asks you to confirm it at setup and on every agent token you create.

**When it applies:** in full from the moment an agent token exists. Revoking the tokens does not end it: once an agent
with Docker access was connected, treat the Jenkins token and the master password as exposed. If you use only the web
UI and create no agent token, it does not affect you ([what "only the web UI" means](docs/security.md#why-the-agent-must-have-no-access-to-docker)).

**Access to the gateway's files can also resend runs.** Whoever can write `batches.db` can put back an older copy of
a run's stored row and so make a batch with a delay between runs send that run to Jenkins again. This can be repeated
for as long as the batch has runs waiting, needs no unlock while the batch is being sent, and for a batch launched
from the web UI no hourly limit stops it. The gateway does not detect it. Writing that file needs access to the
gateway's Docker volume, which this requirement already rules out for the agent; anything else on your machine that
can use Docker can do it too ([details](docs/security.md#known-limits-and-accepted-risks)).

### Open risk: the unlock page cannot prove it is real

This applies to both uses. While the gateway is not running, any local process that listens on `127.0.0.1:8090`,
an agent included, can show a fake Unlock page and capture your master password
([details](docs/security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway)). Until this is solved:

- open the UI only from your own bookmark `http://127.0.0.1:8090/`, never from a link and not as `localhost`;
- before typing the master password, run `docker compose ps` in your own terminal and check that
  `jenkins-gateway` is running with `127.0.0.1:8090->8080/tcp`;
- stop agent sessions during backup, upgrade and restart, until the vault is unlocked. The only exception is the
  isolation check, and its session must end before the gateway starts;
- make sure the agent cannot listen on port 8090: with the gateway stopped, `nc -l 8090` and
  `python3 -m http.server 8090` run by the agent must both be refused.

### What was verified

**Verified on Linux:** the build, unit tests, integration tests against a disposable Jenkins 2.580.2 LTS, and a manual
end-to-end check in a browser and through the API against a disposable Jenkins. **Not verified:** agent isolation,
on any platform; on native Windows do not use the gateway with Claude Code at all ([platform status](docs/agent-isolation.md#platform-status)).

## What it does

**In the web UI** you browse Jenkins jobs, launch one or several together as a batch, confirm with the master password
(or within a short launch confirmation window), follow the batch's pipeline stages, stop it, rerun all or only the
failed runs, keep templates, download logs and artifacts as one ZIP, review batches an agent saved as drafts, and read
or export the journal. Details: [user guide](docs/user-guide.md).

**For the agent**, with the operations you enable and on the jobs you allow, the agent can read jobs, builds, queue
items, console logs, test reports, pipeline stages and artifacts, wait for a build, read its own rights and history,
see batches and templates whose jobs it may all read, and save a batch as a draft for you to review and launch
(nothing is sent to Jenkins; enabled with the read operations). Five operations change something. You enable them
yourself, one by one or together in their own section, never together with the read operations:

- **trigger a build**, optionally only with parameter values you allow. This trusts everything the job runs: if the
  agent can edit its `Jenkinsfile`, a trigger runs the agent's code;
- **stop a build**, also one the agent did not start;
- **create, rerun and stop a batch**. If the agent may not trigger one of its jobs, nothing is sent and the batch is
  saved as a draft for you.

Responses are checked only for the Jenkins token and the agent tokens; other secrets in logs can reach the agent.
Artifact files are not scanned. All operations: [AGENT_API.md](AGENT_API.md).

**It does not:** create, change or delete jobs and pipelines, delete or replay builds, cancel queue items (except the
queued runs of a batch it stops), run Groovy or Script Console, manage nodes, plugins or credentials, send password,
credentials or file parameters, or forward arbitrary Jenkins API calls. There is no MCP server, OpenAPI or SDK: the
agent uses `curl` and `GET /api/v1/help`. It is not a SaaS, a team server or a multi-user service, not a replacement
for the Jenkins UI, not a proxy for AI models, and not affiliated with the Jenkins project.

## Quick start

You need Docker with Compose v2 and a Jenkins that your machine can reach. Run the commands **yourself, in your own
terminal, not through an agent**, and keep this repository outside every agent's workspace. Every step in detail:
[setup guide](docs/setup.md).

### Web UI only

1. Build and start (there is no ready-made image; the first build takes a few minutes):

   ```bash
   git clone https://github.com/Bivis-s/jenkins-ai-gateway.git
   cd jenkins-ai-gateway
   docker compose up -d --build
   docker compose exec jenkins-gateway cat /data/setup-code
   ```

2. Open `http://127.0.0.1:8090/` and bookmark it. Enter the setup code, choose a master password (at least 12
   characters; **it cannot be recovered**) and tick the Docker confirmation.
3. **Settings → Jenkins connection:** enter the URL, your user name and a Jenkins API token (not your password), then save.
4. **Jobs:** use **Run** or **Add to batch** ([user guide](docs/user-guide.md)).

### With an agent

1. Do the [isolation check](docs/agent-isolation.md#isolation-check) before the agent gets a token. If any part
   fails, or your platform has no documented setup, stop here. End that agent session before the next step.
2. Do steps 1-3 above.
3. **Agent → Operations:** enable what the agent needs (the read operations are a good start: "Select all" and "Enable selected" in the Read section).
4. **Agent → Job access:** allow jobs, for example `team/app/main` (one job) or `team/**` (everything inside a folder).
5. **Agent → Tokens:** tick the Docker confirmation and create a token. It is shown once. Give it to the agent as
   `JENKINS_GATEWAY_TOKEN` ([where](docs/agent-isolation.md#where-to-put-the-settings-and-the-token)), never in a
   repository or `CLAUDE.md`.
6. **Agent → Guide:** copy the snippet into the `CLAUDE.md` of the project where the agent works.
7. In a new agent session, `docker ps` must fail again and the
   [connection check](docs/agent-isolation.md#connection-check-macos) must pass.

After every restart the vault is locked until you enter the master password; agent calls get `423 VAULT_LOCKED`
meanwhile. Back up the whole data volume while the gateway is stopped, and before every upgrade:
[administration](docs/administration.md).

## Documentation

| Document | What is inside |
| --- | --- |
| [Setup guide](docs/setup.md) | Installing, first setup, connecting Jenkins, connecting an agent |
| [User guide](docs/user-guide.md) | The web UI: jobs, batches, launching, tracking, stop, rerun, templates, downloads, drafts, journal |
| [Administration](docs/administration.md) | Unlock and lock, settings, backup and restore, upgrades, troubleshooting |
| [Agent isolation](docs/agent-isolation.md) | Platform status, isolation and connection checks, Claude Code sandbox settings (experimental) |
| [Security model](docs/security.md) | Threat model, guarantees, known limits and accepted risks |
| [Reference](docs/reference.md) | Environment variables, limits, settings, error codes |
| [Agent API](AGENT_API.md) | All agent operations with parameters and examples (generated) |
| [Development](docs/development.md) | Running from source, tests, acceptance criteria, Jenkins requests |
| [Decisions](docs/decisions.md) | Log of design decisions and their reasons |
| [Security policy](SECURITY.md) | How to report a vulnerability |
| [Third-party notices](THIRD-PARTY.md) | Components and their licenses |

## Contributing

Read [AGENTS.md](AGENTS.md) first: the purpose and the security rules for every change, for people and AI agents
alike. Never put tokens, passwords, internal addresses or private build logs in issues, pull requests or commits.

## License and disclaimer

[MIT](LICENSE). The code is provided "as is", without warranty of any kind.

This is a **100% pure vibe-slop product. You have been warned.** The security requirements at the top are not
part of the joke.
