# Decisions

This is the log of design decisions of Jenkins AI Gateway. Each entry states a decision and its rationale, names
where it lives in the code, and often lists the alternatives that were considered and rejected. Known limits that
follow from these decisions are collected for users in
[security.md](security.md#known-limits-and-accepted-risks).

**How the ids are used.** Every entry has a stable id: a group letter and a number (`B4`, `G2`, `H10`). Code
comments, tests and the other documents cite these ids. An id is never renumbered, reused or removed; a decision
that is replaced keeps its entry with a note naming the entry that replaces it (as E7 and E18). New entries take the
next free number in their group. A change to any decision needs an explicit decision of the maintainer
([AGENTS.md](../AGENTS.md), section 1) and an update of this file.

Groups: A basic decisions, B policy and allowlist, C agent API, D logs, artifacts and upstream responses, E vault,
admin and journal, F build and runtime, G documentation and verification, H batch launches.

## A. Basic decisions

**A1. One Jenkins instance in v1.** The vault holds exactly one URL/user/token/CA. Multiple instances would
multiply the policy model (allowlists per instance, origin checks, token routing) without a current need.

**A2. The vault is locked after every restart; no key on disk, no auto-unlock.** Any stored key or
auto-unlock would make a stolen volume or backup sufficient to obtain the Jenkins token. The cost is one
manual unlock per restart.

**A3. Additions beyond the original request:** parameter value constraints in allowlist rules, waiting in
`builds.get` (`waitSeconds`) and `builds.trigger` (`waitForStartSeconds`), `jobs.resolve`, and hourly rate
limits for triggers and stops. They reduce agent round-trips and narrow what an allowed trigger can do.

**A4. Logs are returned as `text/plain` with metadata in `X-Gateway-*` headers**, not wrapped in JSON. This
avoids JSON escaping overhead in the agent's context and lets `curl` save or pipe the text directly.

**A5. Artifact redirects to external storage (S3 etc.) are not supported.** Following them would require
sending requests (or credentials) to origins other than the configured Jenkins. A redirect to another
origin fails with `UPSTREAM_ERROR`. **Refinement:** API requests (`api/json`, logs, crumb, POSTs)
follow no redirect at all; only an artifact download follows at most 3 redirects, and only to paths under
the same build's `/artifact/` prefix on the configured origin (no `.`/`..` segments, checked raw and decoded).
Any other redirect is `UPSTREAM_ERROR` and its target is never requested.

**A6. No OpenAPI; the single source of descriptions is the in-code catalog** (`io.jgw.core.OperationCatalog`).
Routes, UI switches, `/api/v1/help`, `/api/v1/help/{id}` and `AGENT_API.md` are generated from it; a test
(`AgentApiDocumentTest`) fails when `AGENT_API.md` drifts.

**A7. Host port 8090**, to stay clear of the commonly used 8080. The container listens on 8080
(`GATEWAY_PORT=8080`, `GATEWAY_BIND_ADDRESS=0.0.0.0`, set explicitly in the `Dockerfile` and `compose.yaml`)
and compose publishes `127.0.0.1:8090:8080`. Outside the container the process defaults to `127.0.0.1:8090`
(see F6).

**A8. UI in English.**

**A9. The agent having no access to Docker is a condition of applicability.** An agent that needs Docker for
its work is not supported and not designed for in v1. With Docker access the agent can read process memory,
replace the gateway image, and escape the sandbox through files shared with Docker Desktop; no gateway
setting can compensate. The requirement is the first section of `README.md`, is in `AGENTS.md`, and setup
does not complete without an explicit confirmation (nor is an agent token created without one, A11).
**Scope (decided by the maintainer):** the requirement applies
when an agent is connected to the gateway, that is, from the moment an agent token exists, and then in full.
Revoking all agent tokens does not end it for that installation: after an agent with Docker access was connected,
the Jenkins token and the master password count as exposed (rotate the Jenkins token, change the master password,
rebuild from a clean checkout). A person who uses only the web UI and creates no agent token is not affected by it;
"only the web UI" also means that no AI tool drives or reads the browser profile used for the gateway, because with
the admin session it can launch jobs during the launch confirmation window (H5) and read the journal. Where the
requirement does not apply, anything on the machine that can use Docker can still read the unlocked Jenkins token
and replace the gateway to capture the master password. The open risk G2 applies to both uses.

**A10. A personal, local application with two equal purposes** (decided by the maintainer; `AGENTS.md` section 1).
The gateway gives a coding agent a restricted, documented HTTP API to one Jenkins, and gives its administrator a web
UI to launch several Jenkins jobs together and manage those launches (decisions H1-H14). Both run in the same
process, behind the same vault and checks; the UI features never grant the agent anything. It stays a personal
application: one person, one Jenkins, reachable only from the local machine. Multi-user operation, roles, a team
server, remote exposure and a general replacement for the Jenkins UI are out of scope, because each would need its
own authentication and threat model and would make the application much larger than its purpose.

**A11. Every agent token needs the Docker confirmation** (decided by the maintainer; `VaultAdminService.createAgentToken`,
`TokensController`, `tokens.html`; refines A9). The requirement of A9 starts when an agent token exists, so the
administrator confirms, on every token creation, that the agent that will use it has no access to Docker; without
the confirmation the service refuses with `INVALID_ARGUMENT` (field `dockerConfirmed`) and creates and writes
nothing. Asking on every token, not only the first, is simpler and catches agent settings that changed since the last
check. The check runs before the master password: it depends only on the request, so refusing it reveals nothing and
spends no re-entry attempt (E1). The setup confirmation stays mandatory, worded so that it is also true for a person
who uses only the web UI: no agent with Docker access will be connected, and the check is run before the first
token. Tokens are created only by the administrator in the web UI; no agent operation creates or rotates one.

## B. Policy and allowlist

**B1. A folder prefix `a/b/**` matches strict descendants only, not the folder `a/b` itself**
(`AllowRule`, `Allowlist`). Treating the folder itself as not covered keeps
the rule's meaning ("jobs inside this folder") and avoids granting rights on the folder item (e.g. trigger
on a multibranch project, which means re-indexing). The folder is still shown in `jobs.list` as a navigation
node. To allow the folder item itself, add an exact rule. **Refinement:** a prefix rule *without*
`read` (an exclusion such as `a/secret/**`) also takes the item `a/secret` itself out of a broader prefix such
as `a/**`; otherwise `a/secret` (e.g. a pipeline that is also the parent of branch jobs, or a folder) would
stay reachable through `a/**` although the administrator clearly meant to hide that subtree. An exact rule for
`a/secret` still wins. Prefix rules *with* `read` keep the strict-descendant meaning. Containers are detected
structurally (an item with a `jobs` property is a container, whatever its class) and are never triggered or
stopped (`UNSUPPORTED_OBJECT`, see C11). **Refinement: see B8** (the rule `**` for all jobs, rooted at the Jenkins
root; the refinement above applies to it like to any broader prefix).

**B2. Job name rules** (`JobName`). A job is addressed by its Jenkins full name: 1 to 20 segments separated by
`/`, each 1-255 characters; empty segments, `.`, `..`, control characters, `\`, `?`, `#` and `;` are rejected, and
each segment is encoded separately when a URL is built. Beyond these, it rejects Unicode
format characters (bidi overrides, zero-width characters), line/paragraph separators and unpaired
surrogates, and it never percent-decodes or trims (`feature%2Flogin` is a literal segment). Such characters
can make two different names look identical in the UI or in logs; Jenkins job names do not need them.

**B3. `fullName` equality check against Jenkins.** Jenkins resolves top-level item names
case-insensitively (`/job/SECRET/...` finds `secret`; see `integration/jenkins/API-NOTES.md`). Every job
lookup requests `fullName` and requires exact, case-sensitive equality with the requested name
(`Jobs.fetchJob`); a mismatch is `NOT_FOUND`. Otherwise a request spelled to match one allowlist rule could
reach an item that a different rule (or no rule) governs.

**B4. Parameter constraints fail closed.** If a rule constrains a parameter that the job does not define, or
whose default cannot be read (password, credentials, file), the trigger is refused with `FORBIDDEN`,
`field: "parameters.<NAME>"` (`BuildsTriggerHandler`). Consequently a constraint on a prefix rule blocks
triggering every job under that prefix that lacks the parameter. A constraint expresses "this job may only
run with these values"; silently ignoring it for jobs where it does not apply would be an implicit grant.
The administrator can add exact rules for jobs that need different treatment.

**B5. The checked default is sent explicitly.** When the agent omits a constrained parameter, the gateway
checks the Jenkins default and then sends that value in the POST. Otherwise a default changed in Jenkins
between the check and the POST could run with an unchecked value. (The general race - the job definition
changing between read and trigger - remains a known limit, listed in `docs/security.md`.)

**B6. Constraint violations are `FORBIDDEN`, not `INVALID_ARGUMENT`.** The value is syntactically valid; the
policy forbids it. `field` is `parameters.<NAME>` so the agent knows which value to change; the help tells
it that this may concern the Jenkins default.

**B7. Job access wording and an explicit "Hide" choice** (`JobsController.RuleForm`, `fragments/rule-form.html`).
The allowlist pages explain a rule as "which jobs" plus "what the agent may do with them". The field "Pattern" is
shown as "Jobs", and the rights have plain labels: See jobs and builds (read), Start builds (trigger), Stop builds
(stop). The hidden convention "a rule without read is an exclusion" is replaced by an explicit choice, "Allow" or
"Hide these jobs from the agent", decided on the server: "Hide" stores the same rule without rights as before,
whatever boxes are ticked; "Allow" without a ticked right is refused, so a forgotten tick can no longer create an
exclusion silently; a form without the choice counts as "Allow". The allowlist model, its storage, matching and
validation, and the master password and revision flow (section 2 of AGENTS.md) are unchanged: this is wording and
form layout only. The trigger and stop warnings stay always visible; the syntax and precedence explanations sit
behind a "?" (E24). A note next to a right links to the operation that is disabled.

**B8. The rule `**` allows all jobs, with a separate confirmation** (decided by the maintainer; `AllowRule`,
`Allowlist`, `VaultAdminService`, `JobsController`, `fragments/rule-form.html`, `app.js`). A bare `**` used to be
rejected; it is now a valid pattern, because in a personal setup the administrator may want the agent to work with the
whole Jenkins without writing one rule per top-level folder. **Semantics:** `**` is a prefix rule whose base is the
Jenkins root. It covers every job and folder at any depth, including top-level items and items created later, and it
is the least specific rule: any exact or `folder/**` rule that covers a job decides instead of it (rights are not
merged), so a more specific "Hide" rule (`team/secret/**`, with the B1 refinement that also hides the item
`team/secret`, or an exact exclusion) still hides those jobs, and a more specific rule with fewer rights still limits
them. What the agent can reach is then bounded only by the permissions of the Jenkins user whose token the gateway
uses, the enabled operations and the limits; parameter constraints on `**` apply to every job and fail closed (B4).
Still rejected: `*`, `**` anywhere but alone or as a trailing `/**` (`a/**/b`, `**/x`), `/**` without a folder, and
regular expressions. **Confirmation:** every request to `addRule`, `updateRule` or `replaceRules` that would store a
`**` rule with the read right (a new one, a change of rights, constraints or note, renaming a rule to `**`, or a whole
list that keeps it unchanged) needs `allJobsConfirmed`; without it the service refuses with `INVALID_ARGUMENT` (field
`allJobsConfirmed`) and writes nothing. Like A11, the check depends only on the request and runs before the master
password, so it reveals nothing and spends no re-entry attempt. A "Hide" `**` (no rights), deleting a rule and saving
other rules need no confirmation. This is the simplest rule that is never wrong: the vault does not compare with the
stored `**`. In the UI, saving a readable `**` opens a separate dialog with an always-visible warning that names the
chosen rights, before the master password dialog; the flag is set for that submit only and is never carried into a
re-rendered form, so a retry after a wrong password asks again. Without JavaScript the refused form is re-rendered
with the warning and a confirmation checkbox. The Job access list marks a readable `**` with an "all jobs" badge.
**Grant access never creates or widens `**`:** `VaultAdminService.addRules` refuses a `**` rule in `add` or `replace`
before the master password, and `AccessGrants` never proposes it (top-level jobs have no common folder, so only exact
rules are offered); a grant below an existing `**` copies its rights and constraints like below any prefix (H11).
**Compatibility:** the vault format is unchanged, but a vault that contains `**` cannot be read by an older gateway
version: its rule validation rejects the pattern while decoding the payload, so the unlock fails and the vault becomes
`BLOCKED` (`INTEGRITY_FAILURE`, E3) without changing the file. Starting the current version again (or restoring a backup
without `**`) works; delete the `**` rule before downgrading.

## C. Agent API behaviour

**C1. Wrong HTTP method on an existing route: HTTP 405 with code `INVALID_ARGUMENT`** and an `Allow` header
(`ApiRefusal.methodNotAllowed`). 405 is the correct HTTP status, and reusing `INVALID_ARGUMENT` keeps the set of
error codes small and closed: there is no separate code for a wrong method.

**C2. A POST with a non-JSON `Content-Type` (or none) is `400 INVALID_ARGUMENT`, field `Content-Type`**, not
415 (`ApiPipeline`). There is no separate media-type error code, and acceptance criterion 9 only requires
rejection.

**C3. Requests with a disallowed `Host` get `400` with the standard error JSON** (`HostFilter`), before any
other processing. Comparison is exact on `host:port`, case-insensitive; a missing or duplicated `Host`, or
an absolute-form request target that disagrees with the header, is rejected too.

**C4. The vault state is checked before the token** (`ApiAuthenticator`). Tokens cannot be verified while
the vault is locked, and the `423` answer is identical for every request with or without a token, so it is
not a token oracle; `/health` reveals the vault state anyway.

**C5. The failed-token limiter is global, with a "previously verified digest" exception**
(`FailedAuthLimiter`). The gateway listens on loopback, so every local process has the same address; a
per-address limit would be meaningless. After more than 20 failures per minute unknown tokens get `429`
without consulting the verifier (no verification oracle during a flood). A token whose digest was
successfully verified before (bounded set, cleared on lock) is still verified normally, so a local flood
cannot lock out the legitimate agent; revocation still applies.

**C6. Rate-limit and concurrency counters are in memory and reset on restart** (`OperationLimiter`). A
restart also locks the vault and needs the administrator, so resetting the hourly budget then is acceptable;
persisting counters would add writes on every trigger for little gain. Which calls consume the hourly budget:
C13.

**C7. `queue.get` for an item of a job the agent may not read is `NOT_FOUND`**, exactly like an unknown item
(`QueueGetHandler`). The job is derived from the path of `task.url` only. Returning `FORBIDDEN` would reveal
that a queue id exists and belongs to some other job.

**C8. `jobs.list` on a hidden folder is `FORBIDDEN`** before any Jenkins request, identical for an existing
and a non-existing folder, so the agent cannot probe the Jenkins tree.

**C9. `jobs.list` navigation nodes always have `type: "folder"`**, even when the Jenkins item is a
multibranch project or organization folder, and carry no other details.

**C10. Trigger timeout after sending: HTTP 200 with `outcome: "unknown"`** and a hint to check
`builds.list` (`BuildsTriggerHandler`). The POST may or may not have reached Jenkins; an error code would
invite the agent to retry and possibly start a second build. The POST is never retried automatically
(except once after a crumb 403, which Jenkins rejects before acting).

**C11. Triggering a folder, multibranch project or disabled job is `UNSUPPORTED_OBJECT`.** For containers
Jenkins' "build" means re-indexing, which is not a build; a disabled job answers 409 in Jenkins.

**C12. `builds.stop` requires a build number**; aliases are rejected with `INVALID_ARGUMENT` (an alias such
as `lastBuild` may move to another build between the agent's decision and the call). A build that is not
running gives `outcome: "not_running"` without any POST to Jenkins.

**C13. Only triggers and stops that sent (or may have sent) their POST consume the hourly budget**
(`OperationLimiter.Permit.refundHourly`, `MutationTracker`, `ApiPipeline`). The order of checks (AGENTS.md §2)
puts limits at step 7, after the trigger parameter checks of step 6, but those checks need the job definition from
Jenkins and therefore run inside the handler. The rate check stays before the handler, so an over-budget call never
reaches Jenkins, and it reserves an entry in the hourly window under the limiter's lock (concurrent calls
cannot exceed the limit). `JenkinsSession.post` marks the call's `MutationTracker` before anything is sent;
if the handler returns or fails without that mark - parameter or constraint refusals, `NOT_FOUND`,
`UNSUPPORTED_OBJECT` before the POST, or a stop of a build that is not running
(`outcome: "not_running"`, which sends no POST) - the entry is given back. Everything after the mark stays
charged: success, `outcome: "unknown"`, errors after the POST (e.g. Jenkins answering 409 or 500), and also a
connection failure of the POST itself (the mark precedes the send, and the gateway cannot always tell whether
bytes left the process), because Jenkins may have acted. A vault lock that ends the call after the mark keeps
`VAULT_LOCKED`, but its hint says the trigger/stop may already have been sent and to check
`builds.list`/`builds.get` after the unlock; the journal records "POST possibly sent" (`ApiPipeline.afterMutation`). Refunding `not_running` is consistent with "the budget limits changes to
Jenkins": nothing was changed, and the agent cannot use it to probe anything it could not read with
`builds.get` anyway.

