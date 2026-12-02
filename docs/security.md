# Security model

A personal Jenkins API token usually has broad rights that cannot be narrowed in Jenkins; giving it to an agent gives
the agent all of them. The gateway keeps the token and checks every agent request against your rules before it
contacts Jenkins.

What the gateway protects, under which conditions, and what it does not protect against. The rules every user must
follow are at the top of the [README](../README.md). The rules the code must keep are the invariants in
[AGENTS.md, section 2](../AGENTS.md#2-security-contract-invariants).

## Why the agent must have no access to Docker

What counts as access and how to check it: [README](../README.md#requirement-the-agent-must-have-no-access-to-docker).
Access to the Docker daemon gives the agent:

- root inside the VM that runs the gateway: it enters the container with `docker exec --privileged`, or starts a
  privileged sibling container, and reads the decrypted Jenkins token from the process memory;
- a way to replace the gateway: it stops the container and starts a modified image on the same port and volume, and
  you type the master password into a fake unlock page;
- read and write access to the macOS files that Docker Desktop shares with containers. This bypasses the read
  restrictions of the agent's settings and lets it run code outside the sandbox, for example via `~/.zshrc`.

Hardening the container (non-root, no capabilities, read-only) does not help: the daemon grants any rights on
request. These are settings on your side ([agent isolation](agent-isolation.md)), and **the gateway cannot verify
them.** It asks you to confirm them at setup and on every agent token you create.

**Scope.** The requirement applies in full from the moment an agent token exists. Revoking all agent tokens does not
end it: if an agent with Docker access was ever connected, treat the Jenkins token and the master password as exposed
(rotate the Jenkins token, change the master password, rebuild from a clean checkout). If you use only the web UI and
create no agent token, it does not affect you. "Only the web UI" also means that no AI tool drives or reads the
browser profile used for the gateway: with the admin session it can launch jobs during the
[launch confirmation window](#launch-confirmation-and-stop) and read the journal.

## Open risk: the unlock page cannot prove it is the gateway

This applies to both uses (decision G2). Any local process, an agent included, that listens on `127.0.0.1:8090` while
the gateway is **not** running (restart, upgrade, backup, Docker Desktop start) can show a copy of the Unlock page and
capture the master password. A plain-HTTP page on loopback cannot prove its identity. Reduce the risk:

- **Open the UI only through your own bookmark `http://127.0.0.1:8090/`.** Never follow a link to the gateway from
  agent output, a Jenkins log, a chat or a document, and do not use `localhost`.
- **Before typing the master password, run `docker compose ps`** in your own terminal and check that
  `jenkins-gateway` is running with `127.0.0.1:8090->8080/tcp`. If it is not, nothing on port 8090 is the gateway.
- **Stop agent sessions during backup, upgrade and restart,** and start them again only after the unlock. The only
  exception is the [isolation check](agent-isolation.md#isolation-check): end its session and check that port 8090 is
  free before you start the gateway.
- **The agent must not be able to listen on local ports.** With the gateway stopped, `nc -l 8090` and
  `python3 -m http.server 8090` run by the agent must both be refused. Claude Code's
  `sandbox.network.allowLocalBinding: true` allows exactly this on macOS. On Linux and WSL2 this check is not reliable
  ([platform status](agent-isolation.md#platform-status)).

## Threat model

| Who | What they may try | What stops it |
| --- | --- | --- |
| The agent (same OS user, in the Claude Code sandbox) | Get the Jenkins token, widen its rights, call forbidden operations or jobs | Separate gateway token; policy only in the encrypted vault; every check before any Jenkins request; master password on every policy change |
| Other local processes | Call the API without a token, guess a token or the master password | Mandatory agent token, attempt limits, Argon2id |
| Web pages in your browser | CSRF against localhost, DNS rebinding, framing, injected markup | Exact `Host` check, CSRF token, `SameSite=Strict`, no CORS, mandatory `Authorization` on the API, strict CSP |
| Content of Jenkins responses | Prompt injection via logs, XSS in the UI, redirecting a request elsewhere | Responses are data; UI escaping; no redirects for API calls (artifact downloads: at most 3, within the build's artifact path on the configured origin); warning in the help |
| Theft of the disk, volume image or backup | Extract the Jenkins token | Encrypted vault; the master password is never stored |

Besides the Docker requirement, the guarantees assume that the agent cannot write to the gateway checkout or image,
cannot read the browser profile or drive a browser with an active admin session, cannot listen on local ports, and
cannot read Docker Desktop's VM disk or volume backups.

Every response carries `Content-Security-Policy: default-src 'self'; form-action 'self'; base-uri 'none';
frame-ancestors 'none'`, `Referrer-Policy: no-referrer`, `Cache-Control: no-store` and
`X-Content-Type-Options: nosniff`, and never CORS headers. Error responses never contain the Jenkins URL, credentials
or stack traces. The agent's `GET /api/v1/status` never returns the Jenkins URL, user name or allowlist rules.

## Vault and data

| Encrypted vault (`vault.bin`) | Not in the vault |
| --- | --- |
| Jenkins URL, user name, API token, CA PEM, browser URL | Journal (`journal.db`): metadata in plain text, launch parameter values encrypted with a key from the vault |
| Operation switches, allowlist rules and parameter constraints | Batch storage (`batches.db`): batches, templates, cart, display settings; run values encrypted with a key from the vault |
| Protective limits and administrator settings | |
| Agent token digests, names and expiry; journal key and batch key | |

- The vault is the only source of policy. Changing, deleting or replacing `journal.db` or `batches.db` cannot widen
  any rights.
- Argon2id derives a key from the master password; it protects a random data key that encrypts the vault with
  AES-256-GCM. Every encryption uses a fresh 96-bit nonce, and its authenticated data covers its purpose and the file
  header, so a changed header makes decryption fail. The file is written atomically.
- The vault is locked after every restart; no key is on disk and there is no automatic unlock.
- An integrity failure, an unknown format, KDF parameters out of bounds, or a missing vault file while the
  initialization marker exists makes the vault `BLOCKED`. It is never repaired or re-created automatically.
- Lock rejects new calls, cancels running ones, ends admin sessions and wipes key and secret buffers. One process
  holds an exclusive lock on the data directory.

## Admin sessions

An admin session ends after a short idle time and at the latest 1 hour after sign-in
([reference](reference.md#fixed-values)). Neither locks the vault or stops the agent; sign in again on the Unlock
screen. The session cookie is `HttpOnly` and `SameSite=Strict`, and the session id never appears in a URL.

**Policy changes** need the master password, checked again inside the vault together with the form's revision (a form
opened before another change is refused). Wrong passwords count toward the re-entry limit. Policy changes are:

- the Jenkins connection (URL, user name, API token, CA certificate, plain-HTTP mark) and the browser URL;
- the operation switches;
- the allowlist rules, including **Grant access**;
- the protective limits and the launch confirmation window;
- the journal retention and size limit, because shortening them deletes records;
- creating and revoking agent tokens (creating also needs the Docker confirmation);
- changing the master password.

**Without the master password** a signed-in session can lock, sign out, test the Jenkins connection, read Jenkins for
the Jobs screen, change the Job display settings and the Batches settings (Poll interval, the suggested delay between
runs), fill the cart, save, clone and delete templates, delete finished batches, download batch archives, and open and export the journal. None of these grants
rights. The journal export and details contain decrypted trigger parameter values, so a stolen session can read them.

### Launch confirmation and stop

- A UI launch needs the master password, or an open launch confirmation window that a correct password opened in the
  same session.
- The window is only a time stamp in server memory for that session. It ends on its timer, with End now, on sign-out,
  on Lock, on session expiry and on restart. It never confirms a policy change or authorizes the agent API.
- While it is open, whoever can use that browser session can launch any job the gateway's Jenkins user may run. A web
  page cannot (CSRF token, `Host` check, `SameSite=Strict`); a person at the unlocked computer or a compromised browser
  profile can. The master password is never kept in the session or the browser.
- UI launches send each run at most once and never retry.
- Stop needs the same confirmation and sends at most one request per run: a stop for a build Jenkins reports running,
  or a cancel of a queue item whose id the gateway got from its own trigger of that run and that Jenkins still reports
  waiting for that run's job. The agent has no cancel operation of its own.
- Background tracking only reads Jenkins and pauses while the vault is locked. Its one exception is the stop or cancel
  of a run of a stopped batch that the stop could not reach yet, also sent at most once.
- Reruns and launching a draft check the stored values against the current job definitions first. A draft is launched
  with your authority, not the agent's (see [known limits](#known-limits-and-accepted-risks)).

Treat the session as sensitive: use a **dedicated browser profile** with no extensions and no AI tool driving or
reading it, **never open links from agent output, Jenkins logs or chats** in it, and **sign out** or Lock when you are
done (at least press **End now**).

### Batch storage

`batches.db` holds batches, templates, the cart and the job display settings, next to the vault.

- It is **never a source of policy**: what the agent may see or start is always decided from the vault.
- Parameter values and job definition snapshots are encrypted with a batch key from the vault and bound to their batch
  (a random batch id), position and job name. Every batch row and run row, including status, queue id and build
  number, carries a seal made with the same key, and the batch row seals its number of runs. An edited, swapped,
  added or removed row fails the check; the run or batch is reported as damaged, gets no request to Jenkins, is never
  rerun, and the agent does not see it.
- Each template carries a tag made with the same key over its name, description and jobs. A template edited in the file
  is damaged and never launched, cloned or used to propose rights.
- A request for a run (trigger, tracking, cancel, stop, stage log, archive) uses only the job name that the run's
  encrypted data authenticates, read in one consistent read. A run that fails gets no request.
- Rows planted for the next template id make the save fail, and a file with such rows is refused at start. A damaged
  or unexpected file is never repaired or replaced: the batch features are off until it is restored.

## Limits on attempts

Two independent limits, global and in memory, each 10 attempts per minute, checked before any password hashing: one for
setup, unlock and sign-in (every attempt counts), one for master password re-entry (only wrong passwords count). A local
process that floods the Unlock page can delay your sign-in by up to a minute, but cannot block a signed-in
administrator's changes or the Lock button. If you cannot sign in, press Lock in an open session or stop the container.

Agent token checks: after 20 failures within a minute, further checks get `429 RATE_LIMITED`. A token verified within
the last 24 hours keeps working if it is still valid and among the 16 most recently verified tokens; this list is in
memory and cleared by a lock or restart. Any other valid token also gets `429` while the limit is active.

## Journal under load

The journal is best effort. Under a flood, records that cannot be written in time are dropped, and the size limit
removes old reads and refusals before triggers, stops, batch and admin records. The Journal screen shows the counts.

- Individually journaled per minute: up to 20 failed setup/unlock attempts (the rest in one
  `admin.unauthenticated-summary`), and per agent token up to 60 refused and 120 successful calls (the rest in one
  `api.agent-summary`).
- Every `builds.trigger` or `builds.stop` that passed the allowlist, and every response withheld by the secret
  scanner, is always journaled.
- A token whose responses were withheld 5 times within an hour ("Secret detected") is paused with `RATE_LIMITED` until
  the hour has passed or the vault is locked. Find out which build prints the secret.

## Known limits and accepted risks

Each item names the decision in [decisions.md](decisions.md) that explains it.

**Conditions the gateway cannot check**

- **Agent isolation is not verified on any platform** (G1); see [platform status](agent-isolation.md#platform-status).
- **The unlock page cannot prove its identity** (G2): see [the open risk](#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway).
- Without an agent, the Jenkins token is protected like any local application's secret: anything that can use Docker
  on your machine, including an AI tool you run for other work, can read the unlocked token and replace the gateway
  to capture the master password.
- No protection against a compromised operating system, a keylogger, or deletion or rollback of the data volume.
- Secrets are not guaranteed to be erased completely from JVM memory after a lock.

**What the agent can still do or learn**

- **An allowed job runs whatever it runs.** If the agent can change the `Jenkinsfile`, triggering the job runs that
  code on Jenkins agents.
- **With the rule `**` the allowlist no longer limits which jobs the agent reaches** (B8). Every job and folder,
  including those created later, is covered unless a more specific rule decides otherwise; only the permissions of the
  Jenkins user whose token the gateway uses, the enabled operations and the limits still bound what the agent can see,
  start and stop. A new job is reachable as soon as it exists in Jenkins, without a change in the gateway. Saving a
  readable `**` needs a separate confirmation that the vault checks, and Grant access never creates it. Allowed
  parameter values on `**` apply to every job and fail closed (B4), so they are rarely usable there.
- **The job definition can change between the check and the trigger;** that is not detected. A constrained parameter
  that the agent left out is sent with the checked default (B5).
- **Secret scanning is narrow.** Only the Jenkins token and the agent tokens are looked for. Other secrets in logs reach
  the agent, and binary artifacts are not scanned, also not in a batch archive (D4, D9). In an archive every log and
  the manifest are scanned completely (C22), and so is the complete log that `logs.download` returns (D11). The
  agent's archive has logs only while `logs.get` is enabled and artifacts only while `artifacts.download` is.
- **The end of a running build's log is held back** (D12). A secret is found only when all of it is in one response,
  so while a build runs the last few bytes it has written (one byte less than the longest secret form the gateway
  looks for, at least 46) are not returned by `logs.get`, `logs.download`, `stages.log`, archives and the stage log
  page; a secret being printed is then complete before any of it is returned, and withheld. A finished build's log is
  complete. Whether a build still writes its log is taken from Jenkins; an unclear answer counts as running.
- **A read of a log from an offset also checks the text around that offset** (D13). The agent chooses where a
  `logs.get` range read starts. The text just before and after that offset is scanned too and never returned, so a
  read that would start inside a secret is withheld like any other response with a secret.
- **A gateway secret typed as a parameter value is stored and sent, but not recorded or listed** (C29). A value that
  contains the Jenkins token or an agent token is replaced by a placeholder in the journal and in the values listed on
  the batch page. It is still stored with the batch, sent to Jenkins, and shown in the form that edits the values.
  Only someone who already knows the secret can enter it. Other secrets in parameter values are recorded like any value
  (encrypted in the journal, readable in the web UI).
- **Following a log that is not UTF-8 can skip text** (D14). Offsets refer to the log file, but Jenkins sends decoded
  text. Bytes that cannot be decoded are allowed for; a log in another charset (one byte becomes two or three) is not,
  so `logs.get` range reads with a small `maxBytes` may skip some of it. `logs.download` returns such a log completely.
- **A complete log is read twice** (`logs.download` and archives, D9, D11): checked and measured first, then sent. If
  the already written part of a log changes between the two reads and then contains a secret, the transfer is cut, but
  the text sent before that point has reached the client. Jenkins only appends to a build log, so this needs the log
  itself to be replaced while it is being downloaded.
- **A draft is launched with your authority** (C23, C26). Whether the agent saved it because it lacked a right
  (`batches.create`, `batches.rerun`) or sent it for review on purpose (`batches.draft`), the agent's trigger right and,
  for jobs where it has only read, the rule's parameter restrictions do not limit what the launched draft does. With
  `batches.draft` an agent that may only read can therefore propose a launch of any job it can read, with any values the
  job accepts. The protection is your review on the draft page, which lists every job and every value the agent chose
  and says that launching gives the agent no rights; "Unlaunched agent drafts per token" bounds how many drafts wait.
  `batches.draft` is a read operation (it sends nothing to Jenkins), so "Select all" in the Read section ticks it too.
- **Grant access gives stop together with trigger** (H25). A rule that Grant access adds or widens to let the agent
  start builds also lets it stop them, and the stop right covers any running build of those jobs, including builds
  the agent did not start (yours or another user's in Jenkins). It is usable only while `builds.stop` or
  `batches.stop` is enabled and within the hourly limit of trigger and stop calls. Untick "Stop builds" on the Job
  access page to remove it; rules you write by hand keep exactly the boxes you leave ticked.
- **Batch numbers are shared.** Gaps in its own batch numbers tell the agent how many other batches were created in
  between, never their content (C20).
- `queue.get` reports a queue item that has just left the queue without a build yet as still waiting (H7).
- Rate and concurrency counters are in memory and reset on restart (C6). The stop entry of a batch run that was still
  being sent stays charged even if the run needs no stop (C20).
- **Delay between runs.** An agent batch with a delay is charged one hourly trigger entry per send, at send time. Within
  one process this never allows more triggers per hour than without a delay; after a restart the counters start at
  zero, so the runs continued after the unlock can add to triggers made in the hour before the restart (C6). Every
  continued send is checked against the current token, operation switch and allowlist.

**Delay between runs and the unlock**

- Runs of a batch with a delay that are waiting when the vault is locked or the gateway restarts are **sent after the
  next unlock without a new confirmation**; the launch was confirmed once for the whole batch. Stop the batch if that
  is not wanted. Runs more than 30 minutes past their due time are not sent.
- With a rollback of `batches.db` (H15), an older sealed run row that says "not sent" for a run that was sent is,
  for a batch with a delay, sent again: at once while the batch is still being sent (no unlock is needed), or after
  the next unlock. Whoever can write the file can repeat this for as long as the batch has waiting runs; for a batch
  launched from the UI no hourly limit applies. Without a delay such a run ends as not sent. Writing `batches.db`
  needs access that the Docker requirement excludes.
- Waiting runs of a batch launched from the UI are checked against nothing in the vault's policy when they are sent:
  they are still sent after the launch confirmation window ended and after a sign-out without a lock. Only "Stop
  batch", a lock, the 30-minute rule and a change of the Jenkins connection (below) end them.
- **A change of the Jenkins connection ends the waiting runs** of every batch with a delay, from the UI or an agent
  (H21): when the saved connection gets another URL or another Jenkins user name, they end at once as "Not sent: the
  Jenkins connection was changed." and nothing more of those batches is posted, neither to the new Jenkins nor to the
  old one. Each such batch is bound to the URL and user name it was launched with, and every later send checks this
  binding against the connection of that very request, so it also holds after a restart or a lock between saving the
  connection and the batch noticing it. A new API token, CA certificate or plain-HTTP mark alone keeps the same
  Jenkins and changes nothing. Runs already sent are tracked as before and never posted again. Only the URL and the
  user name are compared: a different Jenkins reached under the same URL (for example after a DNS change) is not
  noticed. Batches without a delay are not affected (their unsent runs are never sent later anyway).
- An agent with `batches.create` or `batches.rerun` may set a delay itself; no separate switch or limit exists for
  it. Several delayed batches can keep the hourly trigger limit in use for hours (each send is still charged and
  refused when the limit is reached). Revoking the token, disabling the operation, narrowing the rule or stopping
  the batch ends it.
- **Journal of a delayed batch** (H22): the launch record is written as soon as the first run was handled (for an
  agent, the record of its API call), every later send has a `batch.run.send` record with its outcome or the reason
  it was not sent, and every continuation after an unlock or restart a `batch.resume` record. These records are best
  effort like every journal record: they are written after the outcome is stored, a journal that cannot keep up drops
  them (counted on the Journal screen), and sending never depends on them. Gaps that remain: a restart during the
  first run's send loses the UI launch record (the resume and send records follow); a record written while the vault
  is locked has no details; runs cancelled by a stop are listed in the `batch.stop` record, not one by one. Records
  of an agent's batch name the token only while it is valid, and `gateway` afterwards, so a new token with the same
  name never sees them.
- **System clock** (H20): a clock set back does not make the runs wait longer. The next run is due at most one delay
  after the moment the gateway looks at the batch, and once the gateway waits for a run it sends it at the latest
  when that wait is over on the monotonic clock, even if the wall clock still says it is too early. Two limits remain:
  after a restart or an unlock the wait for the next run starts again, so that run can come up to one delay later
  than planned, and the monotonic clock may not advance while the machine sleeps (the wall clock then decides, as
  before). A clock set forward makes the next run due earlier: by up to the time it moved, and more than 30 minutes
  late ends the waiting runs (the 30-minute rule).

**The admin session and the browser**

- **Launch confirmation window** (H5): while it is open, whoever can use the session can launch any job the gateway's
  Jenkins user may run. Set it to 0 if that is not acceptable.
- A stolen admin session can read and export decrypted journal details (E12, E18).
- A local process can keep the sign-in limit full or flood new sessions, and so delay your unlock while it keeps
  flooding; it cannot block policy changes of a signed-in session or the Lock button (E1, E13).

**Data on disk**

- **Old backups keep the old password.** A copy of `vault.bin` taken before a password change still opens with the old
  password and contains the Jenkins token; the journal key is not rotated (E9). After a suspected compromise, rotate
  the Jenkins API token and delete old backups ([backup](administration.md#backup-and-restore)).
- The journal can drop records under a flood (counted and shown), and its integrity is not protected against someone
  who edits files (E6, E11). It is never a source of policy.
- **`batches.db` can be rolled back** (H15). Rows are sealed, but nothing proves that they are the newest: an older
  sealed version of one batch row or run row, of all rows of a batch, or of the whole file authenticates again. Then a
  stop or cancel can be sent a second time, a finished or stopped batch can show as running and finish again, and a
  sent run can show as "not sent" with its build no longer followed. For a batch with a delay between runs, such a run
  is **sent to Jenkins again**; whoever can write the file can repeat this for as long as the batch has waiting runs,
  without an unlock while the batch is being sent, and for a batch launched from the UI without an hourly limit (see
  the rollback item under "Delay between runs and the unlock" above). A deleted template can come back from an older
  copy with its valid tag. The lists (search, run
  counts, unlaunched drafts per token), the cart and the display settings are not sealed; every batch you open is
  checked. Names, statuses, times and templates are readable without the key. All of this needs write access to the
  data volume, which the agent must not have.

**Jenkins behaviour**

- When a batch is stopped, a very short build that starts in the first moments of the stop may still finish (H9).
- Jenkins may merge identical runs into one build, also a rerun with a waiting run of its source batch; stopping either
  batch then stops it for both (H6, H11).
- Artifact redirects to external storage are not supported (A5), and there is no HTTP proxy support (D7).

**Project**

- There is no Gradle dependency verification (checksums or signatures); all versions are pinned (F10).
