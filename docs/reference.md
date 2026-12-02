# Reference

Configuration, limits, settings and error codes. The agent operations themselves are described in
[AGENT_API.md](../AGENT_API.md).

## Environment variables

The process reads these variables (see `src/main/resources/application.yaml` and
[config/gateway.example.env](../config/gateway.example.env)). The Jenkins connection and the access policy are
never configured here, only in the admin UI. With Docker Compose, set them in the `environment` block of
`compose.yaml`.

| Variable | Default (bootRun) | In the image | Meaning |
| --- | --- | --- | --- |
| `GATEWAY_BIND_ADDRESS` | `127.0.0.1` | `0.0.0.0` | Listen address |
| `GATEWAY_PORT` | `8090` | `8080` | Listen port (compose publishes the container's `8080` as `127.0.0.1:8090`) |
| `GATEWAY_ALLOWED_HOSTS` | `127.0.0.1:8090` | same | Exact `Host` header values accepted (comma-separated); anything else gets 400 |
| `GATEWAY_PUBLIC_BASE_URL` | `http://127.0.0.1:8090` | same | Origin shown to the agent in `/api/v1/help`, `/api/v1/help/{id}`, the Agent guide and the `CLAUDE.md` snippet. Must be `http://` with host `127.0.0.1`, `localhost` or `[::1]`, optional port, no path/query/user info; otherwise the gateway refuses to start |
| `GATEWAY_DATA_DIR` | `./data` | `/data` | Data directory (vault, journal, batches); a relative path is relative to the working directory |

## Protective limits

Changed only by the administrator (Settings screen). Truncation is always explicit: the `truncated` field
of JSON responses or the `X-Gateway-Truncated` header. "Applies to" says what a limit restricts: agent calls to
`/api/v1` (agent), your own work in the web UI such as browsing, launches, tracking and downloads (UI), or both. The
Settings screen shows the same as badges and explains every limit behind its "?".

| Limit | Default | Minimum | Maximum | Applies to |
| --- | --- | --- | --- | --- |
| Connect / operation timeout | 5 s / 30 s | 1 s / 1 s | 60 s / 120 s | agent, UI |
| Build triggers | 30 per hour | 1 per hour | 200 per hour | agent |
| Build stops | 30 per hour | 1 per hour | 100 per hour | agent |
| Concurrent operations / downloads | 4 / 2 | 1 / 1 | 16 / 4 | agent, UI (counted together; downloads: `artifacts.download`, `logs.download`, batch archives) |
| Log chunk per request | 64 KiB | 1 KiB | 1 MiB | agent (`logs.get`, `stages.log`; not `logs.download`), UI (stage log) |
| Log scanned for `grep` and `tailLines` (from the end of the log) | 20 MiB | 1 MiB | 200 MiB | agent |
| Artifact size | 2 GiB | 1 MiB | 4 GiB | agent (`artifacts.download`, the complete log of `logs.download`), UI (batch archives) |
| Artifact download time | 10 min | 1 min | 60 min | agent (`artifacts.download`, `logs.download`) |
| List page size | 50 | 1 | 500 | agent |
| Runs in one batch | 15 | 1 | 50 | agent, UI (cart, launch form, templates) |
| Unlaunched agent drafts per token | 20 | 1 | 100 | agent |
| Batch archive size | 2 GiB | 1 MiB | 16 GiB | agent, UI |
| Batch archive download time | 30 min | 1 min | 120 min | agent, UI |
| JSON request body | 64 KiB, nesting depth 16 | fixed | fixed | agent |

Rate and concurrency counters are kept in memory and reset when the process restarts. The hourly limits
count only triggers and stops that sent (or may have sent) the request to Jenkins: a call refused by the
parameter checks, an unknown job or build, a constraint violation, or a stop of a build that is not
running does not use up the budget. The check itself happens before Jenkins is contacted, so an
over-budget call never reaches Jenkins.

The agent's batch operations use the same hourly windows (they are shared by all agent tokens): `batches.create`
and `batches.rerun` need one trigger entry per run, and `batches.stop` one stop entry per queued or running run. The
whole batch must fit in what is left of the hour, otherwise nothing is stored or sent (`RATE_LIMITED`); entries of
runs that sent nothing are given back. A batch with more runs than "Runs in one batch" is refused with
`LIMIT_EXCEEDED`, and so is a draft beyond "Unlaunched agent drafts per token". `batches.draft` sends nothing and uses
no hourly entry; "Runs in one batch" and "Unlaunched agent drafts per token" apply to it (checked before anything is
stored), and its drafts count together with the drafts of refused `batches.create` and `batches.rerun` calls.

`logs.download` returns the complete console log of one build: a log larger than the artifact size limit is refused
with `LIMIT_EXCEEDED` before the transfer, the whole call is bounded by the artifact download time, and it takes one
of the concurrent download slots like `artifacts.download`. The log chunk limit does not apply to it.

Of a running build, `logs.get`, `logs.download`, `stages.log`, archives and the stage log page leave out the last bytes
written so far: one byte less than the longest secret the gateway scans for (the Jenkins API token, the Basic
credential of the Jenkins user, agent tokens), at least 46 bytes. `logs.get` holds back only the unfinished last line
within them. This is derived from the connection, not a setting (decision D12).

Batch archives (Download… on a batch page, see the [user guide](user-guide.md#downloading-logs-and-artifacts)):
each artifact is limited by the artifact size and by what is left of the batch archive size; a file that does not
fit is skipped and listed in `manifest.txt` with the limit that was reached first. The archive size counts the
uncompressed files, not the manifest. A file of unknown size that grows past a limit, or the batch archive download
time running out, aborts the download. One archive download takes one of the concurrent download slots: a download
in the web UI waits up to 10 seconds for a free one, while the agent's `batches.download` is refused at once with
`RATE_LIMITED` when none is free (like every agent call).

## Administrator settings

Stored in the vault and changed only with the master password (Settings screen).

| Setting | Default | Range |
| --- | --- | --- |
| Journal retention | Forever | Forever, 1 year, 90 days, 30 days |
| Journal size limit (database + write-ahead log) | 1 GiB | 100 MiB to 10 GiB |
| Launch confirmation window | 10 min | 0 to 30 min |

The launch confirmation window is saved together with the protective limits and applies only to the UI
([user guide](user-guide.md#confirmation-master-password-or-launch-window)).

See [journal retention and size](administration.md#journal-retention-and-size) for what the journal settings delete and when.

These settings are stored in `batches.db` instead and changed with the admin session alone, because they grant nothing
(Settings, Batches tab, saved together):

| Setting | Default | Range |
| --- | --- | --- |
| Poll interval (how often the gateway asks Jenkins about unfinished batches, yours and the agent's; an open batch page refreshes as often) | 10 s | 3 to 30 s |
| Suggest a delay for batches with at least (a launch form with at least this many runs opens with "Delay between runs" ticked) | 10 runs | 2 to 1000 runs |
| Suggested delay (prefilled when "Delay between runs" opens ticked) | 60 s | 1 to 3600 s |

The two delay settings are suggestions, not limits: defaults of your launch form and a recommendation shown to the agent (`me.get`,
`batchDelay`; the built-in defaults when they cannot be read). The delay of a batch itself is 1 to 3600 whole seconds, or none.

## Job names and rules

- A job name has 1 to 20 segments separated by `/`, each of 1 to 255 characters.
- Refused: empty segments (so no leading, trailing or double `/`), `.` and `..` segments, the characters `\`, `?`,
  `#` and `;`, control characters, Unicode format characters (such as bidirectional overrides), the line and
  paragraph separators, and text that is not valid Unicode (unpaired surrogates).
- Nothing is decoded or normalized: `%2F` and `%2e%2e` are literal characters, case matters, spaces are not trimmed.
- A rule's jobs are a job name (exact), a folder name followed by `/**` (everything below the folder, not the
  folder itself), or `**` alone (all jobs; saving it with rights needs a separate confirmation, decision B8). Other
  wildcards (`*`, `a/**/b`, `**/x`, `/**`) and regular expressions are refused.
- At most 200 allowlist rules.

## Fixed values

| What | Value |
| --- | --- |
| Master password | at least 12 characters |
| Jenkins API token | at least 20 characters |
| Agent token | `jgw_` and 256 random bits in base64url without padding (43 characters); only its SHA-256 digest is stored |
| Agent tokens | at most 50, names 1 to 64 characters, unique |
| Jobs screen search | first 200 matches, up to 8 folder levels and 20 000 items; definitions of the first 20 matching jobs are checked |
| "Slower than usual" mark | longer than twice the median of the same stage in the job's last 5 completed builds, and longer than that median plus one minute |
| Tracking a run whose queue item Jenkins forgot | searched among the job's last 100 builds, otherwise "unknown" |
| Batches screen | 25 batches per page |
| Templates | at most 500; name at most 120 characters, description at most 1000; at most "Runs in one batch" jobs |
| Admin session | 15 minutes idle, 1 hour after sign-in at most |
| Setup and unlock page sessions | 2 minutes idle, at most 2000 (the oldest is dropped) |
| Jenkins connection test | 6 per minute |
| Password attempts | 10 per minute each for sign-in (setup, unlock) and for re-entry (policy changes) |
| Failed agent token checks | 20 per minute, then `429` ([details](security.md#limits-on-attempts)) |

## Error codes

Every error is JSON: `{"requestId", "code", "message", "field", "hint"}`. Per-operation errors, parameters
and examples: [AGENT_API.md](../AGENT_API.md) (generated from the code; do not edit by hand).

| Code | HTTP | When |
| --- | --- | --- |
| `VAULT_LOCKED` | 423 | Vault locked, not set up or `BLOCKED` (see [Troubleshooting](administration.md#troubleshooting)) |
| `UNAUTHORIZED` | 401 | Token missing, invalid, revoked or expired |
| `FORBIDDEN` | 403 | Operation disabled, or job outside the allowlist / without the needed right, or a launch parameter value not allowed by the rule. For `batches.create` and `batches.rerun` the batch was then saved as a draft for the administrator (the message names it); `batches.draft` saves nothing then |
| `INVALID_ARGUMENT` | 400 | Parameter schema violated (`field` names it); also a wrong `Content-Type`, a disallowed `Host`, and (with HTTP 405) a wrong HTTP method |
| `NOT_FOUND` | 404 | Jenkins does not know the job, build, artifact or queue item (only after the allowlist check); for `stages.log` the hint lists the build's stages. Also an unknown API route or an unknown operation id in `GET /api/v1/help/{id}`, and a batch or template that does not exist or has a job the agent may not read (both answered the same way) |
| `AMBIGUOUS` | 409 | The request matches more than one object, e.g. several stages with the same `stageName` (the hint lists the candidates) |
| `PARAMETERS_CHANGED` | 409 | `batches.rerun`: the job definitions changed in Jenkins since the batch ran; the hint lists the changes without values. Repeat with `acceptChanges: true` |
| `UNSUPPORTED_OBJECT` | 422 | Unsupported parameter type, no Pipeline Stage View plugin, no test report |
| `LIMIT_EXCEEDED` | 413 | Size limit exceeded |
| `RATE_LIMITED` | 429 | Rate or concurrency limit exceeded, too many failed token checks (see [Limits on attempts](security.md#limits-on-attempts)), or this agent token is paused after several withheld responses (see [journal under load](security.md#journal-under-load)) |
| `UPSTREAM_AUTH` | 502 | Jenkins rejected the stored credentials |
| `UPSTREAM_ERROR` | 502 | Other Jenkins error, forbidden redirect, secret found in a response, Jenkins connection not configured, or an internal gateway error (see the gateway log) |
| `TIMEOUT` | 504 | Operation timeout |