**C14. The journal records the raw `job` of an early refusal** (`ApiPipeline.rawJobForJournal`). For a GET
refused before its parameters are validated (operation disabled, malformed parameters), the first raw value
of the job parameter from the query string is journaled, so the administrator sees what was attempted; once
the job is validated, the normalized name replaces it. A POST body is never read for this before it is
validated (an unvalidated JSON body is not parsed only for journaling), so a refused POST keeps `job`
empty in that case. The raw value is cut to 128 characters (`ApiJournal.boundRaw`), then goes through the
same sanitization (`TextSanitizer`: control/invisible characters, token redaction) as any journal text, and it
is never used for any decision (the journal is never a policy source). Trigger parameters are kept for the
journal only after the allowlist check (step 5) passed; a trigger refused earlier stores none.

**C15. Journal flood bounds per agent token** (`ApiJournal`). A valid agent token could otherwise
fill the journal with refusals and push older audit rows out of retention. Per token and fixed one-minute
window, at most 60 refusals and 120 successful calls are journaled individually; the rest is counted and
written as one `api.agent-summary` row with the count at the next call after the window. Anonymous refusals
keep their own bound (C5). Never bounded: every `builds.trigger`/`builds.stop` that passed the allowlist
(whatever happened next) and every response withheld by the secret scanner. State is in memory, at most 256
token windows (an evicted window is flushed as a summary).

**C16. The secret scanner must not become an oracle** (`SecretHitLimiter`, `GatewayException.secretInResponse`,
`JenkinsEndpoint.MIN_API_TOKEN_LENGTH`). An agent that controls build output can print guesses
and watch whether the response is withheld. Countermeasures: (1) a new Jenkins token must have at least 20
characters ("store a Jenkins API token, never the account password"); a stored shorter token blocks the vault
(E21). (2) A withheld response is answered exactly like any other
unexpected upstream response (`UPSTREAM_ERROR`, same message, no hint); only the journal says "Secret detected".
(3) After 5 withheld responses within one hour, the token gets `RATE_LIMITED` ("contact the administrator")
for every operation; help and status stay available; the counter is in memory and cleared on lock. (4) The
literal `base64(user:token)` (the Basic credential) is scanned as well as the token. (5) Error texts a handler
builds from Jenkins data (message, field, hint) are scanned in `ApiPipeline.screen` before rendering; values
the agent sent itself (at least 20 characters) are removed before that scan, so an echo of the agent's own
input cannot be used as an oracle either. The agent help deliberately does not describe this mechanism. A secret being
printed at the live end of a running build's log is not returned in pieces either (D12).

**C17. Trigger parameters named `delay`, `token`, `json`, `Submit` or `cause` are refused** with
`UNSUPPORTED_OBJECT` before any POST (`BuildsTriggerHandler`). `buildWithParameters` reads these
form fields itself (quiet period, remote trigger token, form JSON, cause), so such a value could not be sent
unambiguously. A choice error no longer lists the choices (they are Jenkins data); the hint points to
`jobs.get`. Request bodies must be UTF-8 without BOM (`StrictJsonReader`), and the policy snapshot and the
Jenkins endpoint of one request are read consistently (re-read while the policy revision changes).

