# User guide: launching jobs from the web UI

How to browse jobs, launch batches, follow, stop and rerun them, keep templates, download logs and artifacts, and read
the journal. First-time setup: [setup.md](setup.md). Unlock, settings, backup and troubleshooting:
[administration.md](administration.md). Numbers and limits: [reference.md](reference.md).

Open the UI only from your own bookmark `http://127.0.0.1:8090/`, and run `docker compose ps` before you type the
master password ([why](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway)).

Nothing on these screens grants an agent anything: agent rights come only from the **Operations** and **Job access**
screens of the **Agent** menu ([setup.md](setup.md#connecting-an-agent)).

## Jobs screen

The **Jobs** screen lists the Jenkins jobs one folder level at a time. Click a folder to open it; the path above the
list leads back. The search field finds jobs and folders by name anywhere in the tree. The strip at the top shows the
vault, the Jenkins connection, the enabled operations, the agent tokens and the journal.

- The **agent badge** shows what an agent may do with the job: `R` read, `T` trigger, `S` stop, `—` nothing. Hover it
  to see the deciding rule. **View as agent** lists only what an agent can see.
- **Open in Jenkins** opens the job in a new tab (set the browser URL under Settings -> Jenkins connection if your browser uses
  another address).
- A job with [parameters the gateway cannot send](#parameters-the-gateway-cannot-send) is marked, and its Run and
  Add to batch buttons are disabled with the reason. A job that is disabled in Jenkins is marked too; it can still be
  added, and its run will be skipped. In search results only the first matching jobs are checked; for the others, open
  the job's folder to run it.

Browsing needs only the signed-in session: it only reads Jenkins. These reads share the concurrency limit with agent
calls and are not journaled.

**Settings -> Job display** chooses which jobs and folders the Jobs screen shows and the folder it opens at (**Set as
home**). **Show all** and **Hide all** apply to the current folder. These settings change only your view, never agent
access, and need no master password. Settings of jobs that no longer exist are listed there with a Forget button.

## Building a batch

Every launch is a **batch**, even a single job. A batch has a number and a page (`/batches/<number>`). Each job entry
in it is a **run** with its own parameter values and, once started, its own build. The same job can appear more than
once. Runs of the same job are sent in batch order, so their build numbers follow that order unless the job allows
concurrent builds; runs of different jobs are sent at the same time, so their queue and build numbers say nothing about
the order.

- **Run** opens the launch form for one job.
- **Add to batch** puts the job into the cart, shown at the bottom right of every screen as **Batch (n)**. There you
  can add the same job again (+1), remove entries, clear the cart, or open the form with **Launch batch (n)**. The cart
  is kept until it is launched, saved as a template or cleared, up to "Runs in one batch" (the **Settings** link in
  the cart opens that field).
- Changing the cart keeps you where you are: the screen, its folder, search and scroll position stay, and the cart
  stays open with the new count. Removing the last entry hides it. Two screens show the cart's jobs themselves and are
  loaded again after a change: the launch form of the cart and the template editor opened from the cart (values typed
  there are lost). The Jobs screen is also loaded again when the cart becomes full or stops being full, because its
  Add to batch buttons depend on that. Without JavaScript every change reloads the same screen, with the cart open.
- A job that is disabled in Jenkins can be added, but its run will be skipped.

### Parameters the gateway cannot send

The gateway sends only string, text, boolean and choice parameters. A job with a parameter of any other type
(password, credentials, file, or a plugin type), or with a parameter named `delay`, `token`, `json`, `Submit` or
`cause` (Jenkins reads these from the request itself), is not launched: a batch sends every parameter explicitly, and
Jenkins would otherwise silently use a default. Choice parameters without choices are not shown.

## Launch form

The form shows every parameter with its Jenkins default.

- A parameter that several runs define identically (same name, type, default and choices) appears once under
  **Shared parameters**, with the runs that use it.
- Every other parameter is in its job's section under **Parameters of each job**. A parameter with the same name but a
  different definition stays in each job's section, marked "differs from other jobs", so one value never goes to jobs
  that read it differently.
- **Per-run values** override a shared value for a single run.
- The form warns about identical runs of one job (Jenkins may merge them into one build), lists the runs that will be
  skipped, and says how many jobs an agent cannot see.
- **Delay between runs** (below the batch name) sends the runs one by one with a pause between them; see
  [Delay between runs](#delay-between-runs).

Each run is sent in one request and **never retried**. If Jenkins does not answer in time after the request was sent,
the run is "unknown": check Jenkins before launching again. Without a delay between runs, a run not yet sent when the
vault is locked or the gateway restarts is never sent later (with a delay, see below). If the parameter definitions changed since the form was opened, nothing is launched and
the form is shown again. UI launches ignore the agent's allowlist, operation switches and hourly limits, but share the
concurrency limit.

### Delay between runs

A batch can be launched with a **delay between runs** (1 to 3600 seconds). Its runs are then sent one at a time, in
the order of the batch (position 1, 2, 3, ..., across all jobs), not in parallel. This spreads the load on Jenkins
and avoids peaks.

On the launch form (every kind: a job, the cart, a template, a rerun with changes, a draft) tick **Delay between runs**
and enter the seconds. Unticked means no delay, whatever the field holds; ticked needs a whole number from 1 to 3600,
otherwise nothing is launched and the form comes back with the error. The form opens:

- ticked, with the **suggested delay**, when it has at least the number of runs set under **Settings -> Batches**
  ("Suggest a delay for batches with at least", default 10 runs; "Suggested delay", default 60 seconds; the "?" next
  to the field links there). With fewer runs it opens unticked, the field showing the suggested delay;
- for a **draft** the agent saved with a delay: ticked with the agent's value ("Delay between runs requested by the
  agent: 60s"), whatever the number of runs. The value on the form wins: change it or untick it before launching;
- a rerun or a template launch never takes the delay of the source batch; only the number of runs counts.

When the form is shown again (wrong password, values or definitions that changed), it keeps what you chose. The
launches that skip the form have the same control, with the same rules: **Launch once** on a draft page opens like the
launch form does for that draft (ticked with the agent's value if it asked for one, otherwise by the number of runs),
and a **rerun without changes** (the short confirmation page) opens by the number of runs of the rerun, never with the
delay of the source batch. The delay you choose there is the one used; unticked means no delay, also when the agent
asked for one. When the page is shown again it keeps your choice; if the launch form opens instead (the jobs changed in
Jenkins), choose the delay there again.

- The first run is sent at once. Each later run is sent one delay after the **last run that was, or may have been,
  sent**, as stored in `batches.db`. A run that sent nothing (skipped, refused, not allowed, or the gateway was busy)
  adds no pause: the next run follows at once. A run whose answer was lost ("unknown") counts as sent.
- **Stop batch** during a pause cancels every run not sent yet at once ("Not sent: the batch was stopped.").
- **Lock** during a pause ends the chain without sending anything; the waiting runs stay waiting. After the **unlock**
  (also after a restart and unlock) the gateway continues the chain from the stored send times. A run that may have
  been sent when the gateway stopped becomes "unknown" and is never sent again. The continued runs are sent **without
  a new confirmation**: the launch was confirmed once, for the whole batch. While a batch with a delay still has runs
  waiting, a line under **Lock** and **Sign out** says how many such batches are sending, that Lock pauses them, and
  that Sign out without locking lets them continue. Lock still acts at once, with no question. After a lock that
  paused such batches, the Unlock page in your browser says how many were paused (only the browser that pressed Lock
  sees this).
- **30-minute limit.** If a run is more than 30 minutes past its due time when the gateway gets to it (the gateway was
  locked, stopped, or the computer slept), that run and all later runs of the batch end as "Not sent: the gateway was
  not available at the scheduled time." For a batch that has sent nothing yet, the due time is its launch time. A run
  exactly 30 minutes late is still sent.
- **System clock.** Setting the computer's clock back does not make the runs wait longer: the next run is due at
  most one delay from when the gateway looks at the batch, and a pause that has started ends after at most that long
  on the computer's monotonic clock. After a restart or an unlock, the pause for the next run can start again (up to
  one delay). Setting the clock forward makes the next run due earlier, and the 30-minute limit applies.
- **Changing the Jenkins connection** (Settings -> Jenkins connection) to another URL or another Jenkins user name
  ends the waiting runs of every batch with a delay at once, launched here or by an agent: they become "Not sent: the
  Jenkins connection was changed." and nothing more of them is sent, to either Jenkins. Runs already sent are still
  followed. This also holds when the gateway was restarted or locked right after the change. A new API token,
  CA certificate or plain-HTTP mark alone is the same Jenkins: the batches go on. Launch the remaining runs again
  (for example with a rerun) if you still want them. The Settings page says this under the user name, with the number
  of batches that are sending.
- **Journal.** The launch is journaled as soon as the first run was handled, with the delay, the first run's outcome
  and the other runs marked as waiting, so a restart cannot lose it. Each later run then gets a `batch.run.send`
  record: sent and queued, or the reason it was not sent (refused, limit reached, overdue, connection changed, ...).
  Runs ended together for one reason share one record. A continuation after an unlock or restart is a `batch.resume`
  record with the number of waiting runs. See [Journal](#journal).
- The gateway must stay **unlocked and running** for the whole batch; the [batch page](#batch-page-tracking-and-stages)
  shows when the next runs are due.
- For a batch created by an agent, every send is checked again against the current policy: the agent's token must
  still be valid, the operation enabled, the job allowed for read and trigger, and the stored values must meet the
  current rule's constraints. A run that fails a check is not sent (with the reason); the later runs still go.
- **Hourly limit.** An agent batch with a delay takes one entry of the agent's hourly trigger limit at each send, not
  all at creation; a run sent when the limit is used up is not sent. The counters are in memory: after a restart they
  start at zero, as for every other call.
- If the stored schedule of a batch (its delay or a send time) was changed outside the gateway, the batch is damaged
  and none of its waiting runs is sent. Putting back older rows of `batches.db` is **not** detected and can make a
  batch with a delay send a run again ([security guide](security.md#known-limits-and-accepted-risks)).

### Confirmation: master password or launch window

A launch needs the master password. Without it, nothing is sent to Jenkins, and a short form keeps your values.

After a correct password, the **launch confirmation window** lets the same session launch again without the password
for a few minutes (Settings, "Launch confirmation window"; 0 turns it off). The top bar then shows "Launches confirmed
· N min left · End now". The window covers launches, reruns, launching a draft and Stop batch, never a policy change.
It ends on its timer, with End now, on sign-out, on Lock, when the session expires and on restart.

While it is open, anyone who can use your browser session can launch any job the gateway's Jenkins user may run. Set
it to 0 if that is not acceptable, and press End now when you step away
([guarantees](security.md#launch-confirmation-and-stop)).

## Batch page: tracking and stages

The batch page shows the batch's status, creator, times and duration, its delay between runs if it has one ("delay
between runs 60s"), and whether an agent can see it ("Visible to agent", or "Hidden from agent" with the jobs it cannot
read).

The **stage grid** has one row per run and one column per stage name. Each cell shows the stage's status and duration
and links to its log. Stages need the Pipeline Stage View plugin in Jenkins.

- A running stage is marked "⚠ slower than usual" when it runs much longer than the same stage did in the job's
  recent builds. A running freestyle build shows a progress bar against Jenkins' estimate instead.
- A finished run without stages says why: "No stages (freestyle job)", or "No stages reported by Jenkins" when the
  job is not a freestyle job (or its kind is unknown) and Jenkins reported no stages for its build.
- A queued run shows why Jenkins is waiting; a skipped or failed run shows the reason.
- In a batch with a delay, a run not sent yet shows "Waiting to be sent, in ~N min", and a line above the grid says
  "Runs are sent one by one; next send in ~N min." Times are estimates from the stored send times, in whole minutes
  (rounded to the nearest minute, "less than a minute" below one); a run that sends nothing brings the later ones
  forward. Once the next run is past its due time the run shows only "Waiting to be sent"; more than 30 minutes late,
  "Will not be sent: more than 30 minutes late" (it ends as not sent when the gateway gets to it).
- Runs that Jenkins merged into one build are shown as "merged by Jenkins with run 1".
- Job names are plain text. The build number (#41 ↗) and **Console ↗** open the build in Jenkins, so a run without a
  build has no link to Jenkins. A deleted build is marked "Build no longer in Jenkins".
- **Details** in a run's row opens a row underneath with its parameter values, the test summary, the reason or error,
  the queue item and the run's own Rerun button. The open rows stay open while the page refreshes (until it reloads).
  Without JavaScript all detail rows are shown.

**Stage log** pages show the end of one stage's log, read from Jenkins when you open them. Of a step that is still
running, the last few bytes appear only on a later visit ([why](security.md#known-limits-and-accepted-risks)).

**Tracking.** The gateway follows unfinished batches by itself, whether or not the page is open, at the **Poll
interval** (Settings, **Batches**). An open page refreshes from the gateway's own storage, never from Jenkins, and reloads once
when the batch starts, is stopped or finishes. Tracking pauses while the vault is locked and continues after the
unlock. A run that cannot be found again becomes "unknown". Tracking never starts a build again.

**Status.** A batch is RUNNING while any run waits, is queued or runs; then SUCCESS (every run succeeded), FAILED (none
succeeded) or PARTIAL. A stopped batch is ABORTED. An UNKNOWN run is one the gateway lost track of; it counts as not
successful.

## Stopping a batch

**Stop batch** needs the master password or an open launch window. It makes sure no run of the batch runs any more:
runs not sent yet are cancelled, queued runs are removed from the Jenkins queue, running builds are asked to stop, and
finished runs are left alone. All queued runs are cancelled before any build is stopped.

A run that leaves the queue during the stop is stopped as a build as soon as Jenkins reports it, if necessary by the
next tracking pass. A very short build (well under a second) that starts in the first moments of the stop may still
finish normally. Single runs cannot be stopped. The batch becomes ABORTED at once, and the page says what was done.

## Rerun

**Rerun ▾** on a launched batch offers all runs, only the failed ones, or **with changes**; each run also has its own
Rerun link. A rerun always creates a new batch ("Rerun of #41"); the original is never changed. A running batch keeps
running when you rerun it. Drafts and [damaged batches](#damaged-batches-and-templates) cannot be rerun.

Before anything is sent, the stored values are compared with each job's current definition in Jenkins (**drift**):

- If nothing changed, a short page lists the runs; confirm with the master password or the launch window. If
  something changes before you confirm, the launch form opens instead.
- If something changed, or you chose "with changes", the launch form opens with the stored values and marks each
  change: a new parameter gets its default, a removed one is struck through and not sent, a changed default keeps the
  stored value (**Use new default** takes the new one), a vanished choice must be picked again, a changed type keeps
  the value if the new type accepts it, and a job that is disabled, missing or now unsupported is skipped. With "with changes" you can also remove runs.

## Templates

A **template** is a saved list of jobs to launch again, for example a nightly set. It stores a name, an optional
description and the jobs in order, never parameter values.

The **Templates** screen lists every template with its jobs, its last launch, and whether an agent can see and launch
it (with **Grant access…** where it cannot). **Check the jobs in Jenkins** lists the jobs that would be skipped.

- **Save as template**, in the cart or on a batch page, opens the editor with those jobs. Move, remove or add jobs,
  then press **Save template**. Saving needs only the signed-in session. A template saved from the cart empties the
  cart, as a launch does; if the cart was changed meanwhile (for example in another tab), it is kept. A template saved
  from a batch or a clone leaves the cart alone.
- **Clone** is the only way to change a template: it opens the editor with a copy, and saving creates a new template.
- **Launch** opens the [launch form](#launch-form) with the template's jobs and the Jenkins defaults. **Fill from last
  launch (#n)** takes the values of the template's last batch and marks changes as a rerun does.
- **Delete** removes a template; batches launched from it show its name with "(deleted)".

## Downloading logs and artifacts

**Download…** on a launched batch (also while it runs) opens a table with one row per file and one column per run. The
first row is the console log; the others are the artifact paths that Jenkins lists. Tick the cells you want (by
default every console log; a running build gives its log so far, without its last few bytes) and press **Download zip**. With JavaScript, row and column boxes, **Logs only**, **All
artifacts**, **Everything**, **Clear** and a filter help with the selection.

The archive is streamed from Jenkins; the gateway stores nothing:

```text
batch-42_Nightly_2030-01-01T23-54-00/
  team__app/#41/console.log
  team__app/#41/artifacts/out/app.jar
  manifest.txt
```

`manifest.txt` lists every file with its size and every skipped file with the reason (for example "artifact size
limit", "archive size limit" or "secret detected"). A log that contains the Jenkins token or an agent token is left
out; artifacts are not scanned. If a size limit is exceeded by a file of unknown size, or the download time runs out,
the download is aborted and has no manifest. The limits are in [reference.md](reference.md#protective-limits).
Downloading needs only the signed-in session.

## Batches screen

The **Batches** screen lists every batch, drafts first, with its status, source (the UI or the agent token), times and
a run summary such as "3 ✓ · 1 ✗ · 1 skipped" (for a draft: "2 not launched"). A draft is marked **for review** when
the agent sent it for review on purpose, or "agent lacked rights" when it was saved because the agent could not launch
it ([drafts](#batches-and-drafts-created-by-an-agent)). Filter by status, source or a text in the batch or job name.
Batches are kept until you delete them.

**Delete** (on the batch page) removes the batch and its stored values from the gateway, never builds in Jenkins. It is
refused while the batch is running.

## Batches and drafts created by an agent

This matters only if you enabled the agent's batch operations. `batches.params`, `batches.list`, `batches.get`,
`batches.download` and `templates.list` only read. `batches.draft` sends nothing to Jenkins either, so it is a read
operation too, but it stores drafts in the gateway for you (see below); you enable it in the Read section.
`batches.create`, `batches.rerun` and `batches.stop` are mutating operations: enabling read operations leaves them
off, and you enable them yourself in the Mutating section. The agent's rights follow the
Job access rules, job by job:

- It sees a batch or template only if it may read **every** job in it; other batches are answered as if they did not
  exist.
- To start or rerun a batch it needs read and trigger on every job. Otherwise nothing is sent and the batch is saved
  as a **draft** for you (source "Agent: <token name>"), up to "Unlaunched agent drafts per token".
- With `batches.draft` it sends you a batch for review on purpose: it needs read on every job (not trigger), every value
  is checked against the job definitions (and the allowed values of a rule that also grants trigger), nothing is sent
  to Jenkins and no hourly trigger entry is used. The draft counts against the same "Unlaunched agent drafts per
  token". Enable `batches.draft` and leave `batches.create` disabled for a **drafts only** mode: the agent prepares
  batches, and only you start them.
- To stop a batch it needs the stop right on every job.
- The batch must fit in the hourly trigger limit (one entry per run), shared with `builds.trigger`.

Every value is checked as for `builds.trigger` before anything is sent. Agent batches are tracked, stopped and
downloaded like yours.

**Delay.** The agent may give a batch or rerun a [delay between runs](#delay-between-runs) (`delaySeconds`, 1 to 3600
seconds); without one, the batch is sent as before. A delayed agent batch behaves like yours: the first run is sent at
once, the agent's call returns without waiting for the others, every later send is checked again against the current
policy and takes its own hourly entry, and the 30-minute limit applies. `batches.get` shows the agent which runs are
still waiting and when they are expected. A draft keeps the delay the agent asked for; when you launch the draft, the
delay you choose (on the draft page for Launch once, or on the launch form) is the one used. The agent is told to set
a delay when a batch has at least as many runs as "Suggest a delay for batches with at least", using "Suggested
delay" (Settings, Batches tab; 10 runs and 60 seconds unless you changed them), unless you asked it otherwise. It reads both values with `me.get`; if `me.get` is disabled,
it has to ask you. They are a recommendation only: the gateway does not enforce a delay.

**Drafts.** A draft's page says why it exists: "Sent for review by agent <token name>" for a draft from
`batches.draft`, or that the agent saved it without launching it, with the jobs it has no trigger right on. It lists
every run with the values the agent chose; a character that cannot be seen or that reorders the text (a zero-width
space, a direction override, a control character) is written out as `<U+200B>`, so what you read is what is sent.
**Launch once** (master password or launch window) checks the values against
the current job definitions and launches the draft as it is, with the delay between runs chosen on the page; if a value
no longer fits, the launch form opens with the problems. **Change values** opens the form directly. Launching a draft
gives the agent no rights, and it runs with your authority: the agent's trigger right and the allowed parameter values
of a rule do not limit it, so check the jobs and values before you launch
([accepted risk](security.md#known-limits-and-accepted-risks)). The agent cannot launch, rerun, stop or download a draft.

**Grant access** (on a draft, a template, or next to "Hidden from agent") shows the rules that would give the agent the
missing rights: one exact rule per job, or one `folder/**` rule with the number of other items it would also cover. New
rules copy the allowed parameter values and note of the rule that currently decides; an existing rule only gets the
missing right. When the agent needs to start builds (a draft or a template), the rules also get the stop right, so
that the agent can stop what it starts; the page says so, and the stop right covers any running build of those jobs,
including builds the agent did not start ([accepted risk](security.md#known-limits-and-accepted-risks)). A job the
agent can already start but not stop is not offered; tick "Stop builds" in its rule on the Job access page if you
want that. What is shown is exactly what is stored. It is a policy change: it always asks for the master password, never the launch
window.

## Damaged batches and templates

If `batches.db` was changed outside the gateway or is damaged, its integrity checks fail
([batch storage](security.md#batch-storage)):

- **Batch:** the page says so and marks the damaged runs; the job names shown for them may be wrong. The batch cannot
  be rerun, saved as a template, downloaded or used for Grant access, and an agent does not see it. No request is sent
  to Jenkins for a damaged run; it shows as "unknown", since the gateway cannot tell whether Jenkins has a build of it.
  A damaged draft cannot be launched. **Delete** still works as usual, and always when the batch's own record is
  damaged.
- **Template:** listed with a red **damaged** badge and only **Delete**. Delete it and save it again.

If the whole file fails its checks at start, every batch feature is off; restore `batches.db` from a backup
([backup and restore](administration.md#backup-and-restore)).

## Journal

The **Journal** screen shows agent calls and UI actions, newest first, with filters by operation, job, status, source
and batch number. A record's details include the decrypted launch parameters. Log and artifact contents and tokens are
never stored.

Besides every agent call (refusals included) and every admin action (`admin.*`), the journal holds one record per
decision about batches, never one per page view or poll:

| Event | When | Important |
| --- | --- | --- |
| `batch.launch` | Launch from the UI (an agent launch is its `batches.create` record); with a delay between runs, written once the first run was handled | yes |
| `batch.run.send` | A later run of a batch with a delay was sent, or not sent with the reason (one record for runs ended together) | yes |
| `batch.resume` | A batch with a delay is continued after an unlock or restart | yes |
| `batch.draft` | A draft was saved for an agent: it lacked rights (inside the `batches.create` or `batches.rerun` record) or sent it for review (inside the `batches.draft` record, marked `forReview`) | yes |
| `batch.rerun` | Rerun from the UI, with the source batch and the changes found | yes |
| `batch.stop` | Stop batch | yes |
| `batch.finished` | A batch reached its final status (source `gateway`) | no |
| `batch.download` | A batch archive was downloaded | no |
| `batch.delete` | A batch was deleted | yes |
| `template.create`, `template.delete` | A template was saved, cloned or deleted | no |
| `settings.display` | Job display settings were saved | no |
| `journal.export` | The journal was exported | no |
| `admin.launch-window` | The launch confirmation window opened or ended | yes |

The records of a batch with a delay name whoever created it as their source: `ui`, or the agent token
(`agent:<name>`) while that token is still valid, otherwise `gateway`. They are written by the gateway, not in answer
to a request, so they have no request id; their details say `"continued": true`, and `"resumed": true` after an
unlock or restart. The Journal screen shows a short label under the batch events, and the batch column links to the
batch.

Important records are the last to go when the journal reaches its
[size limit](administration.md#journal-retention-and-size). Under a flood, some records are summarized or dropped, and
the screen shows a warning with the counts ([journal under load](security.md#journal-under-load)).

**Export** (CSV or JSON Lines) downloads the records that match the current filters, oldest first, including the
decrypted details. The file contains trigger parameter values: store it like the journal itself. CSV cells that a
spreadsheet would read as a formula start with `'`. Agents have no access to the export.
