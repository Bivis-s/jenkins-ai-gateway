# Administration

Unlock and lock, settings, backup, upgrades and troubleshooting. First-time setup: [setup.md](setup.md). Launching
jobs: [user-guide.md](user-guide.md). Run the `docker` commands on this page yourself, never from the agent.

## After every restart: unlock

The vault is locked after every start of the process (container restart, Docker Desktop restart, reboot). Until you
unlock it, agent calls return `423 VAULT_LOCKED`, the UI shows only the Unlock page, and batch tracking pauses.

1. Keep agent sessions stopped.
2. Run `docker compose ps` and check that `jenkins-gateway` is running with `127.0.0.1:8090->8080/tcp`.
3. Open your bookmark `http://127.0.0.1:8090/` (never a link) and enter the master password.
4. Start agent sessions again.

Why: [the open risk](security.md#open-risk-the-unlock-page-cannot-prove-it-is-the-gateway). The same steps apply after
backups and upgrades. If an agent is connected, it must not be able to listen on port 8090: with the gateway stopped,
the sandbox must refuse `nc -l 8090` and `python3 -m http.server 8090`. After every change of the agent's settings,
repeat the [isolation check](agent-isolation.md#isolation-check).

`GET /health` (no token) shows `{"status":"UP","vault":"uninitialized|locked|unlocked"}`; a `BLOCKED` vault is shown
as `locked`.

## Manual lock

The Lock button is on every screen while you are signed in. It rejects new agent calls, cancels running ones, ends
admin sessions and wipes keys from memory. It needs no password, so it works even while the
[attempt limits](security.md#limits-on-attempts) are exhausted. It also pauses batches with a
[delay between runs](user-guide.md#delay-between-runs) until the next unlock; a line under the button says when any
are still sending. If you cannot sign in, stop the container (`docker compose stop`): the vault is locked on every
start.

## Settings

| Tab | What | Needs |
| --- | --- | --- |
| Jenkins connection | Jenkins URL, user, API token, CA certificates, browser URL, "Test connection" ([setup](setup.md#4-connect-jenkins-settings--jenkins-connection)) | master password (the test: signed-in session) |
| Limits and password | [Protective limits](reference.md#protective-limits), the launch confirmation window, the master password | master password |
| Batches | Poll interval of batch tracking; the suggested delay between runs ("Suggest a delay for batches with at least", "Suggested delay": defaults of the launch form and a recommendation to the agent, not enforced; journaled as `admin.settings.batches`) | signed-in session |
| Journal | Retention and size limit (below) | master password |
| Job display | What the Jobs screen shows ([user guide](user-guide.md#jobs-screen)) | signed-in session |

A form that changes policy asks for the master password in a dialog (without JavaScript, in the form). Forms carry the
vault revision: an out-of-date form is rejected (HTTP 409) and must be reloaded.

### Journal retention and size

Settings → Journal sets how long records are kept and how large the journal may grow (values:
[reference](reference.md#administrator-settings)).

- A shorter retention or a smaller limit deletes records at once, and that cannot be undone. Export the journal first
  if you need them ([journal](user-guide.md#journal)).
- Records are checked at start, hourly, after every save and after every unlock. Until the unlock after a restart,
  nothing is deleted by age and the largest limit (10 GiB) applies.
- From 80 % of the limit, the Journal screens show a warning. At the limit, old reads and refusals go first; build
  triggers and stops, batch launches, reruns, stops and deletions, the sends and continuations of batches with a delay
  (`batch.run.send`, `batch.resume`), and admin records go only when nothing else is left.
- Size the data volume for the limit you choose: a backup copies the journal too.

## Backup and restore

- Back up the **whole volume while the gateway is stopped**: `vault.bin`, `journal.db` and `batches.db` belong
  together. A `batches.db` restored without its vault keeps its batch list, but its run values cannot be decrypted and
  its templates are damaged. A missing `batches.db` is created empty, with batch numbers from 1.
- Keep the backup and the master password in separate places that the agent cannot read, outside the checkout. The
  commands use `~/gateway-backups`; add it to `sandbox.filesystem.denyRead`. The vault in the backup is encrypted.
- **Stop agent sessions before the backup** and start them only after you unlocked the gateway with the steps
  [above](#after-every-restart-unlock): while the gateway is stopped, port 8090 is free.

```bash
docker compose stop
umask 077 && mkdir -p "$HOME/gateway-backups"
docker run --rm --user 0 --entrypoint sh \
  -v jenkins-gateway-data:/data:ro -v "$HOME/gateway-backups:/backup" \
  jenkins-ai-gateway:local -c 'umask 077 && tar czf /backup/jenkins-gateway-data.tgz -C /data .'
docker compose start
```

`umask 077` keeps the directory and the archive readable by you only.

**Old backups open with the password that was valid when they were taken,** and contain the Jenkins token. Changing
the master password re-encrypts the vault with a new data key, but not old copies. The journal key is kept, so older
journal details stay readable. After a suspected compromise of the password or a backup: **rotate the Jenkins API
token in Jenkins**, enter it under Settings → Jenkins connection, change the master password and delete old backups.

Restore (replaces the current data):

```bash
docker compose down
docker volume rm jenkins-gateway-data
docker volume create jenkins-gateway-data
docker run --rm --user 0 --entrypoint tar \
  -v jenkins-gateway-data:/data -v "$HOME/gateway-backups:/backup:ro" \
  jenkins-ai-gateway:local xzpf /backup/jenkins-gateway-data.tgz -C /data
docker compose up -d
```

`tar` as root keeps the owner (UID 10001) and the `0600`/`0700` modes. Then unlock with the master password that was
valid when the backup was taken. In Git Bash on Windows, put `MSYS_NO_PATHCONV=1` before the commands.

### Data directory contents

| File | Content |
| --- | --- |
| `vault.bin` | Encrypted vault (format version 1, payload schema 2): Jenkins connection, operation switches, allowlist, limits, settings, agent token digests, journal key, batch key |
| `vault.initialized` | Marker that a vault was created; without `vault.bin` next to it the gateway refuses to work |
| `setup-code` | One-time setup code, until setup completes |
| `.lock` | Exclusive lock (one process per volume) |
| `journal.db` (+ `-wal`, `-shm`) | SQLite journal (schema 3): records, with launch parameters encrypted, and the counts of dropped records |
| `batches.db` (+ `-wal`, `-shm`) | SQLite batch storage (version 4; version 3 is upgraded at start, see [upgrades](#upgrades)): batches and runs (sealed, values encrypted), templates, the cart, job display and batch settings. A damaged file is left as it is and batch features are off; restore it from a backup |
| `journal.db.corrupt-<timestamp>` | A journal that failed validation, moved aside (at most 3 kept) |
| `*.tmp` | Temporary files of atomic writes |

The files are owner-only (`0600`; owner-only ACL on Windows, best effort). The directory is `0700` in the image and
when the gateway creates it (an existing directory keeps its permissions).

## Upgrades

**Take a backup first** ([above](#backup-and-restore)) and keep agent sessions stopped until the upgraded gateway is
[unlocked](#after-every-restart-unlock).

```bash
git pull
docker compose build
docker compose up -d
```

The volume is kept. New operations stay disabled after an upgrade; enable them on Agent → Operations with their own
switch or the bulk form of their section. The Read section includes `batches.draft` (it stores drafts but sends
nothing to Jenkins). If a release changes a file format, its release notes say so; going back then means restoring the backup
taken before the upgrade.

**`batches.db` version 4** (delay between runs). A gateway with this version upgrades a `batches.db` of version 3 (the
1.0.0 format) when it starts, before the unlock: it checks the file exactly as before, then adds two empty columns
(the delay of a batch, the send time of a run) in one transaction and changes nothing else; batches and runs stored
before keep passing their integrity checks. A file that fails the checks is not upgraded and stays as it is. An older
gateway refuses an upgraded file ("written by a newer version of the gateway"); to go back, restore the backup taken
before the upgrade.

**Jenkins connection of delayed batches** (no new `batches.db` version). Each batch launched with a delay is bound to
the Jenkins URL and user name it was launched with, by a sealed entry in the existing `ui_setting` table
(`batch_jenkins:<number>`); the schema and the version stay the same. A batch with a delay that was launched by an
earlier build of version 4 has no such entry: if it still has waiting runs when the new gateway continues it, they end
as "Not sent: the Jenkins connection of this batch cannot be verified." (rerun them if needed). Stop such batches, or
let them finish, before the upgrade if that is not wanted. Deleting or editing the entry never lets a run be sent: the
waiting runs of that batch then end the same way.

**Version 1.0.0 is the first release format.** Data of a pre-release build is not read: the vault is `BLOCKED`
("format this gateway does not read"), the journal is unavailable, and batch features are off. The files are left
unchanged. Set up again with a new, empty data volume (or move the old files out of the data directory).

## Troubleshooting

**Every agent call returns `423 VAULT_LOCKED`.** The process was restarted or someone pressed Lock: unlock in the UI.
The same code is returned before setup and for a `BLOCKED` vault; open the UI from your bookmark to see which.

**The agent on macOS cannot connect.** The Claude Code sandbox blocks direct connections to localhost. Do the
[connection check](agent-isolation.md#connection-check-macos). Do not "fix" it with `allowLocalBinding: true`,
`localhost` or `excludedCommands`.

**`502 UPSTREAM_AUTH`.** Jenkins rejected the stored user or token. Enter a new token under Settings → Jenkins connection and use
"Test connection".

**TLS errors.** The Jenkins certificate is not trusted by the JDK: paste the root (and, if needed, intermediate) CA in
PEM under Settings → Jenkins connection. The host name must match the certificate; verification cannot be turned off. A Jenkins that
redirects to another host, scheme or port is refused with `UPSTREAM_ERROR`: use the URL Jenkins actually serves.

**`400` "the Host header is not allowed".** The `Host` header must be one of `GATEWAY_ALLOWED_HOSTS` (default
`127.0.0.1:8090`, port included). This blocks DNS rebinding. If you publish the gateway on another port, add that
`host:port` (in `compose.yaml`, in the `environment` block). Do not add other host names, including `localhost`
([why](agent-isolation.md#connection-check-macos)).

**"The vault is blocked" (`BLOCKED`), or "refuses to work" in the log.** The vault file failed its integrity check,
has an unknown format or KDF parameters out of bounds, cannot be read, or is missing while `vault.initialized` exists.
The gateway never repairs or re-creates it, since that could replace your policy with a permissive one: restore the
volume from a backup, or start over with an empty volume.

**The journal is shown as unavailable.** The file is newer than this gateway (after a downgrade) or cannot be opened.
Agent calls and the UI keep working. A corrupted journal is moved aside as `journal.db.corrupt-<timestamp>` and a new
one is started.

**Startup fails with "data directory ... is locked".** Another gateway process uses the same volume.

**A `grep` in `logs.get` misses early lines of a huge log.** `tail` and `grep` read only the last scan window (default
20 MiB); the response then has `X-Gateway-Log-Scan-Start` and `X-Gateway-Truncated: true`, and grep line numbers count
from the window's start. Raise the scan limit in Settings, or read with `start`/`maxBytes`.