**C18. `me.get` and `me.journal`: the agent can read its own rights and its own journal** (`AgentSelfService`,
`OperationCatalog.LOCAL_OPERATION_IDS`). Without them an agent learns its rights by trial and error, which fills
the journal with refusals. Both are ordinary catalog operations (READ, **disabled** by default like every new
operation, enabled by the administrator, also by "Enable all read operations"; that button was removed by E26), go through the same pipeline
steps (Host, vault, token, enabled, schema, limits, journal, secret scan of the answer) and are answered by the
gateway itself without contacting Jenkins. `me.get` returns the token's name, creation and expiry time, the
enabled and disabled operation ids, the allowlist rules (pattern, rights, parameter constraints; never the
administrator's `note`), the limits and the current hourly trigger/stop usage. It reveals nothing the agent
could not find out by probing, and nothing about Jenkins (URL, user) or other tokens. `me.journal` reads the
journal **only** for the source `agent:<token name>` and only from the token's creation time, so a new token
reusing the name of a revoked one does not see the old entries; rows of another source are dropped again after
the query (defense in depth). It returns time, request id, operation, job, build, status, duration and the
error code, never the encrypted details, at most the administrator's page size per call. The journal is still
never read for authorization (invariant 3): `me.journal` only displays it.

**C19. `stages.log` selects a stage by id, by exact name or as `firstFailed`; duplicates are `AMBIGUOUS`**
(`StagesLogHandler.select`, `ErrorCode.AMBIGUOUS` = 409). Stage names are not unique in Jenkins (parallel
branches, repeated `stage('Deploy')`), so `stageName` never guesses: more than one exact, case-sensitive match
is a 409 whose hint lists the candidates (`id`, `name`, `status`) and asks for `stage=<id>`. `stage=firstFailed`
is the first stage with status `FAILED` in build order (`UNSTABLE` does not count). A `NOT_FOUND` lists the
build's stages in the hint (at most 30, names cut to 80 characters, line breaks removed), so the agent does not
need another call. The selected stage is returned in `X-Gateway-Stage-Id`, `X-Gateway-Stage-Name` (percent-
encoded UTF-8, at most 1000 characters, so a stage name can never inject a header line) and
`X-Gateway-Stage-Status`. Stage ids that are not plain node ids are never listed or requested, and the stage
name is secret-scanned like the log. A new error code is used instead of `INVALID_ARGUMENT` because the request
is valid; only the data is ambiguous.

**C20. Batch operations for the agent** (`OperationCatalog`, `io.jgw.batch.Batches*Handler`, `AgentLaunches`,
`TemplatesListHandler`, `HourlyBudget`, `OperationLimiter.reserve`, `JournalNotes`). The agent can read and start
batches with eight operations: `batches.params`, `batches.list`, `batches.get`, `batches.download` and
`templates.list` (READ) and `batches.create`, `batches.rerun` and `batches.stop` (MUTATE). Like every new operation
they are **disabled** by default; "Enable all read operations" enables only the five reads, and the mutating ones are
enabled with their own buttons or in the mutating section's bulk form (E25). *Refined by E26: the "Enable all read operations" button was removed; read operations are enabled with their own switches or the Read section's bulk form.* A ninth batch operation, `batches.draft`
(READ, but POST with a JSON body), saves a checked draft for the administrator on purpose: C26. They go through the same pipeline steps as every operation and use the same launcher,
tracker, stop and archive code as the admin UI (H4-H9). **Routes:** every API path belongs to exactly one operation
(`ApiRoutes` refuses a second one, so a wrong method is always the 405 refusal of that operation, C1); `GET
/api/v1/batches` is `batches.list`, so creating a batch is `POST /api/v1/batches/create`, and one batch is read
with `GET /api/v1/batches/describe`. **Rights:** a batch is visible only if the agent may read **every** job of it (and its
stored data passes the integrity check, H10); any other batch, also in `batches.list`, is answered exactly like a
batch that does not exist (same code, message, field and hint), so its content is not revealed. The batch, its
runs and their encrypted data are read in **one** read transaction (`BatchStore.authenticatedBatch`): the allowlist is
checked first on the job names of that read, and only if it passes are those same names authenticated (each run's
blobs decrypted under authenticated data that names the job); the allowlist is checked again on the authenticated
names, and everything the operation then shows, writes or asks Jenkins about uses only them, never the job column
read again later. So a hidden batch costs no decryption and answers about as fast as an unknown number;
`batches.list` therefore decrypts only batches the agent may see. Long operations read once at the start (the
archive) or once per poll (`waitSeconds`: every poll is a new read with both checks, and a poll that fails them ends
the call with the answer for an unknown batch). A locked vault answers `VAULT_LOCKED`, never "damaged". `batches.get` shows `rerunOf` only when the agent may also see
the source batch (otherwise `null`). **Accepted:** batch numbers are global and never reused (H10), so gaps between
the agent's own batch numbers show how many other batches and drafts were created in between, never what they
contain. Templates are listed and usable on the same condition. Starting a batch needs read and
trigger on every job (otherwise C23), stopping one needs the stop right on every job of it (FORBIDDEN, field
`batch`, before anything changes), and `batches.params` needs read on every job before any request to Jenkins.
**Limits:** a batch has at most `maxBatchRuns` runs (`LIMIT_EXCEEDED`; the schema accepts up to 200 entries in
`runs` so that a larger batch gets this answer and not `INVALID_ARGUMENT`); every run takes one entry of the
gateway-wide hourly trigger window (the same window as `builds.trigger`), every queued or running run of a stopped
batch one entry of the stop window, reserved all at once before anything is stored or sent (`RATE_LIMITED` if the
whole batch does not fit) and given back for runs that sent no request: a trigger entry is kept only by a run whose
POST was sent or may have been sent (a timeout after sending, `UNKNOWN`), never more is given back than was
reserved. **Accepted:** a stop entry of a run that is left to the tracker (it was still being sent) stays charged
even if the run finishes before the tracker has to send anything; this errs on the side of the limit. Before the
launch, every job definition is
read and every value is checked as `builds.trigger` checks it, including the parameter constraints of the rule
that grants trigger; folders and jobs with parameters the gateway cannot send fail the call
(`UNSUPPORTED_OBJECT`), unknown and disabled jobs become SKIPPED runs, and any failure sends nothing. The call
waits until every run was handled (and optionally up to 60 s for the runs to start); with a concurrency limit of
1 it cannot wait, because it holds the only slot the launcher needs, and answers right after storing the batch.
**Journal:** one record per call, with the batch number in the batch column and the launch, stop, draft or download
document as encrypted details; agent launches write no separate `batch.launch` record. `batches.get` and
`batches.list` show the source only as `ui` or `agent`, never another token's name, and never parameter values.
**Considered and rejected:** per-token hourly windows (the existing windows are gateway-wide, and two windows would
let two tokens double the administrator's limit) and showing hidden batches as `FORBIDDEN` (it would reveal that
they exist).

**C21. A rerun by the agent reports changed job definitions first** (`BatchesRerunHandler`, `DriftCheck`,
`ErrorCode.PARAMETERS_CHANGED` = 409). `batches.rerun` compares the stored runs with the current job definitions
exactly as the admin UI does (H11). If anything changed, the call fails with the new code `PARAMETERS_CHANGED`
(409, field `batch`) and nothing is stored or sent; the hint lists the changes, one line per run and parameter (at
most 30 lines), by name and kind only, never with stored values, defaults or choices. Repeating the call with
`acceptChanges: true` uses the proposed values; a change that blocks the launch (a stored choice that no longer
exists) needs a value from the agent in `parameters` (`[{"run": <old position>, "parameters": {...}}]`), otherwise
`INVALID_ARGUMENT` names the run and parameter. All values are then checked as in C20. A new error code is used
because the request is valid and the agent has to decide; `INVALID_ARGUMENT` would hide that a repeat with
`acceptChanges` can succeed. Drafts cannot be rerun (they are launched in the UI), and a rerun is always a new
batch linked to its source.

**C22. `batches.download` returns the archive of the admin UI** (`BatchesDownloadHandler`, `ArchiveService`,
`OperationDescriptor.ResponseKind.ARCHIVE`). The ZIP (console logs and/or named artifacts of the selected runs, plus
`manifest.txt`) is built by the same code as the download on the batch page: logs are secret-scanned and a log
with a secret is left out (listed in the manifest), artifact paths are only those Jenkins lists for each build,
and the archive size and time limits apply. The call holds one download slot of the pipeline for its whole
duration (the archive does not take a second one). Everything that can be refused (visibility, drafts, run
positions that do not exist, nothing selected) is refused before the first byte; once streaming started, a limit
cuts the transfer and the journal record says so. The response is a gateway-built attachment without `X-Gateway-*`
metadata headers; the journal record has the file count, bytes and skipped files. **The archive never gives the
agent more than its per-build operations would:** logs are included only while `logs.get` is enabled and artifacts
only while `artifacts.download` is (read from the request's policy snapshot); otherwise the selected files are
listed in the manifest as skipped with that reason and never requested, and a call for which nothing selected
remains fails with `INVALID_ARGUMENT` before any request. **Manifest and names:** the manifest contains text from
Jenkins and from people (batch, job and artifact names), so it is secret-scanned like the logs: a line whose name
contains the Jenkins token or an agent token shows "(name withheld)" instead, an entry with such a name is never
requested, a batch name with a secret is left out of the file and folder names, and if the whole manifest still
contains a secret it is reduced to the counts.

**C23. A batch the agent may not start is saved as a draft** (`AgentLaunches.saveDraft`,
`LaunchService.saveDraftForAgent`). If a job of `batches.create` or `batches.rerun` lacks read or trigger, nothing is
sent and no job definition is read; the batch is stored as a draft with the agent's values (checked against the
schema only, encrypted like every value, H10) and the call fails with `FORBIDDEN` naming the draft number. The
administrator reviews the draft and launches it in the admin UI with the usual confirmation and checks (H11); the
agent cannot launch, rerun, stop or download a draft. A token keeps at most `draftsPerToken` drafts; beyond that
nothing is saved and the call fails with `LIMIT_EXCEEDED`. Count and hourly limits are checked before the rights,
so a draft is never larger than a batch the agent could start. **Considered and rejected:** refusing without a draft
(the agent's work would be lost and it would try other jobs) and launching the allowed jobs only (a partial batch
the agent did not ask for). A draft the agent sends for review on purpose, with every check except sending, is the
separate operation `batches.draft` (C26); it never falls back to the draft described here, and this entry is unchanged
by it.

**C24. Agent API: optional `delaySeconds`, recommendation values, waiting runs in `batches.get`**
(`OperationCatalog`, `BatchOperationHandler`, `BatchesGetHandler`, `AgentSelfService`, `DelaySchedule`; H19).
`batches.create` and `batches.rerun` take an optional integer `delaySeconds` (1 to 3600, the range of `NewBatch`,
pinned by a test). It is checked in step 4 of the order of checks like every parameter, so a wrong type, a value out
of range or a duplicate key stores nothing, sends nothing and takes no hourly entry; an explicit JSON null is
absent, as for every parameter. Absent means the batch behaves exactly as before. A rerun never takes over the
source's delay, and a batch saved as a draft keeps the requested delay (the delay on the administrator's launch form
wins at launch). A delayed call returns once the first run was handled. The launch result, `batches.get` and
`batches.list` therefore show the batch's `delaySeconds` and mark each run of a launched, unfinished, unstopped
batch that is not sent yet with `waitingToBeSent`; for a delayed batch they also show `estimatedSendAt` and the
batch `schedule` (SCHEDULED, BEHIND, OVERDUE, UNKNOWN). All of these fields are built only from stored fields, never
from Jenkins text or parameter values (C20 unchanged; the values of a run's build stay readable only through
`builds.get`). The recommendation, "from N runs on use M seconds unless the user asked otherwise", is described in
the catalog without numbers. Its current values are returned by `me.get` as `batchDelay`, read from the Settings,
Batches values in `batches.db` and falling back to the built-in defaults when they cannot be read, so the call never
fails. They are display data: they grant nothing and are not enforced. `me.get` was chosen because it already
carries the limits the agent must read before a batch; without `me.get` the agent asks the user. **Considered and
rejected:** fixed numbers in the help text (they would drift from the administrator's settings), a separate settings
operation (a new operation needs its own enablement for display data), and enforcing a delay (the maintainer decided
on a recommendation only).

**C25. Default hourly limits: 30 build triggers and 30 build stops** (decided by the maintainer; `Limits`,
`docs/reference.md`; the budget itself is unchanged, C6 and C13). The defaults were 20 triggers and 10 stops per hour;
they are now 30 each. The minimums and maximums stay 1 to 200 triggers and 1 to 100 stops per hour. The limits are
stored in the vault (`PolicySnapshot.initial()` at setup), so the new defaults apply only to vaults created from now
on: an existing installation keeps its stored values, and nothing raises them on unlock or upgrade (a protective limit
is never widened implicitly, as in E19), until the administrator changes them under Settings, Limits and password,
with the master password like every policy change (invariant 2). Context: a batch takes one trigger entry per run and
`batches.stop` one stop entry per queued or running run (C20), so one batch of the default size (15 runs, "Runs in one
batch") used up most of the old trigger default and more than the old stop default; the hourly budget remains a brake
on an agent that triggers or stops in a loop.

**C26. `batches.draft`: the agent saves a checked batch as a draft for the administrator; risk class and HTTP method are
independent** (decided by the maintainer; `OperationCatalog`, `io.jgw.batch.BatchesDraftHandler`,
`AgentLaunches.saveDraftForReview`, `LaunchService.saveDraftForReview` and `FOR_REVIEW`, `BatchRecord.isForReview`,
`OperationDescriptor.takesJsonBody`, `ApiPipeline`, `AgentHelp`, `batch.html`, `batches.html`; route
`POST /api/v1/batches/draft`). Until now a draft existed only as a by-product of a refusal (C23), so an agent with the
trigger right on every job could not ask the user to review a batch before it starts. **The operation:** it takes the
parameters of `batches.create` without `waitForStartSeconds` (`name`, `runs` or `template`, `delaySeconds`; the same
schema rules) and answers with the draft's number, status `DRAFT`, its runs (position, job, status, and `skipReason` for
a job that Jenkins does not know or that is disabled) and a hint to tell the user to launch it in the gateway UI, built
from explicit fields of one read of the stored draft, never a parameter value. **Checks:** everything `batches.create`
checks except sending, in this order: an unknown, hidden or damaged template is `NOT_FOUND` like an unknown one, and
'runs' may not have more entries than the template; "Runs in one batch" (`LIMIT_EXCEEDED`); `read` (not `trigger`) on
every job, refused with the allowlist's `FORBIDDEN`, identical for an existing and an unknown job and before Jenkins is
contacted; "Unlaunched agent drafts per token" (`LIMIT_EXCEEDED`, nothing saved, also before Jenkins is contacted and
again, authoritatively, in the transaction that stores the draft); then every job definition is read and every value is checked as `batches.create`
checks it: folders and jobs with parameters the gateway cannot send are `UNSUPPORTED_OBJECT`, a wrong value is
`INVALID_ARGUMENT`, and the parameter constraints of the job's rule apply when that rule grants trigger (`FORBIDDEN`,
B6); a rule with read only has no constraints to apply, because constraints belong to the trigger right. Unknown and
disabled jobs become runs without values, as the SKIPPED runs of `batches.create`; such a run is skipped at the
administrator's launch if the job is still unknown or disabled then. Any refusal before the draft is stored saves
nothing; a call that fails after the draft was stored (the answer cannot be built, or the vault locks) tells the agent
the draft's number and to check `batches.list` before sending it again, except a response withheld by the secret
scanner, which stays identical to every other (C16). There is no fallback to
the unchecked draft of C23, which stays as it is for `batches.create` and `batches.rerun`. **Nothing is sent:** the only
Jenkins requests are the reads of the definitions; no hourly trigger entry is reserved (an exhausted window does not
block a draft); the concurrency limit applies as to every call. **Storage:** the draft is stored by the same code and in
the same format as a C23 draft (the values as the agent passed them, no definitions or job kinds), counted by the same
per-token counter, launched, changed, granted access for and deleted by the administrator exactly as before (H11), and
the agent cannot launch, rerun, stop or download it; `batches.get` and `batches.list` show it with status `DRAFT` like
any batch the agent may read. The only difference is the value `review` in the sealed `confirmed_by` column, which is
`null` for a C23 draft (no new column, no change of `batches.db` or of sealing, H15): the draft page and the Batches
list show "Sent for review by agent <token name>" / "for review" instead of the missing-rights text, and the
`batch.draft` document of the call's journal record has `forReview: true`. The value is display only: `BatchLauncher`
grants it no authority, and the administrator's launch replaces it with `password` or `window`. Both kinds of draft
page show the always visible notice that launching runs the draft with the administrator's authority and gives the
agent no rights. **READ, by the maintainer's decision:** no request that changes Jenkins is sent, so it is in the Read
section of the Operations screen, is added **disabled** like every new operation, and "Enable all read operations"
enables it when the administrator presses that button (*refined by E26:* that button was removed; `batches.draft` is
enabled with its own switch or the Read section's bulk form); the summary, the description, the Operations screen and the
documentation say plainly that it stores drafts in the gateway. Enabling `batches.draft` and leaving `batches.create`
disabled is a "drafts only" mode: the agent prepares batches and only the administrator starts them. **Why a separate
operation** and not a `draft` flag of `batches.create` or a policy setting: no change of the vault format, a switch
that is visible on its own on the Operations screen, and disabled by default; a flag would make the mutating switch
cover a read-only use, and a setting would be one more vault field. No draft mode of `batches.rerun` was added.
**Risk class and HTTP method are now independent:** POST, because `runs` is nested and build parameter values must not
travel in a URL. A MUTATE operation is still always POST (`OperationDescriptor` refuses anything else), but a READ
operation may be POST. Everything that depended on "READ means GET" now follows the method
(`OperationDescriptor.takesJsonBody`): the choice between query and JSON body in `ApiPipeline` (so the 64 KiB body
limit, depth 16, duplicate keys, unknown fields, the JSON `Content-Type` and "no query string" apply to this POST as to
every other), the raw job journaled for an early refusal (C14, query only), the help's parameter text, route hint and
the generic `LIMIT_EXCEEDED` for an oversized body, and the "Risk" line, which now states the risk class and the
parameter location separately. Things that are about risk stay on the risk class: the Operations sections and bulk
groups (E25), "Enable all read operations" (removed by E26), the always-journaled mutating attempt and the "POST possibly sent" hint
after a lock (C13, C15), the hourly windows (keyed on the operation id) and the 405 answer (the route's own method,
C1). The help conventions line now says "GET takes query params; POST takes a JSON body". **Accepted risk:** a draft
is launched with the administrator's authority, so the agent's trigger right and, for jobs where the agent has only
read, the rule's parameter constraints do not limit what a launched draft does; an agent with only read can propose a
launch of any job it can read with any values the job accepts. The protection is the administrator's review on the
draft page, which lists every job and value; "Unlaunched agent drafts per token" bounds the volume. Listed in
[security.md](security.md#known-limits-and-accepted-risks).

**C27. A file left out of an agent's archive for a secret counts as a withheld response** (`ArchiveResult.secretHits`,
`JournalNotes.secretHits`, `ApiPipeline`; completes C16 for C22). `batches.download` delivers the archive and lists a
log with a secret in `manifest.txt` as "secret detected" (C22, D9), so the answer itself says that the scanner found
something. Without counting, an agent that can make builds print guesses could read that signal as often as it likes,
which C16 (3) exists to prevent. Every such file, and a download cut because a secret appeared in the second read, now
counts as one hit of the calling token, exactly like a withheld response: after 5 within one hour the token is paused.
The manifest text is unchanged (the administrator's download uses the same code and needs the reason). The
administrator's own downloads are not counted.

**C28. Values on a draft page show characters that cannot be seen** (`UiFormat.visible`, `batch.html`,
`fragments/batch-grid.html`). The review of a draft (C23, C26) is only as good as what the page shows. A parameter
value may contain any character, including direction overrides, zero-width characters and control characters, which
are invisible or reorder the visible text. The stored values of a batch are therefore shown with every such character
written out as `<U+202E>` (control characters except line feed and tab, format characters, line and paragraph
separators, lone surrogates, private-use and unassigned characters). Only the display changes: the stored value and
what is sent to Jenkins are untouched, and such values are not refused, because a job may legitimately need them.

**C29. A gateway secret in a parameter value is neither journaled nor shown** (`web.api.JournalSecrets`, `ApiJournal`,
`UiJournal`, `BatchesController`; enforces invariant 1). Build parameter values and batch names are text someone
typed. They are recorded in the journal details and listed on the batch page, so a value that contains the Jenkins
token, its Basic credential or an agent token put that secret into the journal and the web UI. Every journal entry is
now checked before it is written: a job, build or error text, a parameter value, or a value inside the event document
that contains one of these secrets is replaced by "(withheld: contains the Jenkins token or an agent token)"; a
document that cannot be cleaned value by value is withheld as a whole. The values listed on a batch or draft page get
the same placeholder. **Unchanged:** the call itself is not refused and the value is stored with the batch and sent to
Jenkins as given. Refusing was rejected: it would give the agent a new answer that depends on a secret (C16), and the
check that an echoed secret is withheld relies on such a build (`SecretEchoIntegrationTest`). **Not covered:** the
form that edits the values of a rerun or a draft shows the stored value, because it is what will be sent; a batch name
is shown as typed (archive file names withhold it, C22). Entries written before this rule are not rewritten.

## D. Logs, artifacts, upstream responses

**D1. The log size is learned with `HEAD` on `progressiveText`** (`LogsGetHandler.logSize`), with a GET
whose body is not read as fallback. Measured: a `start` beyond the end makes Jenkins return the whole log
from offset 0 (corrected in `integration/jenkins/API-NOTES.md`), so a "huge start" must never be used;
`HEAD` returns `X-Text-Size` in milliseconds even for a 100 MiB log.

**D2. `tail` and `grep` scan only the window `[size - logScanBytes, size)`.** Memory and time stay bounded
by the limit regardless of the log size. In grep mode on a larger log, line numbers are relative to the
window start, `X-Gateway-Log-Scan-Start` gives the window offset and `X-Gateway-Truncated` is `true`. The
body carries no gateway note: the whole body is untrusted build output, so a gateway line inside
it could be imitated by the build; metadata is only in `X-Gateway-*` headers. Counting absolute line numbers would require reading the whole
log. `X-Gateway-Log-Scan-Start` is also sent in tail mode whenever the window does not start at offset 0, so
the agent can tell that text before the window was not read even when the requested number of lines was
found (then `X-Gateway-Truncated` stays `false` in tail mode).

**D3. Range reads never skip text but may repeat some.** Jenkins sends `\r\n` for every `\n` while offsets
refer to the raw file. When a chunk is cut, the next offset is computed by subtracting one inserted CR per
line; for logs that already contain CRLF this under-estimates the offset, so the next read repeats a little
text. Skipping text would be worse for an agent looking for a failure.

**D4. Binary artifacts are not scanned for secrets** (documented to the agent, in the README and in `docs/security.md`).
Scanning arbitrary binaries (compressed archives) cannot be reliable and would require buffering.

**D5. JSON bodies from Jenkins are capped at 16 MiB** (`JenkinsSession.MAX_JSON_BYTES`) and scanned for
secrets before parsing. All JSON requests use `tree=` and return far less; the cap protects memory against
a misbehaving or hostile upstream.

**D6. A custom CA PEM is added to the JDK default trust anchors, not used as a replacement** (`TlsSupport`).
The typical case is a corporate CA for an internal Jenkins; additive trust keeps a publicly certified
Jenkins working if the administrator also pastes a CA. Verification is never disabled.

**D7. No HTTP proxy, no cookie handler, HTTP/1.1** for the Jenkins client (`JenkinsClientFactory`). Proxies
are out of scope; clients cache no credentials (the `Authorization` header is built per request
after checking the target origin).

**D8. Batch archives: a file that does not fit is skipped, the first limit reached names the reason, and a file
of unknown size that grows past a limit aborts the download** (`io.jgw.batch.ArchiveService`). Before each artifact
its `Content-Length` is compared with the artifact size limit and with what is left of the archive size limit; the
smaller of the two is reached first and is the reason written to `manifest.txt` ("artifact size limit" or "archive
size limit"). The file is never requested in part. When Jenkins sends no length, the bytes are counted while they are
streamed; once a limit is exceeded the zip cannot be repaired (its entry is half written), so the connection is cut
and the browser shows a failed download instead of an archive that looks complete. The archive size counts the
uncompressed bytes of the files (not the manifest or the zip structure), so the limit is predictable from the
sizes in Jenkins. Logs count towards the archive limit only: they have no artifact limit, because a complete log is
what an archive is for. Only `relativePath` values from Jenkins' own artifact list of the same build are requested
(invariant 8); paths that could leave the archive's root folder when extracted (empty, `.` or `..` segments, a
leading `/`, backslashes, control or format characters, a colon in the first segment) are skipped as "unsafe path"
without a request. A Jenkins 404 marks the run "no longer in Jenkins" for later downloads. The admin UI takes one
download slot of the shared concurrency limits; an agent call already holds its slot.

**D9. Logs in a batch archive are read twice: scanned first, copied second** (`ArchiveService`). A complete console
log can be far larger than memory and must not reach the browser if it contains the Jenkins token or an agent token
(invariant 9). The first read only scans and counts the bytes; a log with a secret is left out with the reason
"secret detected" and nothing else (no position, no excerpt), and a log larger than what is left of the archive limit
is skipped. The second read copies exactly the counted bytes (a running build's log may have grown; the new text is
not included) and scans them again; a secret found then aborts the download, because the entry is already partly
written. This doubles the log traffic to Jenkins; a temporary copy on disk was rejected because the root file system
is read-only and nothing from Jenkins is stored. Binary artifacts are not scanned (D4). Of a running build, the
first read counts the log without its last bytes (D12).

**D10. Not done: file sizes in the download table.** The selection table shows which run has which file, but no
sizes. Jenkins' artifact list has no sizes; asking for them costs one request per artifact (a `HEAD` per file, which
also follows the redirect rules) before the table can be shown, for every batch with many artifacts. The limits are
checked per file during the download and every skipped file is listed with the reason in `manifest.txt`, so a missing
size cannot lead to a silently incomplete archive. Revisit if administrators regularly hit the archive limit without
knowing why. Cheap option then: remember the sizes of files already downloaded (from the manifest data) and show them
for those files only, without extra requests to Jenkins.

**D11. `logs.download`: the complete log of one build as a raw file** (decided by the maintainer; `OperationCatalog`,
`io.jgw.jenkins.LogsDownloadHandler`, `io.jgw.core.TwoPassLog`, route `GET /api/v1/builds/log-file`). A new READ
operation with the parameters of `logs.get` (`job`, `build`, default `lastBuild`) returns the whole console log of one
build in one response, as an `application/octet-stream` attachment named `<job>_<number>_console.log` (the file name
is built from the validated job name, `/` replaced by `__` and other characters outside `A-Z a-z 0-9 . _ + -` by `_`,
and the resolved build number; never from Jenkins headers). It exposes nothing new: the agent can already read the
same text in chunks with `logs.get` (range mode reaches every byte) and every run's complete log through
`batches.download`. **A separate operation, not a "full" mode of `logs.get`:** the log chunk limit of `logs.get`
protects the agent's context, and an installation where `logs.get` is enabled must not silently gain a new capability;
like every new operation, `logs.download` is added disabled, is never enabled by migration or default, and is enabled
only by its own switch or by "Enable all read operations" when the administrator presses it (*refined by E26:* that
button was removed; the Read section's bulk form is the other explicit way). A vault without the id
simply has it disabled (no vault change). **Raw, like the archive:** the bytes of `consoleText` are passed on
unchanged (ANSI and control characters, long lines), the same bytes the batch archive writes to `console.log`; the
catalog tells the agent to save it with `curl -o` and to use `logs.get` with `grep` or `tailLines` to look for an
error. **Reads, scanning and limits are those of the archive (D9):** the job and build are resolved to a number first
(the `fullName` check, B3), then `consoleText` is read twice with the shared `TwoPassLog`: the first read scans for the
Jenkins token and agent tokens and counts the bytes; a secret fails the call before any byte with the answer of every
withheld response (C16: `UPSTREAM_ERROR`, the generic message, no hint, journaled as "Secret detected", counted by the
per-token pause), and a log larger than the artifact size limit fails with `LIMIT_EXCEEDED`. The second read sends
exactly the counted bytes (`Content-Length`; of a running build, later output is not included) and scans them again;
a secret then, or a shorter log, cuts the transfer (text sent before that point has reached the client, as in D9). The
call is a `BINARY` download: the artifact download time bounds the whole call and it takes one concurrent download
slot, like `artifacts.download`; no new setting or vault field. `consoleText` is requested without following any
redirect. Nothing is buffered or written to disk. **`batches.download` is unchanged:** archive logs are still included
only while `logs.get` is enabled (C22), not `logs.download`; both give the agent the same text, so tying the archive to
the operation that has been in use avoids changing what an existing installation returns. **Considered and
rejected:** removing ANSI and control characters (the file would differ from the archive and from Jenkins, and the
agent is told not to read it into its context), and one read with a temporary file or memory buffer (D9).
The last bytes of a running build's log are held back (D12).

**D12. The live end of a running build's log is held back** (decided by the maintainer;
`SecretLeakDetector.holdBackBytes`/`holdBack`, `LogLineReader`, `LogsGetHandler`, `TwoPassLog`, `StagesLogHandler`).
The scanner finds a secret only when all of it is in one response. A build that is printing a secret while the agent
follows its log could otherwise hand it over in pieces: the first bytes in one chunk, the rest in the next, each piece
harmless on its own. While a build is running, the gateway therefore never returns the last
`H = (longest secret form the detector matches, in UTF-8 bytes) - 1` bytes of what Jenkins has written so far: the
API token, the Basic credential `base64(user:token)` (its length depends on the user name) and agent tokens (47 bytes),
so `H` is at least 46. Every proper prefix of a secret at the live end then lies inside the held-back part; once the
secret is complete it is in one response and withheld as before (C16, unchanged). `H` is derived from the detector of
the call, not configured; no setting, vault field or stored format changed. **Where and how "running" is known:**
`logs.get` uses `X-More-Data` of the same `progressiveText` response (absent once the log is complete, so a missing
header can only mean finished); `logs.download` and the `console.log` of a batch archive (UI and agent, the same code)
ask `HEAD progressiveText` for `X-More-Data` once before the first read (the request of D1, no new endpoint) and count
`H` bytes fewer in the first read (`TwoPassLog`), so the second read copies the shorter, scanned length; `stages.log`
and the UI stage log hold back the text of a step whose status in the stage's `wfapi/describe` is not final (SUCCESS,
FAILED, UNSTABLE, ABORTED, NOT_EXECUTED) unless the run itself has a final status (`nodeStatus` of `wfapi/log` is not
used: measured to say SUCCESS while the step was still running). Unknown or missing states count as running: the
fail-safe answer is less text, never a piece of a secret. **logs.get semantics:** in range mode
`X-Gateway-Log-Next-Start` points at the first held-back byte (computed back from `X-Text-Size`, so it never lies
beyond it) and `X-Gateway-Log-More` stays true while the build runs; a chunk can be empty, so the agent waits before
the next call. In tail and grep mode the last unfinished line and the held-back bytes are not used and Next-Start points
at them. Because no secret contains a line feed (a literal that does disables this), only the bytes after the last
line feed within the last `H` bytes need to wait; a complete line is never delayed. The cut never falls inside a UTF-8
character, an escape sequence or a console note. A finished build's log is returned byte for byte. **Cut at the start
of a window:** `wfapi/log` returns only the last 10240 characters of a long step log (`hasMore`), starting inside a
line; that partial first line is left out, because it could begin inside a secret. tail and grep already skip the
partial first line of their scan window. **Not covered:** secrets other than the scanned kinds and binary artifacts
(D4), as before. **Cost:** one extra `HEAD` per `logs.download` and per archived log; the agent sees the newest few
bytes of a running build a little later.

