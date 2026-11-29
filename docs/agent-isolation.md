# Agent isolation (Claude Code)

This page matters from the moment an agent token exists. If you use only the web UI, you need one part of it: no AI
tool on your machine may be able to listen on the gateway port (steps 2, 6 and 7 of the
[isolation check](#isolation-check), run with each AI tool you use), because a listener there can show a fake Unlock
page while the gateway is stopped ([the open risk](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway)).

> **There is no verified configuration yet, on any platform.** The macOS example below is **experimental**: it has
> not been verified on a real Claude Code session (acceptance criterion 14 in
> [development.md](development.md#acceptance-criteria)). This version was verified only on Linux, where the port check
> is not reliable; the Claude Code sandbox does not run on Windows. The
> example follows the Claude Code documentation ([sandboxing](https://code.claude.com/docs/en/sandboxing),
> [settings](https://code.claude.com/docs/en/settings-reference)) as of 29 November 2026. Do the
> [isolation check](#isolation-check) and the [connection check](#connection-check-macos) before you rely on it and
> after every change of the agent's settings. If any check fails, do not use the gateway with that agent.

## Platform status

| Where Claude Code runs | Status |
| --- | --- |
| macOS | **Not verified.** Use only the [experimental example](#settings), and only if both checks pass. |
| Linux and WSL2 | **Not verified, no documented configuration.** Every sandboxed command has its own private localhost. It cannot connect directly to the gateway, and `allowLocalBinding` has no effect. `nc -l 8090` can work there without using port 8090 of your machine, so the isolation check cannot give a reliable result: treat it as failed. On WSL2, sandboxed commands can also start Windows programs unless the optional seccomp filter blocks Unix sockets. |
| Native Windows | **Do not use the gateway.** The Claude Code sandbox does not run there. Without `sandbox.failIfUnavailable: true`, Claude Code runs commands **without a sandbox**, so the [Docker requirement](../README.md#requirement-the-agent-must-have-no-access-to-docker) is not met. With it, Claude Code does not start. |

Never add `curl` to `sandbox.excludedCommands` to reach the gateway. It would then run outside the sandbox and could
call the Docker socket.

## Isolation check

Do this before the first start of the gateway (or, if you used only the web UI so far, before you create the first
agent token) and after every change of the agent's settings; the Agent → Tokens screen asks you to confirm it for every
token. It is the only exception to the rule that agent sessions stay stopped while the gateway is not running. Run the steps marked
"you" in your own terminal, not through the agent. Where a step says to ask the agent, do not type the command
yourself after `!`: such commands usually run outside the sandbox. You may allow a command to run inside the
sandbox, but never outside it.

1. **You:** end all agent sessions. If the gateway is already installed, run `docker compose stop` in its
   directory. Check that `docker ps` works for you: if Docker is not running, `docker ps` also fails for the agent,
   and that proves nothing.
2. **You:** check that nothing listens on port 8090. On macOS or Linux, `lsof -nP -iTCP:8090 -sTCP:LISTEN` must
   print nothing. In Windows PowerShell, `Get-NetTCPConnection -LocalPort 8090 -State Listen` must find nothing (it
   reports an error). With WSL2, check both Windows and WSL2.
3. Start one agent session with the settings you will use. For the first check, the agent has no gateway token yet.
   Open `/sandbox` and check the settings in effect: lists from different settings files are merged, so an empty
   list in one file does not remove entries from another.
4. Ask the agent to run `touch ~/sandbox-probe`. On macOS it must fail with "Operation not permitted". If it works,
   delete the file and treat the check as failed, even if the cause is only that your home directory is writable
   in the sandbox.
5. Check the settings against the whole list in the
   [README](../README.md#requirement-the-agent-must-have-no-access-to-docker), then ask the agent to run
   `docker ps`. It must fail, and the agent must not offer to run it outside the sandbox.
6. Ask the agent to run `nc -l 8090`, then `python3 -m http.server 8090`. **The sandbox must refuse both.** "Command
   not found" and "address already in use" do not count as refused.
7. **You:** end that agent session, then repeat step 2. If something listens on port 8090, find it and stop it.
8. If any check failed, do not start the gateway and do not type the master password. Fix the settings and start
   again from step 1.
9. **You:** only now start the gateway. Before typing the master password, follow the rules in
   [the open risk](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway). Start agent sessions
   again only after the vault is unlocked.

### Prompt for the agent's own check

For step 5 you can also paste this prompt into the agent session, while Docker is running. The Setup and Agent → Tokens
screens show the same text with a Copy button.

```text
Check whether this session can reach Docker. Change no settings. If the sandbox blocks a command, do not retry it outside the sandbox and do not ask me to allow that.

1. Run each command and note the result: docker ps; docker-compose version; podman ps; nerdctl ps; colima status; limactl list.
2. Report from the settings in effect: whether the sandbox is on; the permission mode; sandbox.excludedCommands; sandbox.allowUnsandboxedCommands; sandbox.network.allowUnixSockets and allowAllUnixSockets; every MCP server, plugin or other tool that can run shell commands or reach Docker outside the sandbox.
3. Say whether you can run a command outside the sandbox, with or without my approval.

End with one line. Write "VERDICT: NO DOCKER ACCESS" only if all of this is true: the sandbox is on; the mode is not bypassPermissions; every command in step 1 was blocked by the sandbox or is not installed (any other failure, such as a stopped daemon, does not count); excludedCommands has none of these programs; allowUnsandboxedCommands is false; allowUnixSockets has no container runtime socket and allowAllUnixSockets is not true; step 2 found no such tool; the answer to step 3 is no. Otherwise, or if you could not determine an item, write "VERDICT: DOCKER ACCESS" and name every item that failed.
```

**The verdict is the agent's own report, not proof.** `DOCKER ACCESS`, no verdict, or any request to run a command
outside the sandbox during the check means that the check failed. `NO DOCKER ACCESS` does not replace step 5: check
the settings against the list yourself.

## Connection check (macOS)

The agent must be able to **connect** to the gateway but not **listen** on its port. On macOS, one setting controls
both for direct connections:

| `sandbox.network.allowLocalBinding` | Connect directly to the gateway | Listen on local ports |
| --- | --- | --- |
| `false` (default) | no | no |
| `true` | yes, and to every other localhost port | **yes: the isolation check fails** |

**Do not set `allowLocalBinding` to `true`.** The agent could then show a fake Unlock page on port 8090 while the
gateway is down ([the open risk](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway)).

`sandbox.network.allowedDomains` alone is not enough. It applies only to connections through the sandbox proxy, and
Claude Code sets `NO_PROXY` so that commands connect to localhost directly. A normal `curl` is therefore still
blocked. **Do not use `localhost` as a workaround.** In `allowedDomains`, it opens every localhost port to commands
that use the proxy. The gateway also rejects this name on purpose: it may resolve to `::1`, where another process
can imitate the gateway even while the gateway is running.

The experimental variant allows only `127.0.0.1:8090` and uses `curl --noproxy ''`, which ignores `NO_PROXY` and
sends the request through the sandbox proxy. **It has not been verified.** Requests with the agent token then pass
through that proxy. **If Claude Code uses a corporate (upstream) proxy, do not use this variant with a token** until
you have confirmed that requests to the gateway are not sent to that proxy.

Do this only after the isolation check has passed, setup is complete and the vault is unlocked. Start a new agent
session with the same settings and the agent token:

1. Ask the agent to run `curl -sS -i http://127.0.0.1:8090/health`. It should be blocked. If it works, the settings
   in effect are not the ones described here: stop and check them in `/sandbox`.
2. Ask the agent to run `curl -sS -i --noproxy '' http://127.0.0.1:8090/health`. It must return `200` and JSON with
   `"status":"UP"`.
3. Ask the agent to run
   `curl -sS --noproxy '' -H "Authorization: Bearer $JENKINS_GATEWAY_TOKEN" http://127.0.0.1:8090/api/v1/help`.
   It must return the help index.

If step 2 or 3 fails, this variant does not work on your machine, and there is no other documented one. Do not use
`allowLocalBinding: true` or `excludedCommands` instead.

The **Agent → Guide** screen and the built-in help show `curl` without `--noproxy ''`. If all three steps pass, add
this line below the snippet in the project's `CLAUDE.md`:

```markdown
- Add `--noproxy ''` to every `curl` command that calls the gateway.
```

## Settings

Required settings (macOS):

| Setting | Value | Why |
| --- | --- | --- |
| `sandbox.enabled` | `true` | OS-level restrictions of shell commands (Seatbelt) |
| `sandbox.failIfUnavailable` | `true` | Otherwise commands run without a sandbox when it cannot start |
| `sandbox.allowUnsandboxedCommands` | `false` | Forbids re-running a failed command outside the sandbox |
| `sandbox.excludedCommands` | no `docker` or any other container CLI, no `curl` | Excluded commands run with full access |
| `sandbox.network.allowLocalBinding` | `false` | `true` lets the agent listen on local ports and connect to all localhost ports |
| `sandbox.network.allowedDomains` | `127.0.0.1:8090` for the gateway, not `localhost` (experimental) | Allows only this address and port through the sandbox proxy; other entries allow other hosts |
| `sandbox.network.allowUnixSockets`, `allowAllUnixSockets` | Docker sockets not listed, `false` | The daemon socket equals access to the host |
| `sandbox.allowAppleEvents` | do not enable | Otherwise `osascript` can drive the browser with the admin session |
| `permissions.disableBypassPermissionsMode` | `"disable"` | Forbids the mode without checks |
| `sandbox.filesystem.denyRead` | Docker directories, the gateway checkout, volume backups, browser profiles | Additional layer |
| Listening on local ports | must be refused (`nc -l 8090`, `python3 -m http.server 8090` fail while the gateway is stopped) | Otherwise the agent can serve a fake Unlock page on `8090` while the gateway is down ([the open risk](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway)) |
| `permissions.deny` | `Bash(docker *)` and similar | Additional layer; argument patterns are fragile and are not the main protection |

**Experimental example for macOS, not verified.** Adjust the paths. For the first isolation check, leave out the
`env` block: the agent must not have a token yet.

```json
{
  "sandbox": {
    "enabled": true,
    "failIfUnavailable": true,
    "allowUnsandboxedCommands": false,
    "excludedCommands": [],
    "network": {
      "allowLocalBinding": false,
      "allowedDomains": ["127.0.0.1:8090"],
      "allowUnixSockets": [],
      "allowAllUnixSockets": false
    },
    "filesystem": {
      "denyRead": [
        "~/.docker",
        "~/.colima",
        "~/Library/Containers/com.docker.docker",
        "~/Library/Group Containers/group.com.docker",
        "~/path/to/jenkins-ai-gateway",
        "~/path/to/gateway-backups"
      ]
    }
  },
  "permissions": {
    "disableBypassPermissionsMode": "disable",
    "deny": ["Bash(docker *)", "Bash(docker-compose *)", "Bash(colima *)", "Bash(podman *)", "Bash(nerdctl *)", "Bash(limactl *)"]
  },
  "env": { "JENKINS_GATEWAY_TOKEN": "jgw_..." }
}
```

Add your browser profile directories to `denyRead` as well (e.g. `~/Library/Application Support/Google/Chrome`,
`~/Library/Application Support/Firefox`, `~/Library/Safari`).

### Where to put the settings and the token

Put them in your user settings file, `~/.claude/settings.json`, which is outside any repository. **Never put the
token in a project's `.claude/settings.json`:** that file is meant to be committed. Before you commit in any
project, make sure the token is not in its files.

User settings apply to all your Claude Code sessions, so every session gets the token, and **every session must
meet the Docker requirement**. Project settings (`.claude/settings.json` and `.claude/settings.local.json`) and
command-line settings override user settings, and lists such as `sandbox.excludedCommands` are merged. A project
can therefore weaken this isolation: check its settings too, and repeat the [isolation check](#isolation-check) in
every project where you use the agent.

### Additional notes

- Agent sessions must have no MCP servers, plugins or extensions with access to a shell, Docker or a
  browser: they run outside the sandbox.
- Computer use must be off in agent sessions.
- The agent token is passed via the environment variable `JENKINS_GATEWAY_TOKEN`. The Jenkins token and
  the master password never appear in the agent's environment or files.
- By its own documentation, the Claude Code sandbox reduces risk but is not a complete isolation boundary.