**D13. A range read scans the text around its start** (`LogsGetHandler.scanAround`; extends D12 and invariant 9). The
agent chooses `start` of a `logs.get` range read. A read that begins inside a secret returned the rest of it, because
the scan of that read alone never sees the whole secret; this held for finished and running builds. A secret that lies
across `start` begins at most `H` bytes before it and ends at most `H` bytes after it (`H` as in D12). For `start > 0`
the gateway therefore reads the text before `start` once more (one request, shared with D15; Jenkins sends up to three
bytes for one byte of the log, which the lengths allow for), feeds the part around `start` to a scanner of its own and
returns none of it;
a hit is the standard withheld answer (C16, counted like every hit). The offsets of the read itself are unchanged, so
D3 still holds: nothing is skipped. A read from offset 0 and a read at or beyond the end of the log make no extra
request. **Considered and rejected:** dropping the first partial line of a range read, as tail and grep do for their
window (it would skip text when a follow continues inside a line, against D3), and reading the look-behind in the same
request (the offset of the first byte to return cannot be found reliably in a body where Jenkins has inserted carriage
returns). **Cost:** one small extra GET per range read that does not start at 0.

**D14. The next offset of a cut range read also allows for bytes Jenkins could not decode** (`LogsGetHandler`,
`ConsoleLog.replacementCount`; refines D3). Jenkins decodes the log file before sending it and writes U+FFFD (three
bytes) for every byte it cannot decode, so the body can be longer than the part of the file it stands for by more than
the inserted carriage returns. The estimate of D3 then pointed beyond the text actually returned and the next read
skipped some. Each U+FFFD in a cut chunk is now counted as one byte of the file, the least it can stand for; a log that
really contains that character makes the next read repeat a little, as D3 allows. **Still not covered:** a build log
in a charset other than UTF-8, where Jenkins turns one byte into two or three for every non-ASCII character; the
gateway cannot tell this from UTF-8 text, and following such a log with a small `maxBytes` can skip text. A read that
would start inside a secret is withheld in every case (D13).

**D15. A range read that starts inside a console note returns none of the note** (`LogsGetHandler.lookBehind`,
`ConsoleLog.endsInsideNote`). Jenkins stores hidden console notes in the log (`ESC[8mha:` + encoded data + `ESC[0m`,
often several hundred bytes); the gateway removes a note when it sees its head. A range read whose `start` the agent
chose inside a note began with the rest of the encoded data as if it were text. The read of the text before `start`
(D13) now goes back 4096 bytes: when the last note head in it is not closed before `start`, the bytes up to the note's
end are left out of the returned text. They are not log text, so D3 holds; the offsets are unchanged. The place where
the read begins is found by matching its first bytes in the text read before it; when that is not possible (no unique
match, or a note longer than 4096 bytes), the read is returned as before. Offsets from `X-Gateway-Log-Next-Start`
never point into a note, so only reads with a self-chosen `start` were affected.

## E. Vault, admin, journal

**E1. Two independent password attempt limiters: global, in memory, 10 per minute each**
(`AttemptLimiter`, `VaultManager`). Bucket (a) covers setup,
unlock and sign-in, the public pages: every attempt counts. Bucket (b) covers master password re-entry for
policy changes and the master password change: only wrong passwords count. Both are checked before any
Argon2id work, so they also protect the CPU. **No per-device limiter:** a "device cookie hash" in SQLite for the
unlock limiter was considered and rejected: a per-device cookie gives an attacker nothing to stop
(it can drop the cookie), and limiter state in SQLite would make the journal security-relevant, contrary to
"the journal is never a policy source". What this does and does not achieve: any local process can keep
bucket (a) full and so delay the administrator's unlock or sign-in for as long as it keeps flooding; that is
accepted, because the alternative (per-client buckets) cannot tell clients apart on loopback. Such a flood
cannot consume bucket (b), so an administrator who is already signed in can still change policy, and it
never blocks the password-less Lock button. The documented fallback when sign-in is blocked is to press
Lock in an open session or to stop the container (the vault is locked on every start). A single shared bucket would let an unlock flood also block every policy change of the signed-in administrator.

**E2. Argon2id defaults: 64 MiB, 3 passes, 1 lane; accepted header bounds 19 MiB..1 GiB, 2..10 passes,
1..4 lanes** (`KdfPolicy`). Too low would make offline brute force of a stolen vault cheap; too high in a
tampered file would exhaust memory at unlock. Out-of-bounds parameters block the vault.

**E3. No automatic re-creation of a broken vault.** Integrity failure, unknown format version, malformed
file, out-of-bounds KDF parameters, unreadable file, or `vault.bin` missing while `vault.initialized`
exists all lead to `BLOCKED` (`BlockReason`); setup is then impossible. Re-creating would let anyone who can
delete a file reset the policy and capture a new master password. Recovery is restoring the volume backup.

**E4. While uninitialized, every start writes a new setup code** (20 Crockford base32 symbols, 100 bits;
`SetupCodes`). Only its digest is kept in memory; old codes stop working. The file is removed after
successful setup, and also on start when a vault already exists.

**E5. Agent token `lastUsedAt` is persisted lazily** (`VaultManager`): kept in memory on every successful
verification and written with the next vault write of any kind, and on lock/shutdown. Writing the vault on
every API call would cost a full re-encryption per request; a crash loses only the latest timestamps, which
nothing depends on. Such non-policy writes do not change the revision, so open admin forms stay valid.

**E6. Corrupted journal handling** (`JournalDatabase`, `SqliteJournal`). On open, the file must have the
gateway's application id and schema version, pass `quick_check`, and contain exactly the expected tables,
columns and indexes. A corrupt, foreign or edited file is renamed to `journal.db.corrupt-<UTC timestamp>`
(at most 3 kept) and a fresh journal is started - acceptable for a journal (unlike the vault) because it
holds no policy. A file with a newer schema version is left untouched and the journal is reported as
unavailable. Recording never throws and blocks a request at most briefly (2 s, important records only,
E11): a full queue or an unavailable database drops the record with a rate-limited warning and counts it.
Launch-parameter details are AES-GCM encrypted with the vault's journal key and are not stored at all while
the vault is locked.

**E7. Journal retention: 30 days or 100 MiB on disk** (database + WAL), whichever is reached first; checked
at open, every 200 inserts (size) and hourly. *Replaced by E18:* the age and the size limit are now
administrator settings; the checks, the eviction order and the space reclamation below are unchanged. The size limit deletes the oldest *ordinary* rows first and
important rows (E11) only when no ordinary row is left; rows deleted by the size limit are counted (E11).
Age retention is the normal end of a record and is not counted.
Space is reclaimed with `PRAGMA incremental_vacuum` repeated until the free list is empty: the driver runs
only one step (one page) per call, which made the size limit delete almost every row.

**E8. The `.lock` file and a data directory created by the gateway are owner-only** (`DataDirectory`,
`JournalDatabase`). `.lock` is created `0600` (an existing one is tightened) like every other data file; when
the gateway creates the data directory itself it is `0700` (on Windows: an owner-only ACL inherited by new
files, best effort). Missing parent directories and an existing data directory keep their permissions: the
gateway does not change permissions of directories the administrator created (the image creates `/data` as
`0700`).

**E9. A master password change rotates the vault data key; the journal key is kept** (`VaultManager`). The new file is written with a freshly generated data key wrapped by the new password; the
in-memory key is replaced only after the write succeeded. Someone who learned the old password therefore
gains nothing from vault files written after the change. Old copies (backups, a file copied earlier) still
open with the old password, which no file format can prevent: `docs/administration.md` tells the administrator to delete
old backups and rotate the Jenkins API token after a suspected compromise. The journal key is not rotated:
rotating it would make every encrypted detail recorded before the change unreadable. Residual risk: an old
vault copy plus the old password decrypts journal details recorded after the change.

**E10. CSP `default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'`**
(`SecurityHeaders`). `default-src` does not cover `form-action` or `base-uri`; without them, injected
markup could post a form (with the master password typed into it) to another origin or re-base relative
URLs. The templates use no `<base>` element and post only to their own origin, so nothing breaks.

**E11. Journal loss is bounded, prioritized and counted** (`SqliteJournal`, `JournalImportance`,
`UiJournal`, schema version 2). Records of `builds.trigger`, `builds.stop` and every
`admin.*` operation are *important*: the write queue keeps 2000 slots that only they may use, and when even
those are full the caller waits up to 2 s before the record is dropped. Ordinary records are dropped at once
when their 10000 slots are full. Drops and size-limit evictions (E7) are counted, separately for important
records, in the table `journal_stats` (persisted, so the counts survive restarts) and shown as a warning on
the History screen (`JournalQueryService.lossStats`). The counters are display-only and clamped at zero, so
editing them can at worst hide or invent a warning. Failed setup/unlock attempts are journaled individually
only up to 20 per minute; the rest of the minute becomes one `admin.unauthenticated-summary` record. A
corrupt or edited stats table is treated like any other
structural damage (E6). Bounds for authenticated agent calls: C15.

**E12. Admin session: 15 min idle, 1 h absolute; connection test 6 per minute** (`AdminSessions`,
`AdminSessionGuardFilter`, `JenkinsController`). The absolute lifetime is enforced on the
server on every request, independently of the container's idle timeout, and ends only the session (the vault
stays unlocked). A signed-in session without the master password can only lock, sign out and test the
Jenkins connection; a test enumerates every UI POST route and checks this. The connection test is the only
password-less action that reaches Jenkins, so it is limited globally to 6 per minute (refusals are not
journaled). `docs/security.md` recommends a dedicated browser profile, never opening agent-provided links in it, and
signing out. **Considered and rejected:** putting the History details (decrypted launch parameters) behind a
master password re-entry. They are parameter values the administrator allowed the agent to send, not
secrets of the gateway; a re-entry would make the History screen a frequent password prompt (more typing of
the password into a page whose identity cannot be proven, G2) for little gain.
*Refined by H1 and H2:* a signed-in session also reads Jenkins for the home screen (job list, search, rule
coverage) and saves the Job display settings without the master password. Neither changes the policy or reaches
Jenkins with anything but a read.

**E13. Anonymous sessions: 2 min idle, at most 2000** (`AdminSessions`). The setup and
unlock pages need a session for the CSRF token, and any local process can create one per request. Every new
session starts with a 120 s idle timeout and is counted; above the cap the oldest anonymous session is
invalidated (never the newest, so the page the administrator just opened keeps its token). Signing in
replaces the session with an admin session (15 min idle) that no longer counts. Together with
`mem_limit: 768m` in `compose.yaml` (the JVM takes 75 % via `MaxRAMPercentage`), a flood of cookie-less
requests cannot exhaust memory. Residual risk: a flood of more than 2000 new sessions between opening the
Unlock page and submitting it evicts that page's session, and the sign-in fails with 403 until the flood
stops; this is the same "local flood delays sign-in" trade-off as E1.

**E14. The vault file read is capped at the format maximum** (`DataDirectory.read(name, max)`,
`VaultFile.MAX_FILE_BYTES` = 16 MiB payload + 1 KiB header). A larger file is `BLOCKED`
as malformed without being read into memory. The cap is the format's own limit rather than a smaller
"reasonable" size, because a legitimate vault with many rules and constraints must never become unreadable.

**E15. Startup warning for a data directory inside the working directory** (`DataDirectoryLocation`). A `bootRun` or IDE run from the checkout with the default `./data` puts the vault into a
directory an agent working on the checkout can read. The gateway cannot know the agent's workspace, and tests
legitimately use `build/test-data`, so this is a prominent `WARNING` log line, not a refusal to start. The
container layout (`/data`, working directory `/opt/jenkins-gateway`) and a working directory at a file system
root never warn.

**E16. The Jenkins connection is tested before it is saved** (`JenkinsController`,
`VaultAdminService.candidateEndpoint`). "Test connection" tests the values typed in the form, not the saved
ones, and needs no master password (nothing is written; the test limiter of 6 per minute applies). "Save" first
verifies the master password and the revision without writing (`verifyPolicyChange`, re-entry limiter), so a
form that cannot be saved never sends a request, then runs the same test and saves only if it succeeded; on
success the browser goes to the start page. A failed test is journaled (`admin.jenkins.save-test`) and nothing
is saved. When the token field is left empty, the stored token is used for the test only if the origin
(scheme, host, port) **and** the CA PEM are unchanged; a new address or a new trust anchor needs the token
typed again, so the stored token never reaches a host the administrator has not confirmed with it. The result
of a test of unsaved values is not stored as "last check" of the saved settings.

**E17. Master password in a dialog; "Enable selected", "Disable selected" and "Disable all"** (`app.js`,
`OperationsController`). Every policy form still contains its master password field, so the UI works without
JavaScript; `app.js` hides these fields and asks for the password in one `<dialog>` when the form is submitted
(no inline script, CSP unchanged; a wrong password reopens the dialog with the error). The password is still
verified in the backend for every change (invariant 2). "Disable all" also asks for the master password: it is
a policy change, and an admin session alone must never change policy, even in the restrictive direction (a
stolen session could otherwise switch off the agent's work). Bulk enabling refuses `builds.trigger` and
`builds.stop`; mutating operations are enabled only one at a time, next to their warning, in the UI
and in `VaultAdminService.setOperationsEnabled`. *Replaced in part by E25:* mutating operations can now be enabled in
bulk, in a section and bulk form of their own; read and mutating operations are never changed in one bulk request. A
bulk change is one vault revision and one journal record.

**E18. Journal retention and size limit are administrator settings; the journal can be exported**
(`SqliteJournal`, `JournalSettingsController`, `HistoryController`, `GatewaySettings`; replaces E7's fixed limits).
*Journal retention* is Forever (default), 1 year, 90 days or 30 days; the *size limit* (database + WAL) is 1 GiB by
default, 100 MiB to 10 GiB. Both are stored in the vault settings (schema 2, E19) and changed only with the master password on Settings > Journal (`POST /settings/journal`, with the vault
revision, journaled as `admin.settings.journal`), because a shorter retention or a smaller limit deletes records at
once. The journal reads the settings from the unlocked vault and keeps the last ones it saw while the vault is
locked; until it has seen them after a restart it deletes nothing by age and uses the largest limit (10 GiB), so a
locked vault never shortens the record. A change and every unlock apply the rules at once, otherwise they are
checked at open, hourly and (size) every 200 inserts. Deletion by age treats all records alike and is not counted
as a loss; at the size limit the oldest ordinary records go first and are counted (E11), important ones only when
nothing else is left. From 80 % of the limit the Journal and Settings screens warn. *Export* (`GET
/history/export?format=csv|jsonl` with the Journal screen's filters) is available to the admin session without the
master password, like viewing details (E12); the agent API has no route to it. It streams the matching records
oldest first in pages of 1000: time (UTC, ISO 8601), `requestId`, source, operation, job, build, batch, status,
duration, error text and the decrypted details (in CSV as one JSON string; details that cannot be decrypted are
exported as `unavailable`). CSV follows RFC 4180 (CRLF, quoting) and prefixes cells that a spreadsheet would read
as a formula (`=`, `+`, `-`, `@`, tab, CR, LF, also after leading spaces) with `'`. The response has a fixed file
name, `Cache-Control: no-store` and `nosniff`; one export runs at a time (another one gets 429). If the journal
fails during the export, the connection is cut so that a partial file is not taken for a complete one. Each export
is one ordinary `journal.export` record with the filters, the format and the row count. **Considered and
rejected:** keeping 30 days (the administrator wants a permanent record of launches), and an export route for the
agent (the journal holds the trigger values of every token and the administrator's actions).

**E19. Vault payload schema 2, upgraded in place on unlock** (`PayloadCodec`, `VaultManager`). *Superseded in part by
E21: the upgrade of schema 1 was removed; schema 2 is the only vault format.* Schema 2 adds
the batch key (a random 256-bit key that encrypts the parameter values of batch runs, H10), the administrator
settings (journal retention and size, launch confirmation window), the optional Jenkins browser address and four
limits: runs in one batch (default 15, 1-50), unlaunched agent drafts per token (20, 1-100), batch archive size
(2 GiB, 1 MiB-16 GiB) and batch archive download time (30 min, 1-120 min). The default artifact size limit of new
installations changes from 500 MiB to 2 GiB. A schema-1 vault is upgraded on the first successful unlock: the
gateway generates the batch key, fills the new settings and limits with their defaults, and writes the file once
with the same data key and header. The upgrade is not a policy change: the revision stays the same, the stored
operations, rules, tokens and limits are kept, the artifact limit keeps its stored value (a protective limit is
never widened implicitly), and nothing new is enabled. A schema-1 payload that already contains any schema-2
field, a schema-2 payload with a missing or invalid new field, and any other schema number are integrity failures
(`BLOCKED`), as before. If only the write of the upgraded file fails (for example a full disk), the vault stays
`LOCKED`, every key is wiped, the file is unchanged and the Unlock page says why; it never becomes `BLOCKED` for
this, and the next unlock tries again. There is no downgrade: an older gateway rejects schema 2, so going back to
an older version means restoring a backup of the vault made before the upgrade.

**E20. Journal export does not wait for the journal to open** (`HistoryController`, `SqliteJournal`). The journal is
opened at start and again when it is reopened. An export requested in the instant before it is open is refused with
"The journal is unavailable; nothing was exported." (503) and succeeds when retried. Decided by the maintainer:
waiting would hold a request thread for an unbounded time on a journal that may not open at all, and a refusal that
is retried costs nothing; the export never returns a partial file for a journal that is not open.

**E21. Version 1.0.0 is the baseline format; pre-release formats are not read** (`PayloadCodec`, `VaultManager`,
`JournalDatabase`, `DetailsCodec`, `BatchDatabase`). Decided by the maintainer for the first release: every store has
exactly one format, and the code that read or upgraded pre-release formats is removed (vault payload schema 1, E19;
journal schemas 1 and 2 and details format 1, E11 and H4; `batches.db` versions 1 and 2, H10; Jenkins tokens shorter
than 20 characters stored by a pre-release build; the old default artifact limit). The formats are: vault file format
1 with payload schema 2, journal schema 3 with details format 2, `batches.db` version 3 (H15; version 4 since
H17, which upgrades a version 3 file). A file of another
format is refused and left byte-identical (a SQLite file is checked on a read-only connection, so a pending write-ahead
log keeps its bytes too; only an existing `-shm` index, which holds no data, may be rebuilt by SQLite): the vault is `BLOCKED` (`UNSUPPORTED_FORMAT_VERSION`; a schema-2 payload
with missing or invalid fields, including a too short Jenkins token, is an integrity failure as before), the journal
is unavailable and the `batches.db` features are off, each with a message to move the file out of the data directory.
A newer format is refused as before. A journal of schema 3 written by a pre-release build is opened, but its details in
format 1 are shown and exported as unavailable in an unsupported format (logged as such, not as failed
authentication). Rationale: migration code is security-relevant code that would have to be kept
correct for data nobody depends on; pre-release installations are set up again. A future format change brings its
own migration and upgrade notes (AGENTS.md, section 7).

**E22. Navigation: an Agent menu and `/agent` paths** (`fragments/layout.html`, the UI controllers,
`LocalRedirects`). The top bar holds what the administrator does every day (Jobs, Batches, Templates, Journal).
Everything that only configures the consuming agent sits in one "Agent" menu (Operations, Job access, Tokens, Guide)
under the path prefix `/agent/` (`/agent/operations`, `/agent/access`, `/agent/tokens`, `/agent/guide`), and the
Jenkins connection is the first tab of Settings at `/settings/jenkins`. The allowlist page is named "Job access", to
match its path and its purpose; it was "Agent access" at `/jobs`. Both menus are plain `<details>` dropdowns, so
they need no script and the CSP is unchanged (E10). The old paths were removed without redirects: they answer 404 to
a signed-in administrator and, like every non-public path, redirect to unlock or setup without a session. The moved
routes stay behind the same admin session, CSRF and setup and unlock checks, because the UI security chain protects
every path except an explicit public list; tests pin the new paths, the absence of the old ones and CSRF on every
moved POST.
**E23. The cart dock keeps the page** (`CartController`, `LocalRedirects.page`, `UiModelAdvice`,
`fragments/cart.html`). Changing the cart (add, +1, remove, clear) never takes the administrator away from the
screen they are on. With JavaScript the forms post through htmx and the answer is the dock alone, rendered open with
the new count and any message, swapped in place. Screens that show the cart's jobs themselves (the cart's launch
form, the template editor opened from the cart) are loaded again with `HX-Redirect`; the Jobs screen is reloaded
only when the cart becomes full or stops being full, because its "Add to batch" buttons depend on that. Without
JavaScript every form answers 303 to the page it came from, with a flash attribute that renders the dock open. The
page travels as a hidden `back` field that the server renders from its own request, never from `Referer`. Because
`back` becomes a redirect target, it is accepted only through `LocalRedirects.page`: at most 2048 printable ASCII
characters without `\`, `#` or `//`; a path that is exactly a known GET page of the UI (or `/batches/<n>` with
`/rerun` or `/download`), so it has no scheme, host or percent escape; at most 32 query parameters with plain names
and values that decode to text without control characters, re-encoded on output; anything else becomes `/`. Saving a
template from the cart empties the cart with the same guard as a cart launch: the editor carries the cart as it was
when opened, and a cart changed meanwhile is kept.
**E24. Messages link to the setting that fixes them** (AGENTS.md section 8, `UiMessage`, `fragments/layout ::
message`). A UI message that says a setting blocks something links to the exact place of that setting (page and
anchor), for example "batches.create is disabled" to `/agent/operations#op-batches.create`. The link text is the
cause itself; there is one link per message, no lists of links, and no link to a page that does not resolve the
message; the target is highlighted with `:target`. A plain-text message gets its link as a separate structured value
(`UiMessage`: text, the part that is the link, a local `/path#id`), rendered with `th:text` and `th:href` only,
never as built HTML and never from text supplied by Jenkins or the agent. Each link target id is pinned by a test
that the id exists on the target page, so renaming an id cannot break a link silently. Explanations longer than two
sentences, or needed only sometimes, sit behind a "?" (`<details>`) that opens in place without JavaScript; security
warnings are never hidden. Texts for the agent (API errors, help) stay plain text.

**E25. Mutating operations can be enabled in bulk; read and mutating bulk changes stay separate** (decided by the
maintainer; `OperationsController`, `operations.html`, `fragments/operation-row.html`, `app.js`,
`VaultAdminService.setOperationsEnabled`; replaces the "one at a time" rule of E17). The Operations screen has a
"Read operations" and a "Mutating operations" section, each with its own bulk form ("Select all", "Enable selected",
"Disable selected"); a row's checkbox belongs to its own section's form, and "Select all" ticks only that section. The
bulk request names its group (`READ` or `MUTATE`), and the vault refuses with `INVALID_ARGUMENT` on `operationIds`,
writing nothing, any id whose risk class is not that group, for enabling and disabling alike, so a hand-made request
with a mixed list is refused as well; unknown ids, an empty list and a missing group are refused too. A bulk change is
still one vault revision and one journal record and still needs the master password and the current revision
(invariant 2). The mutating section shows an always visible warning of what enabling means; with JavaScript, its
"Enable selected" first asks for a confirmation that lists the ticked operations with their catalog summary, then for
the master password; without JavaScript the visible warning takes the place of the confirmation. The per-row buttons,
"Enable all read operations" (reads only) and "Disable all operations" are unchanged; there is no "Enable all mutating
operations" button and no mandatory "I understand" box. Rationale: the operation switch alone grants nothing, because
the agent can trigger or stop a build only on jobs whose Job access rule grants the trigger or stop right, which is the
real gate; the old refusal came only after the master password had been typed, so "Select all" and "Enable selected"
always failed at the last step; keeping read and mutating bulk changes apart, enforced in the backend and not only in
the template (AGENTS.md section 1), keeps a mutating change a deliberate act of its own, and the warnings stay visible.
*Refined by E26:* "Enable all read operations" was removed and the "All operations" card with it.

**E26. No "Enable all read operations"; the Operations screen shows two columns** (decided by the maintainer;
`OperationsController`, `operations.html`, `fragments/operation-row.html`, `app.css`; refines E17, E25, C18, C20, C26
and D11). The "Enable all read operations" button, its endpoint `POST /agent/operations/enable-read` (now 404 to a
signed-in administrator) and `VaultAdminService.enableAllReadOperations` were removed, and with them
`OperationCatalog.readOperationIds` and the journal operation `admin.operation.enable-all-read`. The mutating group
has no such button, so the read group's was an inconsistency, and "Select all" with "Enable selected" in the Read
section does the same in two clicks, as one vault revision and one journal record. An operation is now enabled only by
its own switch or by a bulk form in which the administrator ticked it. "Disable all operations" stays, with its
confirmation and master password, as a quick action at the top of the screen, outside the two sections; the "All
operations" card is gone. The "Read operations" and "Mutating operations" sections are shown side by side as two
columns on wide screens and stacked on narrow ones; their ids, bulk forms, the always visible mutating warning and the
`op-<id>` link targets (E24) are unchanged.

## F. Build, packaging, runtime

**F1. htmx pinned to the 2.x line** (`htmx.org` webjar 2.0.11) together with Bootstrap 5.3.9, all served
locally from webjars; no CDN and no Node build (AGENTS.md §3). Versions are pinned explicitly in `build.gradle`.

**F2. No Spring JDBC and no connection pool.** The journal uses plain JDBC on `sqlite-jdbc` with a single
connection under a lock and one writer thread. One table does not justify the extra dependencies or
auto-configuration surface.

**F3. The SQLite native library is pre-extracted into the image.** `sqlite-jdbc` normally extracts its
native library into `java.io.tmpdir` and loads it from there, but the container's `/tmp` is a `noexec`
tmpfs. The Dockerfile extracts the library for `TARGETARCH` at build time into a read-only
image directory and sets `org.sqlite.lib.path`.

**F4. No container healthcheck in `compose.yaml`.** The runtime image has no `curl`/`wget`, and adding a
tool or a second JVM per probe only for a status that `GET /health` already provides is not worth the
extra surface. A healthcheck would also report "healthy" while the vault is locked, which is the normal
state after a restart and needs a human anyway.

**F5. JVM hardening flags**: `-XX:+DisableAttachMechanism`, `-XX:-HeapDumpOnOutOfMemoryError`,
`-XX:+ExitOnOutOfMemoryError`, `-XX:-UsePerfData`. A heap dump would contain decrypted secrets; exiting on
OOM makes the container restart locked instead of running degraded.

**F6. `bootRun` defaults match the documented address.** The process defaults to `127.0.0.1:8090`
(`application.yaml`), the same `host:port` as the default allowed hosts (`127.0.0.1:8090`), so
`./gradlew bootRun` works without extra variables. The image overrides this with `GATEWAY_PORT=8080` and
`GATEWAY_BIND_ADDRESS=0.0.0.0` (also set explicitly in `compose.yaml`); compose publishes it as
`127.0.0.1:8090`. A different port needs a matching entry in `GATEWAY_ALLOWED_HOSTS`.

**F7. `gateway.public-base-url` (`GATEWAY_PUBLIC_BASE_URL`, default `http://127.0.0.1:8090`)** is the origin
shown to the agent in `/api/v1/help`, `/api/v1/help/{id}`, the Agent guide and the `CLAUDE.md` snippet
(`GatewayProperties`, `AgentHelp`). The catalog in `core` keeps the documented default base and the web layer
substitutes the configured one at render time (core stays free of Spring and configuration);
`AGENT_API.md` is always generated with the default. The value is validated at startup and the process does
not start otherwise: absolute `http` URL, host `127.0.0.1`, `localhost` or `[::1]`, optional port, no user
info, path, query or fragment. The gateway is only published on loopback, so a non-loopback base could only
point the agent at something else. It is informational: it does not change the allowed hosts.

**F8. UI stylesheet overrides of Bootstrap's `data:` images.** The CSP (`default-src 'self'`) blocks
Bootstrap's built-in `data:` SVGs. `app.css` replaces the ones that can take effect on our pages with local
files or `none`, using Bootstrap's exact selectors (equal specificity, loaded later): checkbox check mark
(`/img/check.svg`), select arrow (`/img/chevron.svg`), and no validation icons on `.form-control` /
`.form-select` (the red border and message remain). `UiHttpTest` checks every page's assets, every `url()` of
`app.css`, and every Bootstrap `data:` rule that could match a class our templates use. Components whose
`data:` images remain blocked are not used by the UI: switches, radios, indeterminate checkboxes,
`navbar-toggler`, accordion, `btn-close`, carousel, dark-theme variants.

**F9. Base images pinned by digest** (`Dockerfile`). Both `FROM` lines name the tag and the
digest of the multi-arch **index** (`eclipse-temurin:25-jdk@sha256:...`, `25-jre@sha256:...`), so amd64 and
arm64 builds resolve to the same reviewed images and a re-tagged upstream image is not picked up silently.
Refresh procedure: run `docker buildx imagetools inspect eclipse-temurin:25-jdk` and `...:25-jre`, copy the
index `Digest:` into the two `FROM` lines, then `docker compose build`,
`docker buildx build --platform linux/arm64 .`, the unit and integration tests and the container smoke test
(`/health`, security headers). Refresh at least monthly for JRE security fixes.

**F10. Known gap: no Gradle dependency verification.** All versions are pinned, but there is no
`gradle/verification-metadata.xml` with checksums or signatures, so a compromised repository artifact of a
pinned version would not be detected. Not added yet: generating and maintaining the metadata for
the whole Spring Boot dependency tree is a separate piece of work that needs its own decision.

**F11. Smaller runtime hardening**: `server.forward-headers-strategy: none` (the gateway
is reached directly on loopback; `X-Forwarded-*` / `Forwarded` must never change scheme, host or redirects);
`bootRun` also passes `-XX:-UsePerfData` like the image; the unused `thymeleaf-extras-springsecurity6`
dependency was removed (no `sec:` attributes or `#authorization` in the templates).

## G. Documentation and verification status

**G1. There is no verified agent isolation setup; the macOS example is experimental.** Acceptance criterion 14
(`docs/development.md`) requires the example `settings.json` in `docs/agent-isolation.md` to be verified on a real
Claude Code session on macOS (`docker ps` fails, a gateway request succeeds). The first example used
`allowLocalBinding: true` and left open whether `sandbox.network.allowedDomains: ["localhost"]` suffices instead.
This version was verified only on Linux, where the port check is not reliable (below); the Claude Code sandbox does
not run on Windows. So the verification could not be done.
Following the Claude Code documentation (29 November 2026), the example is as follows.
On macOS, `allowLocalBinding: true` also lets the agent listen on local ports, which fails the G2 check, so the
example sets it to `false`. `allowedDomains: ["localhost"]` is not enough: `NO_PROXY` makes commands connect to
localhost directly, and the entry opens every localhost port to commands that use the proxy. The documented
`localhost` variant is removed. The example allows only `127.0.0.1:8090`, to be called through the sandbox proxy
with `curl --noproxy ''`. This is experimental and not verified, so the operation catalog, the built-in help and
the `CLAUDE.md` snippet are unchanged; the guide shows a line for the user to add if the variant works. The example
also sets `failIfUnavailable: true`, because otherwise commands run without a sandbox when it cannot start. Native
Windows does not meet the Docker requirement. On Linux and WSL2, sandboxed commands have a private localhost, so
the G2 check is not reliable there and counts as failed. `docs/agent-isolation.md` has a visible "Verification
status" note, the platform status, and the isolation and connection checks. Until someone verifies the example on
macOS, criterion 14 is not met.

**G2. OPEN RISK: the unlock page cannot prove its identity**. The admin UI is plain HTTP
on `127.0.0.1:8090`. While the gateway is not running (restart, upgrade, backup, Docker Desktop start), any
local process that can listen on that port, including a sandboxed agent if its sandbox allows local binding,
can serve a copy of the Unlock page and capture the master password. No server-side measure helps, because
the real server is not running at that moment. By the maintainer's decision the default allowed hosts are only
`127.0.0.1:8090`, not also `localhost:8090`: `localhost` may resolve to `::1`,
where the gateway is not published, so a listener on `[::1]:8090` could impersonate it even while the real
gateway runs; with `localhost` rejected by the Host filter, nothing legitimate works under that name and the
administrator is not trained to use it. Published ports are unchanged. Remaining mitigations are procedural and documented in the README (top section), in
`docs/security.md`, `docs/administration.md` (unlock, backup, upgrade) and `docs/agent-isolation.md`, on the Setup and Unlock pages and in `AGENTS.md`: open the UI only through the
`http://127.0.0.1:8090` bookmark (never a link), run `docker compose ps` before typing the master password,
stop agent sessions during backup, upgrade and restart, and verify that the agent cannot listen on local
ports (`nc -l 8090` / `python3 -m http.server 8090` refused while the gateway is stopped). That check is the only
exception to stopped agent sessions: its session must end, and port 8090 must be free, before the gateway starts;
otherwise a listener left by the check could serve the fake page. Claude Code's
`sandbox.network.allowLocalBinding: true` conflicts with the port check, so the `docs/agent-isolation.md` example
does not use it (G1). *Address in the notes:* the Setup and Unlock pages show these mitigations with the address
that was actually opened, not a fixed `127.0.0.1:8090`: the bookmark, the look-alike example (`[::1]:<port>` next to
`<host>:<port>`), the `nc -l <port>` / `python3 -m http.server <port>` check and "port <port> is free" use the host
and port of the request's `Host` header, taken only after `HostFilter` accepted it and then replaced by the
configured spelling of the matching `GATEWAY_ALLOWED_HOSTS` entry (never a forwarded header), rendered as text.
`HostFilter` compares the `Host` header with the host and port the request actually reached, so an entry without a
port never matches and the notes always have a port (only a `GATEWAY_PUBLIC_BASE_URL` without a port, used when no
entry matches, gives port 80). When the page was opened on `[::1]`, the look-alike example is `127.0.0.1:<port>`
instead, so it always names another concrete address. If the allowed host is a name, the notes add that the name must resolve only to
the address where the gateway is published; if the administrator allowed `localhost`, they do not warn against it.
The rejection of a foreign `Host` names the configured `GATEWAY_PUBLIC_BASE_URL` (JSON-escaped), never the rejected
value. `8090` remains the documented default everywhere else; the agent-facing help already uses
`GATEWAY_PUBLIC_BASE_URL` (F7).

**G3. Short README, details in `docs/`.** The README is the first page a visitor of the public repository reads, and its
length hid the important parts. The Docker requirement stays its first section, in full: the consequences, the
list of what counts as access, the `docker ps` check, and that the gateway cannot verify it. The G2 mitigations
stay there too. The other sections moved without loss of content: `docs/setup.md`, `docs/security.md`,
`docs/agent-isolation.md`, `docs/administration.md`, `docs/user-guide.md`, `docs/reference.md` and
`docs/development.md`. The unlock,
backup, upgrade and isolation instructions there keep their own G2 reminders.

**G4. No separate specification document.** The rules that every change is checked against are in `AGENTS.md`
(purpose, security contract, order of checks, architecture, testing and documentation rules), the reasons and
limits are in this file, the user-facing behaviour is in `README.md` and `docs/`, and the agent API is generated
from the operation catalog (`AGENT_API.md`). The acceptance criteria that tests cite by number are in
`docs/development.md`. A second document describing the same design would drift from the code; the original
pre-release specification is not kept.

## H. Batch launches

**H1. The admin session reads Jenkins without the master password** (`io.jgw.batch.JobBrowser`, `JenkinsCalls`,
`io.jgw.jenkins.JenkinsPortImpl`, `OperationLimiter` as `ConcurrencyGate`; refines E12). The home screen lists
Jenkins jobs one folder level at a time, searches names over the whole tree (one bounded request: 8 levels, 5000
items per level, 20 000 in total, cached in memory for 60 s per vault revision and dropped on lock) and counts
rule coverage on request. To show Run and Add to batch correctly, a search reads the definitions of at most its
first 20 matching jobs, one after the other within one concurrency slot; the buttons of the other matches, and of a
job whose definition could not be read, are disabled with that reason (fail closed). These are reads only: the same client as the agent operations (configured origin, no
redirects, bounded and secret-scanned JSON, Jenkins' `fullName` checked against the requested name, decision
B3), with the policy snapshot's timeouts. Every read holds one slot of the same concurrency counter as agent calls
and waits at most 10 s for it, so the UI and the agent together never exceed the configured limit. Views are not
journaled (they would flood the journal); nothing that changes state in Jenkins or in the policy is reachable
without the master password. A vault lock cancels the UI's in-flight Jenkins requests. **Considered and
rejected:** asking for the master password before browsing (more typing of the password into a page whose
identity cannot be proven, G2, for reads the administrator could do in Jenkins anyway).

**H2. Job display is separate from Agent access** (`JobBrowser`, `DisplaySettingsController`, `AgentAccess`). What
the home screen shows (hidden jobs and folders, the folder it opens at) is stored in `batches.db` (H10) and saved
with the admin session alone (CSRF-protected, journaled as `settings.display`, one ordinary record per save
with what was hidden or shown and the home folder in its encrypted details). It never grants or removes
anything: agent access is only the allowlist in the vault, changed with the master password on the Agent access
screen (formerly Jobs). A hidden folder hides its whole subtree; a folder opened explicitly still shows its
content, with a note. The tab shows one folder level at a time: Show all and Hide all set every item listed at
that level (not the deeper levels, which the gateway would have to read first), and "Set as home" on a folder saves
only the home folder (one at most; the Jenkins root by default), each through the same save and journal record.
Wherever the UI shows a job it shows the agent's rights as a badge (`R`, `RT`, `RS`, `RTS`,
`—` with the deciding rule as tooltip), and "View as agent" lists only what the agent can see; both are computed
from the current policy snapshot with the same `Allowlist` code that checks agent requests, so the screen and the
agent's real rights cannot differ. Both screens say this in one line and link to each other. If `batches.db` is
unavailable, everything is shown with the store's message.

**H3. Browser URL: link-only, in the vault, never requested** (`VaultAdminService.updateBrowserUrl`,
`JenkinsLinks`). The gateway may reach Jenkins under an address the administrator's browser cannot use (for
example `host.docker.internal`), so "Open in Jenkins" links can use a separate browser URL: absolute `http(s)`,
no user information, query or fragment, at most 2048 characters. It is stored in the vault and changed with the
master password like the connection, because a wrong link target is a phishing risk (the administrator would type
Jenkins credentials there). The gateway never sends a request to it and never uses the API token with it. Links
are built from the validated job name (`JobName.toJenkinsPath()`, each segment encoded), never from text Jenkins
returned, and open in a new tab with `rel="noopener noreferrer"`. Without a browser URL the connection URL is used.

**H4. One launch model: a single run is a batch** (`io.jgw.batch.LaunchService`, `BatchLauncher`, `LaunchForms`,
`io.jgw.core.TriggerParameters`, `io.jgw.jenkins.TriggerCore`). Run and Launch batch go through the same code: the
plan is stored in `batches.db` first (values encrypted, H10), then every run is sent by `JenkinsPort.trigger`, which
shares the parameter check (`TriggerParameters.check`) and the single POST (`TriggerCore`) with `builds.trigger`,
whose responses are unchanged. A batch sends **all** supported parameters of each run (the form shows the Jenkins
defaults), so a run does not depend on defaults changing between the form and the launch; a job with a parameter the
gateway cannot send (passwords, credentials, files, unknown types, names Jenkins reserves for the build request) is
skipped (shown on the form, nothing sent) rather than launched without it. A run is marked as being sent before its POST, the POST is never retried,
a timeout after sending is `UNKNOWN`, and runs found unsent after a lock or restart are marked as not sent and never
sent later. UI launches are the administrator's own actions: they are not limited by the agent's allowlist,
operation switches or hourly limits, but every POST holds a slot of the shared concurrency limit (H1). The launch
form is re-read from Jenkins on submit, but only after the confirmation (H5): a submit without the password or the
window, or with a wrong password, sends no request to Jenkins and offers the posted values again unchanged with the
password field. The form's values are merged per run as in H6. If the jobs' parameter definitions changed since the form was opened
(a fingerprint of positions, jobs, skip reasons and definitions differs), nothing is launched and the form is shown
again (HTTP 409). Each launch is journaled once, after all runs were handled (with a delay between runs, once the
first run was handled, H22), as `batch.launch` with the batch
number in its own journal column (journal schema 3) and the per-run values and
outcomes as an encrypted JSON document (journal details format 2, which binds the batch number into the
authenticated data). **Considered and rejected:** sending
only changed values like `builds.trigger` (a changed default in Jenkins would silently change the run), and writing
the journal record before sending (it could not contain the outcomes; the batch page and `batches.db` record the
progress in the meantime).

**H5. Launch confirmation window** (`LaunchConfirmation`, `AdminSessions`, `GatewaySettings.launchConfirmWindowMinutes`).
Every UI launch needs the master password (verified through the re-entry limiter, E1). After a correct password the
same admin session may launch without it for a configurable window: default 10 minutes, 0 to 30, stored in the
vault settings and changed with the master password on the Settings limits form. The window is only a time stamp
in the in-memory admin session record, capped at the session's absolute lifetime; it ends on its timer, End now,
sign-out, lock, session expiry and restart, an elapsed window is cleared and never comes back, and each opening
(with its planned end) and each end is journaled as `admin.launch-window`. An end by timer is written when the
gateway next notices it (the next launch, a new window or the end of the session), with the window's end as its
time; a restart loses an open window without a record, and the opening record already names its planned end. It is checked only by the launch route: policy routes still verify
the master password every time, and `/api/**` never accepts an admin session. **Residual risk:** while the window
is open, anyone who can act in that browser session (not a web page: CSRF, `Host` check and `SameSite=Strict` stop
those, but a person at the unlocked computer or a compromised browser profile) can launch any job the Jenkins user
may run without knowing the password. The administrator can set the window to 0. **Considered and rejected:** a
password on every launch only (much more typing of the password into a page that cannot prove its identity, G2),
and a window stored in a cookie or in `batches.db` (it would survive sign-out or restart).

**H6. Shared parameters are merged only when identical** (`io.jgw.batch.ParameterMerge`). On the launch form a
parameter is shown once under "Shared parameters" when at least two **runs** of the batch define it with the same
name, type, default and choices (in the same order); two runs of the same job count, so a job that is in the batch
twice shares all its parameters. The field is labelled with its runs per job ("used by payments/main ×2,
billing/api"). A parameter of a single run stays in its job's section. A parameter with the same name but another
type, default or choices stays in each job's section, marked "differs from other jobs", so one value is never sent
to jobs that interpret it differently. A job that appears several times in a batch has one section, and every value
used by more than one run can be overridden per run ("— shared —" keeps the shared value; the field shows how many
runs have their own value, e.g. "1 custom"). `batches.params` returns the same merge to the agent. Choice parameters
without choices are not shown (Jenkins would reject any value). When two runs of the same job resolve to the same
values, the form warns that Jenkins may merge them into one build.

**H7. Cancelling queue items, only the gateway's own** (`JenkinsPort.cancelQueueItem`, `io.jgw.batch.StopService`,
`BatchTracker`). Stopping a batch removes its queued runs from the Jenkins queue with
`POST /queue/cancelItem?id=<id>` (measured in `integration/jenkins/API-NOTES.md`: 204, the item then reports
`cancelled: true`). Cancelling queue items is otherwise out of scope (no agent operation does it). It is limited as tightly as the build
stop of C12: the id must be one that this batch stored from the `Location` of its own trigger POST (the agent and
the administrator never supply it); the gateway first reads the item and sends the cancel only if Jenkins still
reports it waiting **and** its `task.url` resolves to exactly the run's job (otherwise `JOB_MISMATCH` or
`ALREADY_LEFT_QUEUE`, no POST; a run whose item names another job becomes UNKNOWN and is no longer followed). There
is one POST per run, marked as sent in `batches.db` before it is made, never retried (invariant 7): a 404 or 422
means the item already left the queue, and so does a **500**: Jenkins answers 500 (not 404) to a cancel of an item
it still remembers as left, cancelled or started (measured, `integration/jenkins/API-NOTES.md` summary item 14), and
the item was read as waiting just before, so a 500 there normally means that it left the queue in between (measured:
a cancel that reached Jenkins while it reported the item as a `LeftItem` without a build got 500,
`integration/jenkins/API-NOTES.md` summary item 17). The tracker then reads the item again (GET requests only) and
acts on its real state: a started build gets its one stop in the same pass. An item that has left the queue but has
no build yet (a `LeftItem` that is neither cancelled nor has an `executable`; this lasted a few milliseconds when
measured) is read again up to 5 times, 200 ms apart, and all runs of one pass share a budget of 10 such reads, so a
stop holds the batch lock at most about one second longer per such run and two seconds per pass, however many runs
are caught that way (usually one or two); its build is stopped in the same pass if it appeared, otherwise by the next
tracking pass, still with exactly one cancel and one stop. Such an item is never cancelled (no POST), and the agent's `queue.get` still
reports it as waiting. An item that still waits after a cancel answered "already left" gets no second cancel, is
logged (rate-limited, with the batch number, the run position and an error code only) and its build is stopped once
it starts; every other failed answer stays an upstream error. The cancel is available only through a batch stop,
never as an agent operation of its own. Every request for a run (queue read, build read, stages, cancel, stop, and
the trigger of H4) names only the job that the run's encrypted data authenticates (H10): it is checked once per
tracking pass and compared again with the row read right before each request, so a `job` column edited in
`batches.db`, before or during a pass, never redirects a request to another job; such a run gets no request at all
(H8). The stored queue id and build number are authenticated with the run (H15, which closes the limit accepted
here before): an edited one makes the run damaged, and it gets no request. **Considered and rejected:** cancelling by job
(it could hit items queued by people or other tools) and a general `queue.cancel` operation.

**H8. Background tracking of batches** (`io.jgw.batch.BatchTracker`, Settings → Batches). Launched batches are
followed by the gateway itself, independent of any open page, so the batch page, the journal and the agent see
current state: one daemon thread runs a tick every poll interval (3-30 s, default 10 s, stored in `batches.db` and
changed from the admin session because it changes no rights; journaled as `admin.settings.batches`). A tick looks
at every launched, unfinished batch while holding **one** slot of the shared concurrency limit (it waits at most
one interval for it and otherwise skips the tick), so tracking can never use more than one Jenkins connection;
QUEUED runs read their queue item (a forgotten item is looked up among the job's last 100 builds by `queueId`, else
UNKNOWN), RUNNING runs read their build and, for pipelines, their stages; the "slower than usual" mark compares a
running stage with the median of the same stage in the last 5 completed builds (`wfapi/runs`, cached 10 minutes
per job) and a freestyle build with Jenkins' estimated duration. Individual polls are not journaled (failures keep
the stored state and are logged at most once a minute per batch); one `batch.finished` record with source
`gateway` is written when a batch reaches its final state. While the vault is locked there is no Jenkins token in
memory, so tracking pauses (a lock cancels the tick in flight) and continues after the unlock from the stored queue
ids and build numbers. Tracking only reads, except for the cancel and stop requests of a stopped batch (H9);
nothing is ever triggered again, also not after a restart. The batch page polls only `batches.db`. *Runs whose
stored data fails the integrity check (H10):* every pass checks the job of each run it follows against the run's
encrypted data (one read per batch and two AES-GCM decryptions per queued or running run, next to at least one HTTP
request per such run, so the cost is negligible) and compares it again before each request (H7). A run that fails
gets no request of any kind, then or later: it becomes UNKNOWN with the reason that its stored data failed the
integrity check, that the gateway sends no request for it and that it cannot tell whether Jenkins has a build of it
(the same text for every damaged run, also one that was never sent). It is not left in a non-final state, so the batch still ends; its status is derived as usual (H9: the
UNKNOWN run counts as not successful), the batch page shows the batch and the run as damaged, and its
`batch.finished` record says `damaged: true` and names no job for that run. When that record is written while the
vault is locked (a launch that ended on a lock), the check cannot be made: the record then says
`integrityUnchecked: true` and names no job at all.

**H9. Batch and run status rules** (`BatchStatus.derive`, `RunStatus`, `BatchCompletion`, `StopService`). A batch
that was asked to stop is ABORTED from that moment, whatever its runs end with; otherwise it is RUNNING while any
run is PENDING, QUEUED or RUNNING, then SUCCESS (every run succeeded), FAILED (no run succeeded) or PARTIAL. A batch
is finished once, when every run is final; its end is the end of its last run. Runs move only forward (a final
status never changes); UNKNOWN means the gateway lost track (queue item and build no longer found, an item of
another job, a build Jenkins no longer has, or a trigger whose answer was lost) and is final. Runs that Jenkins
merged into the queue item of an earlier run of the same batch keep a link to it, are never tracked or cancelled on
their own and mirror that run's state. A stop stores the request first (no further run is sent), then: a run not
sent yet becomes CANCELLED without a request; a queued run gets one cancel (H7); a running build gets one stop
(C12); within one pass every cancel is sent, oldest queue item first, before any build is stopped, because a stopped
build frees its executor and a waiting run of the same batch (Jenkins starts the oldest waiting item of a job first)
would otherwise start before its cancel arrives; a run that left the queue between the check and the cancel is read
again and normally stopped in the same pass, otherwise by the next tracking pass (H7); a run whose trigger was still
in flight, or whose item could not be read, is stopped by tracking as soon as it shows up; finished runs are left
alone; runs whose stored data fails the integrity check (H10), at any position and also finished ones, get no
request and are reported by position only (the `batch.stop` record and the stop result name only jobs that
authenticated in the stop's own reads); unfinished ones become UNKNOWN as described in H8; the other runs are cancelled and stopped as usual. The
batch page offers Stop on a damaged batch only while a run that passes the check can still be cancelled or stopped,
and hides Rerun, Download and Save as template there, which the server refuses anyway. **Accepted:** Jenkins has no
request that cancels several items at once, so a build that gets a free executor in the first milliseconds of a
stop, before its cancel is sent, can start; it is normally stopped in the same pass (otherwise by the next tracking
pass, H7), but a build shorter than that pass (about 0.1 s for a trivial freestyle job, measured by
`BatchIntegrationTest`) may end normally first, and so may a short build that only the next tracking pass reaches. A
stop of a finished batch changes nothing. Every stop is journaled as `batch.stop`; single runs cannot be stopped.

**H10. Batch storage in a separate `batches.db`** (`io.jgw.batch.BatchStore`, `BatchDatabase`, `BatchCrypto`).
Batches, their runs, templates, the cart and the job display settings are kept in their own SQLite file next to the
vault and the journal, not in the journal: unlike the journal, this file is never moved aside and re-created. It is
identified by `application_id` "JGWB", `user_version` 3 and a one-row `schema_version` table, and an existing file
is accepted only if it passes `quick_check`, contains exactly the expected tables, indexes and column definitions
(no extra tables, triggers or views) and passes `foreign_key_check` (no run, template item or template tag whose batch
or template does not exist: the gateway writes only with foreign keys enforced, so such a row was written by
something else, for example planted for an id that is not assigned yet); a file of an older version (written by a
pre-release build) is refused (E21). A file that fails any check is left untouched, and every batch feature is off
with a message to restore `batches.db` from a backup; a file written by a newer gateway is reported as such; only a
missing or empty file is created. Corruption reported by SQLite while running switches the store off the same way
until a restart. Nothing is deleted automatically. Parameter values and the parameter definition snapshot of every
run are encrypted with AES-256-GCM under the vault's batch key (E19); the authenticated data binds each blob to its
kind, batch number, position and job name, so an edited job column or a blob swapped or copied between runs or
batches fails the integrity check, and such a run is reported as damaged instead of being used. The batch page,
Grant access from a batch, reruns (H11) and the archive download of the UI and of the agent run the same check as
the agent's batch operations: a batch that fails it is shown as damaged (never as "Visible to agent", the damaged
runs marked), Grant access refuses it, and its archive is refused before any request to Jenkins. Each of these
reads the batch once (`BatchStore.authenticatedBatch`, one read transaction) and uses only the job names that
authenticated in that read for its decision, its output and its Jenkins requests; the archive keeps that read for the
whole download. Since H15 that check also covers every column of the batch row and of each run row and the number of
runs. So no right is offered on a job name that did not authenticate, and no log, artifact or build is
requested under one. The batch page shows a damaged run without its job, build and console links. The batches list runs
the same check on every batch it shows (at most one page of 25, each check decrypting the two blobs of every run of
that batch, so at most 25 x 50 x 2 AES-GCM operations per page view) and marks a failing batch as damaged: its search
matches the plain-text `job` column, so an edited name can still add a batch to or drop it from a result, but such a
batch is never presented as a genuine match. **Templates** are authenticated too (table `template_seal`): each template has a tag made with the same batch key and the same AES-256-GCM blob format, over an
empty plaintext, whose authenticated data binds its own purpose string (`jgw/batch-template/v1`, distinct from the
runs', so a run blob can never pass as a template tag), the template id, every stored column (name, description,
creation time, the clone link and its name), the number of items and each position with its job name, all
length-prefixed. An edited, reordered, added or removed item, an item copied from another template, an edited name
or description, and a tag copied from another template all fail the check. The tag is written in the same
transaction as the template and covers only what that save wrote: if items or a tag already exist for the new id
(possible only by editing the file, see the foreign keys above; also while the gateway runs), or if the rows read
back differ in any way from the template being saved (id, name, description, clone link and its name, creation time,
and the jobs in order), the save is refused with a message that the batch storage holds unexpected data, and nothing
is stored. A new batch whose number already has runs in the file is refused the same way. Reading a template needs the key (VAULT_LOCKED
while the vault is locked; the admin UI and the agent API are not reachable then anyway). A template that fails the
check is listed as damaged on the Templates screen (only Delete is offered; the deletion is journaled as
`template.delete` with `damaged: true` and without job names) and is refused before any request to Jenkins and
before any rights are proposed: the launch form, *Fill from last launch*, the launch itself, the Jenkins check of its
jobs, Clone (also a save that names it as the source) and Grant access (page and grant). For the agent it does not
exist: `templates.list` leaves it out and `batches.create` with its id gets exactly the answer for an unknown
template, so the refusal is no oracle, and nothing (no batch, no draft) is stored. The gateway seals only a template it saves itself, and only the rows that save wrote, so a template without a valid
tag stays damaged for good. *Still not authenticated:* whether a template exists at all (the batch rows and run rows are authenticated
since H15): deleting a template with its tag is not detected, and someone who kept an old copy of `batches.db` could bring back a
deleted template exactly as it was once saved (ids are not reused by the gateway, so it comes back under its own
id). An edited `sqlite_sequence` can make the gateway assign an old id or batch number again. For templates that
gives no old content any validity: rows left over for that id refuse the save, and a tag covers only the id together
with what the new save wrote. For batches, rows present when the new batch is inserted refuse the insert, and old rows put back later do not
authenticate (H15). The cart is plain text and not authenticated: it only prefills the template editor and the launch
form, where the administrator sees the job list and submits it, and the save or launch checks it like any other
input. *Fill from
last launch* finds the last launch through the plain `template_id` column; it still requires that batch to pass its
own check and to have exactly the template's jobs. Batch and job names,
statuses and times can be read without the key, and so can templates (plain text in `batches.db`; the key is needed
only to verify them, and the gateway reads them only together with that check); run values cannot. The batches list
also needs the key for its integrity check (the admin UI is reachable only while the vault is unlocked). Batch numbers
start at 1 and are not reused by the gateway (see `sqlite_sequence` above). The database is no source of policy: whether an agent or a job
may be used is always decided from the vault. History has no expiry: batches stay until the administrator deletes
one on its page (admin session alone, CSRF protected, because deleting history widens no rights). The deletion
removes the batch, its runs and their encrypted values from `batches.db` only (the builds in Jenkins are never
touched), is refused while the batch is still running (its runs are still tracked), and is journaled as
`batch.delete` with the batch's number, name, status and source. **Considered and rejected:** an automatic retention
period (it would silently remove the source of later reruns and the evidence of what was launched; the journal keeps
its own bounded history).

**H11. Reruns, drafts and Grant access** (`io.jgw.batch.RerunService`, `DriftCheck`, `DriftReport`, `RerunNote`,
`DraftService`, `AccessGrants`; `VaultAdminService.addRules`; `BatchesController`, `LaunchController`,
`GrantController`). A rerun always creates a **new** batch linked to its source ("Rerun of #41", kind `all`,
`failed` (every run that has ended without success), `run` or `changes`); the source batch is never modified. Every
launched batch can be rerun, also while it is still running: its runs go on, and the new batch starts additional
builds under the same confirmation, rights, limits and checks as any launch. A run that has not ended has not failed,
so `failed` never takes a waiting, queued or running run; `all`, `run` and `changes` take runs in any state. More runs
may fail while the administrator confirms, so the confirmation and the launch form of `failed` carry the runs they
showed, and if the failed runs are different on submit, nothing is launched. **Accepted:** Jenkins may merge a run
with an identical one of the source batch that still waits in its queue. Both batches then follow the same queue item
and build (merge links exist only within one batch, H9), so stopping either batch cancels or stops it for both, as
for any two launches of the same job with the same values. A draft is launched instead of rerun, and a batch whose
stored data fails the integrity check (H10) is never rerun, so a value edited in `batches.db` can never be sent. The
stored values and definition snapshot of each
run are compared with the job's current definition (`DriftCheck`, pure, also meant for the agent's rerun): a new
parameter gets its Jenkins default; a removed one is not sent; a changed default keeps the stored value and offers
the new default; changed choices keep the value if it is still a choice and otherwise block the launch until one is
picked; a changed type keeps the value if the new type accepts it and otherwise proposes the default; a new
parameter the gateway cannot send, a disabled, missing or no longer launchable job skips the run; a stored value
that the unchanged definition no longer accepts is replaced by the default and reported. Without any change the
rerun needs only a confirmation (master password or launch window, H5), and the definitions are read again on
submit: if anything changed meanwhile nothing is launched and the form opens. Otherwise, and always for "with
changes" (which may also remove runs), the launch form is pre-filled with the proposed values and marks each change
next to its field; the posted runs must be the source's runs in order (or an ordered subset for "with changes").
A rerun is journaled as `batch.rerun`: the launch record plus the source batch, the kind and, per change, what was
done with it (`kept`, `defaultUsed`, `overridden`, `notSent`, `skipped`, `runRemoved`), names and kinds only; the
values are in the launch part. A **draft** (saved by the agent without the rights to trigger its jobs) is launched
only from the admin UI: "Launch once" (master password or window) checks the stored values against the current
definitions with the same checks as every launch and launches the draft as it is, with the delay between runs chosen
on the page (H23) (same number, journaled as
`batch.launch` with `draft: true` and the draft's source); if one value fails, nothing is sent and the launch form
opens with the stored values and the failed checks. **Grant access** proposes the allowlist rules that give the
agent the missing rights (read for a hidden batch; read and trigger for a draft or a template; refined by H25: a
grant of trigger also grants stop): one exact rule per
job, which copies the rights, parameter constraints and note of the rule that decides about the job today (an
existing exact rule gets the right added in place), or one `folder/**` rule for the deepest common folder, offered
only when it gives every job the needed rights, with the number of other indexed items it would decide about.
Overriding an exclusion rule is said explicitly. It is a policy change: master password every time (never the launch
window), the form's vault revision (stale: 409), and the option's fingerprint is compared with the proposal computed
again from the current allowlist; the vault itself refuses a grant that drops constraints or rights of the rule it
takes over from. **Considered and rejected:** refusing to rerun a running batch (a failed run could be repeated only
after the slowest one ended, although a new launch of the same job is always possible), silently re-sending
stored values after a change in Jenkins (a removed choice or a new default would change the run unnoticed), and
merging rights into broader rules (rights are never merged between rules; a broader rule would expose more jobs than
asked for without showing them).

**H12. Templates store jobs only; no editing, clone instead** (`io.jgw.batch.TemplateService`, `BatchStore`,
`TemplatesController`, `LaunchController`). A template keeps a name (at most 120 characters), an optional description
(at most 1000) and an ordered list of jobs (repeats kept, at most "Runs in one batch", at most 500 templates, counted
in the same transaction as the insert). It never stores parameter values: values come from the Jenkins defaults at
launch, or from **Fill from last launch**, which takes the stored values of the template's last *launched* batch
(drafts do not count) only if that batch has exactly the template's jobs and passes the integrity check (H10), and
runs them through the same drift check as a rerun (H11). A saved template is never modified; **Clone** opens the
editor pre-filled and saves a new template (the link to its source is dropped if the source was deleted meanwhile).
Saving and deleting need only the admin session (CSRF protected, journaled as `template.create` and
`template.delete`): a template grants nothing and sends nothing, and every launch from it needs the usual
confirmation (H5). A launch posted for a template must contain exactly its jobs, and every use of a template requires that its stored
data passes the integrity check of its tag (H10). Deleting a template keeps its name
on the batches launched from it. Whether the agent can see a template (read on every job) or launch it (trigger on
every job and the batch operation enabled) is always computed from the vault. **Considered and rejected:** editing in
place (a launch would no longer match what the template said when it ran, and the last-launch values would silently
apply to other jobs) and storing default values in the template (they would go stale against Jenkins without the
drift check).

**H13. Rejected: keeping the master password in the admin session or the browser** (no code; `LaunchConfirmation`
implements the alternative, H5). Remembering the master password after sign-in (in the server-side session, a cookie,
browser storage or a password field filled in again by the page) would spare the administrator typing it for each
launch. It is not done: invariant 2 requires every policy change to verify the master password inside the vault, and
a stored password would let anyone who controls the browser session (a person at the unlocked computer, a
compromised browser profile, a page that cannot prove its identity, G2) change policy and decrypt the vault without
knowing it. The launch confirmation window (H5) covers the actual need, a series of launches, without keeping the
password: it stores only a time stamp, applies to launches only and never to policy changes. **Revisit** only with a
design that keeps the secret outside the browser and the gateway process memory, for example a hardware-backed key
or the operating system's key store, and that still re-verifies policy changes in the vault.

**H14. A queue cancel answered "already left" does not count against the agent's stop budget**
(`StopService.stopForAgent`, `JenkinsPort.cancelQueueItem`, H7). Before an agent's `batches.stop` changes anything,
one entry of the hourly stop budget is reserved for every run that may need a request to Jenkins. A cancel POST that
Jenkins answers with 404, 422 or 500 (the 500 is measured: Jenkins answers it for an item it remembers as left,
cancelled or started, `integration/jenkins/API-NOTES.md` summary items 14 and 17) is reported as "already left the
queue", not as sent, and the entry reserved for that run is given back although a POST reached Jenkins: Jenkins did
not act on it. The entry stays charged when the run is then stopped as a build in the same pass (that stop is a POST
Jenkins acts on) or when the run is left to tracking. Decided by the maintainer (this was already the behaviour;
`BatchTrackerTest` pins it). **Considered and rejected:** charging every POST that was sent (the budget limits what
the agent can make Jenkins do, and an answered "already left" did nothing).

**H15. Every batch row and run row is sealed** (`BatchStore`, `BatchCrypto`, `BatchDatabase`; `batches.db` version 3,
E21; closes the limits of H7 and H10 on unauthenticated batch columns, queue ids, build numbers, the number of runs and
reused batch numbers). Each batch gets a random 16-byte `batch_id` and stores its number of runs (`run_count`). The
batch row carries a seal over all its columns, and each run row a seal over the `batch_id` and all its columns,
including both encrypted blobs exactly as stored (so a blob of the same run put back from an older copy, such as the
draft values after a launch, fails too): an AES-256-GCM tag under the vault's batch key over an empty plaintext, with the same blob format as the template tags,
whose authenticated data is a purpose string (`jgw/batch-header/v1`, `jgw/batch-run-state/v1`, distinct from all
others) followed by every column, type-tagged and length-prefixed. The run blobs (H10) are bound to the `batch_id`
too (`jgw/batch-run/v2`). Every write checks the seals of the rows it changes, writes and reseals them in the same
transaction, and never writes a damaged row; write transactions take the write lock when they begin (SQLite
`IMMEDIATE`), so a row cannot change between its check and the write. A read (`authenticatedBatch`, one transaction)
accepts a batch only when the batch row's seal holds, the rows are positions 1 to `run_count` without gaps and every
run row's seal and blobs hold. So an edited queue id, build number, status, stop or cancel mark, a swapped, added or
removed row, and rows of an old batch whose number was handed out again (another `batch_id`) all make the batch
damaged, with the consequences of H8-H10: such a run gets no request to Jenkins and is shown as "unknown" without
queue item or build, the agent gets the answer for an unknown batch, and the batch page offers only Stop (for runs
that still pass) and, once the batch has finished, Delete. A batch whose own row is damaged gets no request at all
and can always be deleted. The
vault key is needed for every batch read and write (`VAULT_LOCKED` otherwise); a launch that is interrupted by a lock
keeps the outcome of a sent trigger in memory until it can be written, and a restart before that leaves the run
UNKNOWN. **Not covered:** rollback. An older sealed version of a single batch row or run row, of all rows of a batch,
or of the whole file authenticates again (nothing stores a counter outside the file). Effects: a stop or cancel sent a
second time; a finished or stopped batch shown as running again and finished again; a sent run shown as "not sent" and
its build not followed. Also not covered: whether a template exists (H10), and the display-only reads that need no
key (batch search and run counts, unfinished batches to look at, the count of unlaunched drafts per token, the cart,
job display and tracking settings); each batch they lead to is checked when it is read. The short stop window of H9
is unchanged. **Considered and rejected:** a version counter in the vault (every tracking update would rewrite the
vault), binding the run seals into the batch row's seal (putting back an older complete batch has the same effects)
and encrypting the whole rows (the lists and the search would need the key and a decryption per row).

**H16. Runs of the same job are sent in batch order** (`BatchLauncher`). A batch may contain one job several times
with different parameters. When all runs were sent at once, Jenkins could receive them in another order than the
batch, so position 1 could get a later queue item and build number than position 2. The launcher now sends the runs
of one planned job one after another by position: a run's trigger is sent only after the previous run of that job
has finished its send attempt (answered, skipped, refused, failed or unknown). Runs of different jobs are still sent
at the same time, limited only by the concurrency gate, so their queue and build numbers say nothing about order.
Each run keeps all its checks and stays independent: a refused, failed or unknown run does not block the later runs
of its job, and a stop request or a vault lock ends each remaining run without a request, as before. The chains are
keyed by the planned job of each position, never by the stored row, so a damaged row cannot join or delay another
job's chain. Merge linking (H9) is unchanged and now matches reality: the earlier position is the run whose trigger
created the shared queue item. Nothing is retried (invariant 7).
**H17. `batches.db` version 4: delay and send time, sealed only when present** (`BatchDatabase`, `BatchStore`,
`BatchCrypto`; refines E21, H10 and H15). A batch may carry a delay between its runs (`batch.delay_seconds`, 1 to
3600 whole seconds, NULL for none), and each run records when its trigger POST was, or may have been, sent
(`batch_run.sent_ms`, written in the same write that sets `sent`, never reset). The time of the next send is
computed from the last send and the delay, never stored (H19). A version 3 file (the 1.0.0 format) is validated
exactly as before and then upgraded when the gateway starts, before the unlock: one transaction adds the two
nullable columns with `ALTER TABLE ... ADD COLUMN`, rewrites no row and sets both version records to 4. A file that
fails validation or changes meanwhile is not upgraded and is left as it is; versions 1, 2 and anything newer than 4
are refused as before. A new file is created with the version 3 statements followed by the same two statements, so a
created and an upgraded file have identical schema text. Because the upgrade has no batch key, the new columns enter
a row seal only when they are not NULL, as a suffix `0x05, len(i32) column name, typed value` after the unchanged
version 3 content. The version 3 content is prefix-free (count first, self-delimiting columns), so a content with a
suffix can never equal a version 3 content, and rows sealed by version 3 still verify; adding, changing or removing
either value in the file makes the row damaged, with the consequences of H15. An upgraded file cannot be opened by
version 1.0.0 again. The defaults of the launch form (from how many runs the delay is proposed, default 10, 2 to
1000; the delay prefilled then, default 60 s) are UI settings in `batches.db`: they grant nothing and are not
enforced. **Considered and rejected:** resealing every row during the upgrade (that needs the vault key, so the
store would stay unusable until the unlock), and always sealing the new columns (every version 3 row would then fail
its seal).
**H18. Batch page: run details in expandable grid rows, plain job names** (`fragments/batch-grid.html`, `BatchGrid`,
`app.js`). Instead of a separate "Runs" section that the poll updated out of band, each run's details (parameter
values, tests, reason, queue item, per-run Rerun, damaged note) are a detail row under the run's row in the stage
grid, so the one swap that refreshes the grid always shows details from the same read. The rows are rendered open,
so the page works fully without JavaScript; with JavaScript `app.js` collapses them behind an accessible toggle and
keeps the open ones open across polls, in memory per page by run position. Job names on the batch page are plain
text: the build and console links are the only links to Jenkins, so a run without a build has no Jenkins link, which
was accepted. The data that is decrypted and shown, and the protections for damaged runs, are unchanged. A finished
run with a build but no stages and no reason says "No stages (freestyle job)" or "No stages reported by Jenkins"
instead of showing an empty cell.
**H19. Delay between runs: one chain, stored schedule, continuation after unlock, 30-minute limit, checks at every
send** (`BatchLauncher`, `DelaySchedule`, `StopService`, `AgentTokenStatus`; changes the rule of H9 and H10 that a
run left PENDING is never sent later, for batches with a delay only). A batch launched with a delay (1 to 3600 s,
sealed in the batch row, H17) is sent by one launcher chain per batch in position order across all jobs. Each run is
due one delay after the latest stored send time of a run whose POST was or may have been sent, or at the batch's
start if nothing was sent; runs that sent nothing add no pause. The chain sleeps exactly until the due time with no
gate slot or policy snapshot held, is woken by a stop (which cancels the waiting runs) and ends on a lock. The
recovery of the next unlock continues it from the stored schedule, while a run that was being sent becomes UNKNOWN
and is never posted again (invariant 7). A run found more than 30 minutes past its due time ends, with all later
runs, as "Not sent: the gateway was not available at the scheduled time.", so an old schedule never fires long after
the user's intent. Batches without a delay keep the rule that unsent runs are never sent later. A template stores no
delay and a rerun does not inherit one: it is chosen for every launch.
Because sends can happen long after the confirmation, every delayed send checks the current vault policy again and
fails closed. For agent batches: the creating token by its id (`AgentTokenStatus`, a port of `io.jgw.core`
implemented by the vault), the operation switch, read and trigger on the job, the current rule's constraints, and
one hourly trigger entry taken at send time (the reservation at creation remains the admission check and is given
back once the batch is stored). For UI batches: the sealed job and the definition snapshot. There is never more than
one live chain per batch, and the store's "mark as sent, once" write must succeed before any POST. A changed or
damaged schedule sends nothing. **Accepted limits** (listed in security.md): continued sends after an unlock need no
new confirmation; the hourly counters reset on restart (C6), so sends continued after a restart can add to the
triggers of the hour before it; putting back older sealed run rows of `batches.db` (H15) makes a delayed batch
send those runs again, repeatedly and without an unlock while it is being sent; UI-launched waiting runs are checked
against nothing in the vault's policy at send time (they survive the end of the confirmation window and a sign-out
without a lock); the agent's delay has no switch or limit of its own; and later sends are not journaled one by one.
*Amended by H20, H21 and H22:* a clock set back no longer makes the runs wait longer (H20), a change of the Jenkins
connection ends the waiting runs of every delayed batch (H21), and the launch is journaled once the first run was
handled and every later send and every continuation has a record of its own (H22); all three were accepted limits here
before. *Amended by H23:* Launch once and the rerun confirmation choose the delay like the launch form.
**H20. Delay between runs: the wait is capped by the current time and bounded on the monotonic clock**
(`DelaySchedule.nextDue`, `BatchLauncher`; amends H19). The due time of the next run is computed from stored wall-clock
times, so a clock set back behind them made the chain sleep for as long as the clock went back. Every real send and
the batch start lie in the past, so the next run can never legitimately be due later than one delay from now (later
than now when nothing was really sent yet): the launcher caps the due time there, and `DelaySchedule.estimate` (what
the batch page and `batches.get` show) applies the same cap. In addition, when the chain first sleeps for a position
it fixes a deadline on the monotonic clock (`System.nanoTime`, injectable like the clock and the waiter for tests):
the time then left until the due time. The run is sent when either the wall clock reaches its due time or the
monotonic time reaches that deadline, whichever comes first; every later round for the same position (a wake by a
stop, a lock notice or a connection change, a sleep slice) keeps the deadline and never extends it. In the normal
case both clocks agree and nothing is sent earlier than before. The wall clock still wins when it comes first,
because the monotonic clock may not advance while the machine sleeps. A clock set forward is unchanged: the 30-minute
rule ends runs that are too late. The deadline lives in the chain only; after a restart or an unlock the new chain
starts a new one, bounded by the cap (at most one delay). No storage format changes. **Considered and rejected:**
storing the monotonic deadline (it means nothing in another process) and dropping wall-clock due times (they are
what survives a restart).
**H21. Delay between runs: a change of the Jenkins connection ends the waiting runs** (`BatchLauncher`, `BatchStore`,
`BatchCrypto`, `JenkinsConnectionListener`, `VaultAdminService`; amends H19). Waiting runs of a delayed batch used to
be sent to whatever Jenkins was configured at send time. Now every batch with a delay, from the UI or an agent, is
bound when it is launched to the connection it was launched with: a seal (AES-GCM tag with the batch key, purpose
`jgw/batch-jenkins/v1`) over the batch number, the random `batch_id`, the connection URL and the Jenkins user name,
read before the batch is stored and written once, never replaced, into the existing `ui_setting` table under
`batch_jenkins:<number>`. Every round of the chain (before it sleeps or sends) and every send, with the endpoint of
the very call that would post, verify the seal against the current URL and user name; when it does not verify the
waiting runs end as ERROR "Not sent: the Jenkins connection was changed.", and when there is none or it is malformed
as "Not sent: the Jenkins connection of this batch cannot be verified." (both start with "Not sent", so
`DelaySchedule.realSend` treats them as no send). A change is another URL or user name; a new API token, CA PEM or
plain-HTTP mark is the same Jenkins and changes nothing. After a save that changes URL or user name the vault tells
every `JenkinsConnectionListener` (a port in `io.jgw.core`), and the launcher wakes all sleeping chains so they end at
once; correctness does not depend on that signal, because the check reads only stored data and so also holds after a
crash, restart or lock between the save and the chains noticing it. Runs already sent are tracked as before and never
posted again (invariant 7). Batches without a delay are unaffected. The binding fails closed: deleting it, copying it
from another batch or editing it never lets a run be sent, and a delayed batch launched before this change (no
binding) sends nothing more after the upgrade. Not covered: a different Jenkins under the same URL and user name, and
changing the connection away and back while no chain of the batch ran in between (the next send then matches again).
**Considered and rejected:** a new nullable sealed column and `batches.db` version 5 (the same protection with a
schema upgrade; the `ui_setting` row needs none and can only restrict), a "connection changed at" time in the vault
compared with the batch's start (a vault payload schema change, and wrong when the clock was set back), and cancelling
the runs only in the request that saves the connection (lost on a crash or lock before it runs).
**H22. Delay between runs: the journal records the launch at once, every later send and every continuation**
(`BatchJournal`, `BatchLauncher`, `LaunchService`, `AgentLaunches`, `UiJournal`, `JournalImportance`,
`HistoryController`; amends H4 and H19, no journal schema change). The `batch.launch` record of a UI launch used to be
written when sending ended, hours later for a batch with a delay and never if the gateway restarted first, and the
later sends were not journaled at all. Now, for a batch with a delay only: the launch record (`batch.launch`, or
`batch.rerun`; for an agent the record of its `batches.create` or `batches.rerun` call) is written as soon as the chain
handled the first run, the moment an agent's call returns, with the delay, the first run's outcome and the other runs
marked `waiting`; if the chain ends without handling a run (a lock or a stop before the first send), when it ends;
never a second time. Every run the chain handles afterwards, sent or not, gets one `batch.run.send` record: the job of the run in the
job column, `status` OK when Jenkins queued it, otherwise an error code (`FORBIDDEN` for a refusal by the gateway,
`UNAUTHORIZED` for a revoked token, `RATE_LIMITED`, `TIMEOUT` for an unconfirmed send or an overdue run, or the code of
the Jenkins or parameter error) and the stored reason as error text; runs ended together for one reason (schedule
damaged, overdue, connection changed) share one record listing them, because one cause with N identical rows reads
worse; runs cancelled by a stop are in the `batch.stop` record already. A run of an agent batch whose call waited for
it is in the call's record and gets none of its own; when the call could not wait (one concurrency slot), it gets one.
A continuation by the recovery of an unlock or restart writes one `batch.resume` record before it sends anything,
with the waiting runs and the runs it ended as UNKNOWN because the gateway stopped while sending them (without a
continuation those get a `batch.run.send` record instead). The encrypted document holds positions, authenticated job
names (damaged runs by position only, as in H10), outcomes, send times, queue ids and reasons, `continued: true` and
`resumed`; no parameter values (they are in the launch record and never change). **Attribution:** the source is the
batch's creator, `ui`, or `agent:<name>` while that token is valid and `gateway` afterwards, so that a new token given
the same name never reads these records through `me.journal` (C18); there is no request id, because no request is
answered. Both operations are important (E11) and accepted by the UI sink only from these sources. **Failure rule:**
the existing one for journal writes, best effort (E11, C15, `JournalRecorder`): records are written after the outcome
is stored and outside the gate slot, a failing or full journal is logged and counted, and nothing the chain decides
depends on a record, so a journal problem can never cause a second POST (invariant 7). The Journal screen labels the
batch events and filters them by operation as before. **Considered and rejected:** writing the send record before the
POST (it could not hold the outcome, and a failure there would have to block or be ignored anyway), failing closed on
a journal that cannot be written (it would stop a confirmed batch because of a full disk, unlike every other trigger
path), and one record per run for runs ended together.
**H23. Delay between runs on the launches that skip the form** (`BatchesController`, `LaunchDelay`, template fragment
`fragments/launch-delay`; changes the earlier rule that Launch once uses the agent's delay as saved and a rerun without
changes is sent without a delay). The rerun confirmation and the draft page's Launch once have the same delay control
as the launch form: the same checkbox and seconds field, the same server-side check (unticked means no delay whatever
the field holds; ticked needs a whole number from 1 to 3600), and the same place in the order of checks (after the
confirmation and the check that the form is current, before anything is launched or read from Jenkins). An invalid
value launches nothing and shows the page again with the choice kept, as does a wrong or missing password. The rerun
page opens ticked with the default delay when the rerun has at least the threshold number of runs, otherwise
unticked; the source batch's delay is never inherited (H19), so the delay is chosen anew for every launch. Launch once
opens ticked with the agent's value when the draft has one, otherwise by the threshold rule; the administrator's
choice is what is launched, and unticked means no delay even when the agent asked for one. One control in two places
replaces a silent rule that the page could only describe: a large rerun was otherwise sent all at once unless the
administrator went through Change values. When these pages fall back to the full launch form (the jobs changed), the
form opens with its own default.
**H24. Lock and delayed batches** (`DelayedSending`, `UiModelAdvice`, `AuthController#lock`; Lock unchanged). While a
launched, unfinished, unstopped batch with a delay has waiting runs, a line under Lock and Sign out says how many are
still sending, that Lock pauses them until the next unlock (runs more than 30 minutes late are then not sent), and
that Sign out without locking lets them continue. Lock stays a single immediate action with no confirmation, because
it is the emergency brake. The count is read from the store without changing it and is computed just before the
lock, since the store cannot be read once locked. It is passed to the Unlock page only as a one-time flash value of
the browser that pressed Lock, because the Unlock page is visible without a session and must not tell any other
visitor about batches. Sending while locked was considered and rejected: it would require keeping the Jenkins token
and batch keys available after a lock, which is what the lock exists to prevent.

**H25. A grant of trigger includes stop** (`io.jgw.batch.AccessGrants`, `GrantController`, `templates/jobs-grant.html`,
`fragments/rule-form.html`, `app.js`; refines H11; decided by the maintainer). Whenever Grant access gives the agent
the right to start builds, every rule it adds or widens also gets the stop right: a new exact or folder rule is read +
trigger + stop (a rule copied from the rule that decides today keeps its constraints and note and gets stop), and a
widened rule keeps its rights and adds trigger and stop. A grant for a read-only need (a launched batch the agent
should see) still grants read only. An agent that may start a build must be able to stop it; before, the stop right
had to be added by hand on the Job access page. The grant page says so in its context sentence and in a warning that
is always visible. **Not changed:** what counts as missing (read, and trigger when needed; a job the agent can trigger
but not stop is not missing and gets no Grant access prompt), existing stored rules (no upgrade or migration changes
them; nothing gets permission automatically, AGENTS.md section 1), the rule model and the vault (trigger without stop
stays valid), the fingerprint and the vault's check that a grant only adds rights, and the manual rule form, whose
rights stay separate checkboxes: ticking "Start builds" also ticks "Stop builds" in the browser only, only on a change
by the administrator (an existing rule opens unchanged), it can be unticked, and the server stores the boxes as posted.
**Accepted:** the stop right applies to any running build of the job, not only to builds the agent started; it is
still usable only while `builds.stop` or `batches.stop` is enabled, and within the hourly limit of trigger and stop
calls.
