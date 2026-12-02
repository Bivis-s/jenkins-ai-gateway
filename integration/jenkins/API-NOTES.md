# Jenkins REST API: observed behaviour (test Jenkins 2.580.2)

Recorded with curl against instances started from `jgw-test-jenkins:snapshot` (see README.md).
Jenkins 2.580.2 LTS, Jetty 12.1.14, pipeline-stage-view / pipeline-rest-api 2.41,
junit 1458.1460.vd53b_087eeb_2c. Responses are trimmed (`...`); headers such as `Date`,
`Server`, `Content-Security-Policy-Report-Only`, `X-Instance-Identity` are omitted unless relevant.

`$A` = `gateway-test:11aabbccddeeff00112233445566778899`, `$B` = `http://127.0.0.1:18090`.
Use `curl -g` (or percent-encode `[ ] { }`) for `tree=` queries, otherwise curl globbing eats them.

## Summary: things the gateway must not get wrong

1. **API-token auth needs no crumb** for POST (`buildWithParameters`, `stop`, `queue/cancelItem`
   all succeed without one). Password auth without crumb gets
   `403 No valid crumb was included in the request`.
2. **`logText/progressiveText` is NOT the raw file**: it converts every `\n` to `\r\n` and keeps
   the hidden console notes `ESC[8mha:////<base64>ESC[0m` (e.g. inside `Started by user ...`).
   `X-Text-Size` is the offset in the raw file, so `Content-Length` > `X-Text-Size - start`.
   Always use `X-Text-Size` as the next `start`, never the bytes you received. Strip
   `\x1b\[8mha:.*?\x1b\[0m` notes, then other ANSI sequences, and normalise CRLF.
   `consoleText` strips the notes and keeps `\n`, but has no offset support.
3. **`X-More-Data: true` is present only while the build is running**; for a finished build the
   header is absent (not `false`).
4. **Queue `Location` is absolute and built from the request `Host` header** (no root URL is
   configured): `Host: evil.example:1` gives `Location: http://evil.example:1/queue/item/21/`.
   Parse only the numeric id from the path; never follow it.
5. **Top-level item names are case-insensitive**, items inside folders are case-sensitive:
   `/job/SECRET/job/forbidden-job/api/json` returns 200 with `fullName":"secret/forbidden-job"`,
   `/job/demo/job/Pipeline-Stages/` returns 404. Allowlist checks must use the `fullName` Jenkins
   returns (or normalise case for the first segment), not the requested path.
6. **`url` fields echo the request path**, not a canonical URL: requesting `/job/DEMO/job/pipeline-stages/`
   yields `"url":"http://127.0.0.1:18090/job/DEMO/job/pipeline-stages/"`. Use `fullName`.
7. **Empty path segments are tolerated**: `/job/demo//job/pipeline-stages/api/json` -> 200.
8. **Encoded slash in names**: multibranch branch `feature/login` is the job named `feature%2Flogin`
   (`fullName: platform/payments/feature%2Flogin`, `displayName: feature/login`); its canonical URL
   segment is `feature%252Flogin`. A single-encoded `/job/feature%2Flogin/` ALSO resolves (200),
   while `/job/feature/login/` is 404. Build URL segments by percent-encoding each name segment
   (so `%` -> `%25`).
9. **Redirects** are 302 with a *relative* `Location` (path only) when a trailing slash is missing:
   `/job/demo/job/pipeline-stages` -> `Location: /job/demo/job/pipeline-stages/`. API paths with an
   explicit suffix (`.../api/json`, `.../lastBuild/api/json`) do not redirect. `POST .../stop`
   answers 302 to the build page.
10. **Password/credentials parameter values are never exposed** in JSON (`PasswordParameterValue`
    has only `name`), but queue items expose a `params` string with `SECRET_PW=****`.
11. **Invalid choice value -> HTTP 500** ("Oops!" HTML page), not 400. Unknown parameters are
    silently ignored, invalid booleans (`FLAG=maybe`) silently become `false`. The gateway must
    validate itself.
12. **Stage View marks stages skipped after a failure as `FAILED`** (with the same `error`), see
    `Package` below. A stage node's own `wfapi/log` is empty; logs live on its `stageFlowNodes`.
13. **`progressiveText?start=` beyond the end returns the whole log from offset 0**, not an empty
    body. Get the size with `HEAD .../logText/progressiveText` (returns `X-Text-Size`, no body).
14. **`POST /queue/cancelItem` for an item that already left the queue answers 500** (HTML "Oops!"),
    not 404: both for a cancelled item and for one whose build started, as long as Jenkins still
    remembers the `LeftItem`. Only an unknown id gives 404. Read the item first and cancel only a
    waiting one (see [Batch measurements](#batch-measurements-queue-builds-stages-logs-artifacts)).
15. **Identical waiting triggers are merged**: a second trigger with the same parameters while the
    first item still waits (quiet period or blocked behind a running build) returns **303** with the
    SAME queue `Location`; the build then has two causes. Different parameters give a new item.
16. **`wfapi/runs` lists at most the 10 newest runs**, running and aborted ones included.
17. **An item that has just left the queue may have no build yet**: for a few milliseconds after an
    executor takes it, the item is a `LeftItem` with `cancelled: false`, `executable: null` and
    `why: null`. It is neither waiting nor started; a `queue/cancelItem` in that window answers 500.
    Tell it from a waiting item by `_class` and read it again (see
    [Queue item between leaving the queue and the build](#queue-item-between-leaving-the-queue-and-the-build)).

## Authentication

```text
GET /whoAmI/api/json  (-u $A)
{"_class":"hudson.security.WhoAmI","anonymous":false,"authenticated":true,"authorities":["authenticated"],"name":"gateway-test"}

GET /api/json with a wrong token        -> 401, WWW-Authenticate: Basic realm="Jenkins", charset="UTF-8"
GET /api/json anonymous                  -> 403, X-You-Are-Authenticated-As: anonymous,
                                            X-Required-Permission: hudson.model.Hudson.Read
GET /api/json as readonly (token)        -> 200
POST buildWithParameters as readonly     -> 403
GET /crumbIssuer/api/json
{"_class":"hudson.security.csrf.DefaultCrumbIssuer","crumb":"f21e0a...4108","crumbRequestField":"Jenkins-Crumb"}
```

Every response carries `X-Jenkins: 2.580.2`, `X-Jenkins-Session`, and HTML pages carry
`X-Instance-Identity`; do not forward them.

## Job JSON (`tree`)

```text
GET /job/demo/job/pipeline-stages/api/json?tree=name,fullName,url,buildable,color,inQueue,nextBuildNumber,lastBuild[number,url],lastCompletedBuild[number],lastSuccessfulBuild[number],lastFailedBuild[number],builds[number,result,building,timestamp,duration]{0,5},property[parameterDefinitions[name,type,defaultParameterValue[value],choices]]
{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","fullName":"demo/pipeline-stages","name":"pipeline-stages",
 "url":"http://127.0.0.1:18090/job/demo/job/pipeline-stages/","buildable":true,
 "builds":[{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowRun","building":false,"duration":1772,"number":2,"result":"FAILURE","timestamp":1794869484277},
           {"_class":"...WorkflowRun","building":false,"duration":3354,"number":1,"result":"SUCCESS","timestamp":1794869480875}],
 "color":"red","lastBuild":{"_class":"...WorkflowRun","number":2,"url":"http://127.0.0.1:18090/job/demo/job/pipeline-stages/2/"},
 "lastCompletedBuild":{"number":2},"lastFailedBuild":{"number":2},"lastSuccessfulBuild":{"number":1},"nextBuildNumber":3,
 "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
   {"_class":"hudson.model.BooleanParameterDefinition","defaultParameterValue":{"_class":"hudson.model.BooleanParameterValue","value":false},"name":"FAIL","type":"BooleanParameterDefinition"},
   {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"_class":"hudson.model.StringParameterValue","value":"0"},"name":"SLEEP_SECONDS","type":"StringParameterDefinition"}]}],
 "inQueue":false}
```

- `property` is an array of all job properties; only the element with `_class`
  `hudson.model.ParametersDefinitionProperty` has `parameterDefinitions` (others appear as `{}`
  or with only `_class`).
- `lastX` permalinks that do not exist are `null` in the job JSON; requesting
  `/job/demo/job/unsupported-params/lastBuild/api/json` (never built) -> 404.
- Disabled job: `{"name":"disabled-job","buildable":false,"color":"disabled","disabled":true}`.
- Folder listing: `GET /job/demo/api/json?tree=jobs[name,_class,color,buildable]` ->
  `{"_class":"com.cloudbees.hudson.plugins.folder.Folder","jobs":[{"_class":"hudson.model.FreeStyleProject","name":"big-log","buildable":true,"color":"blue"},{"_class":"hudson.model.FreeStyleProject","name":"disabled-job","buildable":false,"color":"disabled"},...,{"_class":"hudson.model.FreeStyleProject","name":"unsupported-params","buildable":true,"color":"notbuilt"}]}`.
  Folders have no `buildable`/`color`.
- A multibranch project reports `"buildable":true` (`_class` `org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject`);
  "building" it means re-indexing. Its children are in `jobs`:
  `{"jobs":[{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"feature%2Flogin","url":"http://127.0.0.1:18090/job/platform/job/payments/job/feature%252Flogin/","lastBuild":{"number":1,"result":"SUCCESS"}},{"name":"main",...}]}`.
- The `buildable` flag is not permission-aware: the `readonly` user sees `buildable:true` but gets
  403 on trigger.

## Parameter definitions (`_class` / `type`)

`GET /job/demo/job/freestyle-params/api/json?tree=property[parameterDefinitions[name,type,defaultParameterValue[value],choices]]`

| name | `_class` | `type` | `defaultParameterValue` |
| --- | --- | --- | --- |
| GREETING | `hudson.model.StringParameterDefinition` | `StringParameterDefinition` | `{"_class":"hudson.model.StringParameterValue","value":"hello"}` |
| NOTES | `hudson.model.TextParameterDefinition` | `TextParameterDefinition` | `{"_class":"hudson.model.TextParameterValue","value":"line one\u000aline two"}` |
| FLAG | `hudson.model.BooleanParameterDefinition` | `BooleanParameterDefinition` | `{"_class":"hudson.model.BooleanParameterValue","value":false}` (JSON boolean) |
| TARGET | `hudson.model.ChoiceParameterDefinition` | `ChoiceParameterDefinition` | `{"_class":"hudson.model.StringParameterValue","value":"dev"}`, plus `"choices":["dev","staging","prod"]` |
| SECRET_PW | `hudson.model.PasswordParameterDefinition` | `PasswordParameterDefinition` | `{"_class":"hudson.model.PasswordParameterValue"}` (no value) |

`GET /job/demo/job/unsupported-params/api/json?tree=...same...`

| name | `_class` | `type` | `defaultParameterValue` |
| --- | --- | --- | --- |
| DEPLOY_CREDENTIALS | `com.cloudbees.plugins.credentials.CredentialsParameterDefinition` | `CredentialsParameterDefinition` | `{"_class":"com.cloudbees.plugins.credentials.CredentialsParameterValue"}` (no value) |
| UPLOAD | `hudson.model.FileParameterDefinition` | `FileParameterDefinition` | `null` |

`choices` is present only on choice parameters (absent, not null, elsewhere).

## Triggering: `buildWithParameters`

```text
POST /job/demo/job/freestyle-params/buildWithParameters   (-u $A, NO crumb, form-urlencoded body)
  GREETING=hi there&TARGET=prod&FLAG=true&SECRET_PW=supersecret&NOTES=a%0Ab
HTTP/1.1 201 Created
Location: http://127.0.0.1:18090/queue/item/15/
Content-Length: 0
```

- Parameters work both as query string and as `application/x-www-form-urlencoded` body. A POST
  with `Content-Type: application/json` and params in the query also returns 201.
- Missing parameters take their defaults. Unknown parameters (`BOGUS=1`) are ignored (201).
  `FLAG=maybe` -> build runs with `FLAG=false`. `TARGET=nope` (not a choice) -> **500** HTML
  "Oops! A problem occurred while processing the request".
- Default quiet period applies (`"why":"In the quiet period. Expires in 4.9 sec"`); add
  `delay=0sec` to start immediately.
- Triggering again with identical parameters while the first item still waits in the queue
  returns **303 See Other** with the SAME `Location` (Jenkins merges the requests; no new build).
- `POST .../build` on a parameterized job without the form -> `400 Nothing is submitted`.
- `POST /job/demo/job/disabled-job/build` -> **409 Conflict**.
- `Location` host follows the request `Host` header (see summary).

## Queue item

```text
GET /queue/item/15/api/json      (after the build started; class LeftItem)
{"_class":"hudson.model.Queue$LeftItem","actions":[{"_class":"hudson.model.ParametersAction","parameters":[
   {"_class":"hudson.model.StringParameterValue","name":"GREETING","value":"hi there"},
   {"_class":"hudson.model.TextParameterValue","name":"NOTES","value":"a\u000ab"},
   {"_class":"hudson.model.BooleanParameterValue","name":"FLAG","value":true},
   {"_class":"hudson.model.StringParameterValue","name":"TARGET","value":"prod"},
   {"_class":"hudson.model.PasswordParameterValue","name":"SECRET_PW"}]},
  {"_class":"hudson.model.CauseAction","causes":[{"_class":"hudson.model.Cause$UserIdCause","shortDescription":"Started by user gateway-test","userId":"gateway-test","userName":"gateway-test"}]}],
 "blocked":false,"buildable":false,"id":15,"inQueueSince":1794869546201,
 "params":"\u000aGREETING=hi there\u000aNOTES=a\u000ab\u000aFLAG=true\u000aTARGET=prod\u000aSECRET_PW=****",
 "stuck":false,"task":{"_class":"hudson.model.FreeStyleProject","name":"freestyle-params","url":"http://127.0.0.1:18090/job/demo/job/freestyle-params/","color":"blue"},
 "url":"queue/item/15/","why":null,"cancelled":false,
 "executable":{"_class":"hudson.model.FreeStyleBuild","number":2,"url":"http://127.0.0.1:18090/job/demo/job/freestyle-params/2/"}}

GET /queue/item/17/api/json      (waiting; class WaitingItem)
{"_class":"hudson.model.Queue$WaitingItem",...,"blocked":false,"buildable":false,"id":17,"stuck":false,
 "task":{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"long-running","url":"http://127.0.0.1:18090/job/demo/job/long-running/","color":"blue"},
 "url":"queue/item/17/","why":"In the quiet period. Expires in 4.9 sec","timestamp":1794869813531}
   (no "executable" and no "cancelled" key while waiting)

POST /queue/cancelItem?id=21 -> 204; then
{"_class":"hudson.model.Queue$LeftItem","id":21,"task":{"name":"pipeline-stages","url":".../job/demo/job/pipeline-stages/"},"why":null,"cancelled":true,"executable":null}

GET /queue/item/99999/api/json -> 404
```

- `task.name` is the short name only; `task.url` gives the folder path (built from the request
  Host). Derive the job full name from `task.url` path segments (`/job/<a>/job/<b>/`, decode each).
- Left items are kept only for a limited time (about 5 minutes per Jenkins source; not measured
  here), then 404. Fall back to scanning the job's builds for `queueId` if needed.
- Queue ids continue across snapshot instances from the persisted counter (first new id ~15).

## Build JSON

```text
GET /job/demo/job/freestyle-params/2/api/json?tree=number,result,building,inProgress,timestamp,duration,estimatedDuration,displayName,description,url,queueId,actions[parameters[name,value],causes[shortDescription,userId]],changeSets[items[msg,author[fullName]]],artifacts[relativePath]
{"_class":"hudson.model.FreeStyleBuild","actions":[{"_class":"hudson.model.ParametersAction","parameters":[...,{"_class":"hudson.model.PasswordParameterValue","name":"SECRET_PW"}]},
 {"_class":"hudson.model.CauseAction","causes":[{"_class":"hudson.model.Cause$UserIdCause","shortDescription":"Started by user gateway-test","userId":"gateway-test"}]},{},{},
 {"_class":"org.jenkinsci.plugins.displayurlapi.actions.RunDisplayAction"}],
 "artifacts":[{"relativePath":"out/nested/data.bin"},{"relativePath":"out/result.txt"}],
 "building":false,"description":null,"displayName":"#2","duration":115,"estimatedDuration":93,"inProgress":false,
 "number":2,"queueId":15,"result":"SUCCESS","timestamp":1794869552879,"url":"http://127.0.0.1:18090/job/demo/job/freestyle-params/2/"}
```

- Freestyle builds have `changeSet` (singular); pipeline runs have `changeSets` (array). Asking
  for `changeSets` on a freestyle build simply omits it.
- `actions` contains empty objects `{}` for actions that have no exported fields.
- Running pipeline: `{"building":true,"result":null,"inProgress":true}`, `duration":0`.
- Multibranch branch build cause: `{"_class":"jenkins.branch.BranchIndexingCause","shortDescription":"Branch indexing"}`.
- Pipeline `TestResultAction` in `actions`: `{"_class":"hudson.tasks.junit.TestResultAction","failCount":1,"skipCount":1,"totalCount":7,"urlName":"testReport"}`.

## Permalinks and redirects

| Request (GET, -u $A) | Result |
| --- | --- |
| `/job/demo/job/pipeline-stages` | `302 Location: /job/demo/job/pipeline-stages/` (relative) |
| `/job/demo/job/pipeline-stages/` | 200 HTML |
| `/job/demo/job/pipeline-stages/2` | `302 Location: /job/demo/job/pipeline-stages/2/` |
| `/job/demo/job/pipeline-stages/lastBuild` | `302 Location: /job/demo/job/pipeline-stages/lastBuild/` (stays on the alias, not the number) |
| `/job/.../lastBuild/api/json`, `lastSuccessfulBuild`, `lastFailedBuild`, `lastStableBuild`, `lastUnsuccessfulBuild`, `lastCompletedBuild` + `/api/json`, `/logText/progressiveText`, `/wfapi/describe` | 200 directly, no redirect; the JSON carries the real `number`/`id` (e.g. `lastSuccessfulBuild` -> `{"id":"1","number":1,...}`) |
| alias that has no build (`unsupported-params/lastBuild/api/json`) | 404 |
| `/job/demo/job/pipeline-stages/999/api/json` | 404 |
| `/job/demo/job/nope/api/json` | 404 |
| `POST /job/demo/job/long-running/2/stop` (running) | `302 Location: /job/demo/job/long-running/2/` |
| `POST /job/demo/job/pipeline-stages/lastBuild/stop` (running) | 302 to `.../lastBuild/`; the build is aborted |

Location headers on these 302s are path-only; resolve against the configured origin.

## Console log: `logText/progressiveText`

Finished build (`demo/pipeline-stages/2`, raw log file 15,753 bytes):

```text
GET /job/demo/job/pipeline-stages/2/logText/progressiveText?start=0
HTTP/1.1 200 OK
Content-Type: text/plain;charset=utf-8
X-Text-Size: 15753
Content-Length: 15800          <- 47 lines, each "\n" sent as "\r\n"
(no X-More-Data header)

Started by user ESC[8mha:////4G0el+rdR/JNgGwvu/...AAAA=ESC[0madmin\r\n
[Pipeline] Start of Pipeline\r\n
...
ESC[32mGREEN: compilation okESC[0m ESC[1;31mBOLD RED: not an errorESC[0m ESC[33mYELLOW: warning-ishESC[0m\r\n
LONGLINE:xxxx...(6013 chars)...:END\r\n
...
ERROR: assertion failed: expected 42 but got 41\r\n
...
ERROR: script returned exit code 1\r\n
Finished: FAILURE\r\n
```

- Pipeline logs contain ~30 hidden notes (`ESC[8mha:` ... `ESC[0m`), freestyle logs at least one
  (the user cause). The notes are base64 of serialized Java objects; they never contain user
  secrets but they are noise and can be several hundred bytes each.
- `start` exactly at the end (`start=15753`): 200, empty body, `X-Text-Size: 15753`.
- `start` beyond the end (`start=15754`, `20000`, `99999999`): 200 with the **whole log from
  offset 0** (15,800 bytes), `X-Text-Size: 15753`. Jenkins treats an out-of-range `start` as 0.
- `HEAD` on `progressiveText` returns `X-Text-Size` without a body (see the 100 MiB example below).
- `start` in the middle of a line works (byte offset into the raw file).
- `/consoleText`: raw text with notes stripped and `\n` line ends (7,235 bytes for the same
  build); chunked, no `X-Text-Size`.

Running build (`demo/long-running`):

```text
GET .../long-running/2/logText/progressiveText?start=0
X-Text-Size: 2551
X-More-Data: true
Content-Length: 2564
... tick 3/60\r\n tick 4/60\r\n

GET .../long-running/2/logText/progressiveText?start=2551   (2 s later)
X-Text-Size: 2571
X-More-Data: true
tick 5/60\r\n tick 6/60\r\n
```

Pipeline `sh` output reaches the log with a few seconds of delay (durable-task polling).

100 MiB log (`demo/big-log`, `SIZE_MB=100`, build takes ~1 s):

```text
GET .../big-log/3/logText/progressiveText?start=0
HTTP/1.1 200 OK
X-Text-Size: 104858142
Transfer-Encoding: chunked     <- no Content-Length for large bodies
body: 105,906,726 bytes (CRLF), fetched in ~2 s; ends with "BIG-LOG DONE\r\nFinished: SUCCESS\r\n"
GET ...?start=104857842 -> last 300 raw bytes, X-Text-Size: 104858142
```

Jenkins has no server-side `length` limit on `progressiveText`; the gateway must stop reading at
its own `maxBytes` and compute the next offset itself (or read from `start` and cap). There is no
"tail" endpoint: to tail, learn the size first and then request `start = size - N`.

**`start` beyond the end (`start > X-Text-Size`) does NOT return an empty body: it returns the
WHOLE log from offset 0.** Only `start == X-Text-Size` gives an empty body.
Never use a "huge `start`" to probe the size; on a 100 MiB log that downloads all of it:

```text
GET .../pipeline-stages/2/logText/progressiveText?start=99999999
X-Text-Size: 15753
Content-Length: 15800          <- byte-identical to ?start=0

GET .../big-log/2/logText/progressiveText?start=999999999999
X-Text-Size: 104858142
body: 105,906,726 bytes        <- the whole log again, ~1 s
```

The cheap way to get the size is a `HEAD` request on `progressiveText`: it returns `X-Text-Size`
without a body (~15 ms on the 100 MiB log):

```text
HEAD .../big-log/2/logText/progressiveText
HTTP/1.1 200 OK
X-Text-Size: 104858142
Transfer-Encoding: chunked     (no body is sent)
```

For a small log `HEAD` also reports `Content-Length` (CRLF-expanded size, e.g. 15800 for
`X-Text-Size: 15753`). For a missing build `HEAD` answers 404.

`HEAD` on a running build also carries `X-More-Data` (decision D12 uses it before reading `consoleText`):

```text
HEAD .../long-running/18/logText/progressiveText      (running)
X-Text-Size: 2634
X-More-Data: true
```

Jenkins sets `X-More-Data` from whether the log is still being written, before the body is sent, and drops it only when
the log is complete; so after the header was absent the log does not grow any more.

## Tests: `testReport`

```text
GET /job/demo/job/pipeline-stages/2/testReport/api/json?tree=failCount,passCount,skipCount,duration,suites[name,cases[className,name,status,duration,errorDetails,errorStackTrace,skipped,skippedMessage]]
{"_class":"hudson.tasks.junit.TestResult","duration":0.124,"failCount":1,"passCount":5,"skipCount":1,"suites":[
 {"name":"demo.CalculatorTest","cases":[
   {"className":"demo.CalculatorTest","duration":0.01,"errorDetails":null,"errorStackTrace":null,"name":"addsNumbers","skipped":false,"skippedMessage":null,"status":"PASSED"},
   ...
   {"className":"demo.CalculatorTest","duration":0.0,"name":"dividesByZero","skipped":true,"skippedMessage":"division by zero is not implemented yet","status":"SKIPPED"},
   {"className":"demo.CalculatorTest","duration":0.05,"errorDetails":"expected 42 but got 41",
    "errorStackTrace":"java.lang.AssertionError: expected 42 but got 41\u000a    at demo.CalculatorTest.answerIs42(CalculatorTest.java:42)\u000a    at ...",
    "name":"answerIs42","skipped":false,"skippedMessage":null,"status":"FAILED"}]},
 {"name":"demo.StringUtilsTest","cases":[...2 x PASSED...]}]}
```

- `status` values: `PASSED`, `SKIPPED`, `FAILED`, `REGRESSION` (failed now, passed in the
  previous build), `FIXED` (passed now, failed before). Treat `FAILED`/`REGRESSION` as failures.
- Without `tree`, every case also has `age`, `failedSince`, `skippedSince`, `stdout`, `stderr`,
  `flakyFailures`, `rerunFailures`, `properties`, `testActions` (larger response).
- Build without a test report (`demo/freestyle-params/1/testReport/api/json`) -> **404**.

## Stages: `wfapi` (Pipeline Stage View)

```text
GET /job/demo/job/pipeline-stages/2/wfapi/describe
{"_links":{"self":{"href":"/job/demo/job/pipeline-stages/2/wfapi/describe"},"artifacts":{"href":"/job/demo/job/pipeline-stages/2/wfapi/artifacts"}},
 "id":"2","name":"#2","status":"FAILED","startTimeMillis":1794869484291,"endTimeMillis":1794869486063,"durationMillis":1772,"queueDurationMillis":14,"pauseDurationMillis":0,
 "stages":[
  {"_links":{"self":{"href":"/job/demo/job/pipeline-stages/2/execution/node/6/wfapi/describe"}},"id":"6","name":"Build","execNode":"","status":"SUCCESS","startTimeMillis":...,"durationMillis":383,"pauseDurationMillis":0},
  {"id":"12","name":"Test","execNode":"","status":"FAILED","error":{"message":"script returned exit code 1","type":"hudson.AbortException"},"durationMillis":487,...},
  {"id":"18","name":"Package","execNode":"","status":"FAILED","error":{"message":"script returned exit code 1","type":"hudson.AbortException"},"durationMillis":123,...},   <- actually SKIPPED
  {"id":"23","name":"Declarative: Post Actions","execNode":"","status":"SUCCESS",...}]}
```

- Run/stage `status` values seen: `SUCCESS`, `FAILED`, `ABORTED`, `IN_PROGRESS` (also exist:
  `UNSTABLE`, `PAUSED_PENDING_INPUT`, `NOT_EXECUTED`). Run ids are strings.
- Declarative adds a synthetic stage `Declarative: Post Actions` (and `Declarative: Checkout SCM`
  for SCM jobs).
- A running build: `"status":"IN_PROGRESS"` and only the stages started so far; `endTimeMillis`
  is "now".
- A pipeline stopped during `Build`: run `ABORTED`, `Build` `ABORTED`, and the never-run `Test`
  and `Package` also reported as `ABORTED`; `Declarative: Post Actions` `SUCCESS`.
- `_links.href` values are path-only.
- Because stages skipped after a failure are reported as `FAILED` as well (`Package` above),
  `stages.log` with `stage=firstFailed` takes the **first** `FAILED` stage in build order: for build #2
  that is `Test` (id 12), measured on 2026-11-28 (decision C19; `JenkinsIntegrationTest.testsAndStages`).
- Freestyle build `.../wfapi/describe` -> **404**. Job-level `/job/<...>/wfapi/runs` lists runs.

Stage node and its step nodes:

```text
GET /job/demo/job/pipeline-stages/2/execution/node/12/wfapi/describe
{...,"id":"12","name":"Test","status":"FAILED","error":{...},
 "stageFlowNodes":[
  {"_links":{"self":{"href":".../execution/node/13/wfapi/describe"},"log":{"href":".../execution/node/13/wfapi/log"},"console":{"href":".../execution/node/13/log"}},
   "id":"13","name":"Shell Script","execNode":"","status":"FAILED","error":{"message":"script returned exit code 1","type":"hudson.AbortException"},
   "parameterDescription":"/usr/share/jgw/scripts/stages-test.sh","startTimeMillis":...,"durationMillis":341,"pauseDurationMillis":0,"parentNodes":["12"]},
  {"id":"14","name":"Archive JUnit-formatted test results","status":"SUCCESS","parameterDescription":"reports/*.xml",...,"parentNodes":["13"]}]}

GET /job/demo/job/pipeline-stages/2/execution/node/12/wfapi/log      (the STAGE node)
{"nodeId":"12","nodeStatus":"SUCCESS","length":0,"hasMore":false,"consoleUrl":null}

GET /job/demo/job/pipeline-stages/2/execution/node/13/wfapi/log      (a STEP node)
{"nodeId":"13","nodeStatus":"FAILED","length":143,"hasMore":false,
 "text":"+ /usr/share/jgw/scripts/stages-test.sh\nRunning tests...\nTests run: 7, Failures: 1, Skipped: 1\nERROR: assertion failed: expected 42 but got 41\n",
 "consoleUrl":"/job/demo/job/pipeline-stages/2/execution/node/13/log"}

GET .../execution/node/8/wfapi/log  (Build stage sh step)
{"nodeId":"8","nodeStatus":"SUCCESS","length":6217,"hasMore":false,"text":"+ /usr/share/jgw/scripts/stages-build.sh\nBuilding: FAIL=true ...\n\u001B[32mGREEN: compilation ok\u001B[0m ...\nLONGLINE:xxxx..."}
```

- So `stages.log` = for each `stageFlowNodes[*]` (in order) fetch `/execution/node/<id>/wfapi/log`
  and concatenate `text`. `wfapi/log` text has `\n` line ends, ANSI escapes kept, console notes
  stripped. `hasMore:true` signals truncation (not hit with the 6 KB step here).
- Measured with a step that printed more than 10240 characters: `wfapi/log` returns only the **last 10240
  characters** with `hasMore:true`, so `text` starts in the middle of a line (`stages.log` drops that partial line,
  decision D12).
- While a step runs, its `wfapi/log` said `"nodeStatus":"SUCCESS"`; the stage's `wfapi/describe` said
  `"status":"IN_PROGRESS"` for the same `stageFlowNodes` entry. Only the latter tells whether a step is finished.
- `echo` steps appear as `Print Message` nodes (their log is the echoed text).
- `/execution/node/13/log` -> 302 to `.../log/` which is an HTML page; not useful.
- Unknown node id -> 404.

## Artifacts

```text
GET /job/demo/job/freestyle-params/1/api/json?tree=artifacts[fileName,relativePath,displayPath]
{"_class":"hudson.model.FreeStyleBuild","artifacts":[
  {"displayPath":"data.bin","fileName":"data.bin","relativePath":"out/nested/data.bin"},
  {"displayPath":"result.txt","fileName":"result.txt","relativePath":"out/result.txt"}]}

GET /job/demo/job/freestyle-params/1/artifact/out/result.txt
200, Content-Type: text/plain;charset=utf-8, Content-Length: 49, Last-Modified: ..., no Content-Disposition
greeting=seeded\ntarget=staging\nflag=true\nbuild=1\n

GET /job/demo/job/freestyle-params/1/artifact/out/nested/data.bin
200, Content-Type: application/octet-stream, Content-Length: 4096   (00 01 02 ... ff, x16)

GET .../artifact/dist/app.tar.gz (pipeline-stages/1) -> 200, Content-Type: application/gzip, Content-Length: 174
GET .../artifact/out/                -> 200 HTML directory listing
GET .../artifact/out/nope.txt        -> 404
GET .../artifact/%2e%2e/build.xml    -> 500 (curl --path-as-is); plain ../ is normalised by clients
GET .../artifact/*zip*/archive.zip   -> 200 application/zip (whole archive)
```

- Artifact list JSON has no size. Pipeline runs also offer
  `/job/<...>/<n>/wfapi/artifacts`:
  `[{"id":"n1","name":"app.txt","path":"build/app.txt","url":"/job/demo/job/pipeline-stages/1/artifact/build/app.txt","size":22},...]`.
  Otherwise rely on `Content-Length` of the download.
- Content-Type is guessed from the file name; the gateway must force `application/octet-stream`.

## Stop

```text
POST /job/demo/job/long-running/2/stop   (running, no crumb)  -> 302 Location: /job/demo/job/long-running/2/
  then {"building":false,"number":2,"result":"ABORTED"}; log ends with
  "Terminated ... Aborted by gateway-test ... Finished: ABORTED"
POST /job/demo/job/long-running/1/stop   (already finished)   -> 202 Accepted (no-op), empty body
POST /job/demo/job/long-running/999/stop                       -> 404
```

## Multibranch / encoded names

```text
GET /job/platform/job/payments/job/feature%252Flogin/api/json?tree=name,fullName,displayName,url
{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","displayName":"feature/login",
 "fullName":"platform/payments/feature%2Flogin","name":"feature%2Flogin",
 "url":"http://127.0.0.1:18090/job/platform/job/payments/job/feature%252Flogin/"}

GET /job/platform/job/payments/job/feature%2Flogin/api/json   -> 200 as well (url echoes "feature%2Flogin/")
GET /job/platform/job/payments/job/feature/login/api/json     -> 404
GET /job/platform/job/payments/job/MAIN/api/json              -> 404 (case-sensitive inside folders)
```

Jenkins refuses `%` in names created through the UI/API (`checkGoodName`); the only realistic
source of such names is multibranch, which is what this instance uses.

## Batch measurements: queue, builds, stages, logs, artifacts

Measured on 2026-11-30 against `http://127.0.0.1:18090` (`compose.test.yaml`), with the same
requests (`tree=` values) that the batch code sends. Build numbers and queue ids are examples.

### Queue items while a build of `demo/serial` runs

`demo/serial` runs one build at a time (`DisableConcurrentBuildsJobProperty`). Build #4 was started
with `SLEEP_SECONDS=90&delay=0sec` (queue item 96), then three more triggers were sent:

```text
POST .../serial/buildWithParameters?SLEEP_SECONDS=90&delay=0sec -> 201, Location: .../queue/item/96/
POST .../serial/buildWithParameters?SLEEP_SECONDS=30&delay=0sec -> 201, Location: .../queue/item/98/
POST .../serial/buildWithParameters?SLEEP_SECONDS=30&delay=0sec -> 303, Location: .../queue/item/98/   <- merged
POST .../serial/buildWithParameters?SLEEP_SECONDS=31&delay=0sec -> 201, Location: .../queue/item/99/

GET /queue/api/json?tree=items[id,why,blocked,buildable,stuck,task[name,url]]
{"_class":"hudson.model.Queue","items":[
 {"_class":"hudson.model.Queue$BlockedItem","blocked":true,"buildable":false,"id":98,"stuck":false,
  "task":{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"serial","url":"http://127.0.0.1:18090/job/demo/job/serial/"},
  "why":"Build #4 is already in progress (ETA: N/A)"},
 {"_class":"hudson.model.Queue$BlockedItem",...,"id":99,...,"why":"Build #4 is already in progress (ETA: N/A)"}]}

GET /queue/item/98/api/json?tree=id,why,cancelled,task[url],executable[number]      (waiting)
{"_class":"hudson.model.Queue$BlockedItem","id":98,"task":{"_class":"...WorkflowJob","url":"http://127.0.0.1:18090/job/demo/job/serial/"},
 "why":"Build #4 is already in progress (ETA: N/A)"}
   (no "cancelled" and no "executable" key while waiting, as for a WaitingItem)

GET /queue/item/96/api/json?tree=...same...                                             (started)
{"_class":"hudson.model.Queue$LeftItem","id":96,"task":{...,"url":"http://127.0.0.1:18090/job/demo/job/serial/"},
 "why":null,"cancelled":false,"executable":{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowRun","number":4}}
```

- A waiting item of a job that may not run concurrently is a `BlockedItem` (`blocked:true`) with
  `why` `Build #<n> is already in progress (ETA: N/A)`; in the quiet period it is a `WaitingItem`
  with `why` `In the quiet period. Expires in ...` (see [Queue item](#queue-item)).
- The merged item 98 has one `ParametersAction` and a `CauseAction` with the user cause twice. When
  build #4 finished, item 98 became build #5 (`queueId: 98`), also with both causes. One build
  serves both triggers; a batch that sent two identical runs sees the same queue id twice.
- Three triggers sent in parallel (as `BatchLauncher` sent all runs of a batch at the time; it now sends runs of
  one job in batch order) got queue ids
  119, 120, 121 in the order the requests arrived, which was batch position 2, 1, 3 (2 ms apart);
  item 119 got the executor and the other two were blocked behind it. In an earlier run the same
  batch started position 1 first. Do not assume that the first run of a batch starts first.
- **The queue id sequence has gaps**: id 97 belongs to a pipeline-internal item (the `node` block of
  build #4), `_class` `org.jenkinsci.plugins.workflow.support.steps.ExecutorStepExecution$PlaceholderTask`,
  whose `task.url` is **relative** (`job/demo/job/serial/4/`) and whose `executable.number` is the
  build number. Every pipeline build that allocates a node consumes such an id.

### `queue/cancelItem`

```text
POST /queue/cancelItem?id=99     (BlockedItem, waiting)            -> 204 No Content
GET  /queue/item/99/api/json?tree=id,why,cancelled,executable[number]
{"_class":"hudson.model.Queue$LeftItem","id":99,"why":null,"cancelled":true,"executable":null}

POST /queue/cancelItem?id=99     (again: already cancelled)        -> 500 text/html "Oops! A problem occurred..."
POST /queue/cancelItem?id=96     (left the queue, build #4 runs)   -> 500 text/html
POST /queue/cancelItem?id=97     (PlaceholderTask, left)           -> 500 text/html
POST /queue/cancelItem?id=999999 (never existed)                   -> 404 text/html
POST /queue/cancelItem?id=0      / ?id=abc                         -> 404
GET  /queue/cancelItem?id=98                                       -> 405 Method Not Allowed
```

The request names only the id: nothing ties it to a job or to the caller that created the item (the
test user, an administrator, cancelled items of any job; Job/Cancel rights were not varied). The gateway reads
the item first, checks that its task is the run's job and that it is still waiting, and only then
sends the one POST; a 500 here therefore means a race with the item leaving the queue.

### Queue item between leaving the queue and the build

Measured by triggering `demo/freestyle-batch` (15 times) and `demo/pipeline-stages` (6 times) with
`delay=0sec` and reading the item over one keep-alive connection as fast as possible (about one read
every 2.3 ms), with the batch code's `tree` plus `blocked,buildable,stuck`:

```text
GET /queue/item/888/api/json?tree=id,why,cancelled,blocked,buildable,stuck,task[url],executable[number]
+2.3 ms {"_class":"hudson.model.Queue$LeftItem","blocked":false,"buildable":false,"id":888,"stuck":false,
         "task":{"_class":"hudson.model.FreeStyleProject","url":"http://127.0.0.1:18090/job/demo/job/freestyle-batch/"},
         "why":null,"cancelled":false,"executable":null}
+4.8 ms {"_class":"hudson.model.Queue$LeftItem",...,"why":null,"cancelled":false,
         "executable":{"_class":"hudson.model.FreeStyleBuild","number":250}}
```

- The first read already found a `LeftItem` (no waiting state was caught with a quiet period of 0).
  The `LeftItem` without `executable` was seen in 9 of the 15 freestyle and 2 of the 6 pipeline
  triggers, each time for exactly one read: the next read, 2-3 ms later, had the build number. Its
  `cancelled` is `false` and `why` is `null`, unlike a waiting item, which has a `why` and no
  `cancelled` or `executable` key. `_class` is returned although the `tree` does not name it.
- `POST /queue/cancelItem?id=<id>` sent right after such a read (10 triggers of `demo/freestyle-batch`,
  7 of them caught in that window) answered **500** every time; the next read showed the build
  number, and the build ran and ended normally (the cancel had no effect).
- A longer window under load (a slow executor start) was not observed; the gateway reads such an item
  again for a bounded time (decision H7) and otherwise leaves it to the next tracking pass.

### Stopping a batch of short builds

Measured with `BatchIntegrationTest.aStopDuringShortBuildsLeavesNoBuildOfTheBatchRunningOrStartingLater`: 15
triggers of `demo/freestyle-batch` (a freestyle job, one build at a time) with different `GREETING` values.

- The builds started one after another about every 130 ms (each ran 120-130 ms), in **ascending queue id** order,
  whatever the batch position: a free executor goes to the oldest waiting item of the job.
- Stopping the running build first let the next waiting item start before its cancel arrived; that cancel then got
  the 500 above. Cancelling every waiting item (oldest first) before stopping any build removed these follow-on
  starts. One build still started about 30 ms after the stop request, before its cancel was sent, and ended
  SUCCESS before the stop reached it.

### Queue ids of a job's builds

```text
GET /job/demo/job/serial/api/json?tree=builds[number,queueId]{0,100}
{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","builds":[
 {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowRun","number":4,"queueId":96},
 {"_class":"...WorkflowRun","number":3,"queueId":82},{"...":"...","number":2,"queueId":45},{"...":"...","number":1,"queueId":18}]}

GET /job/demo/job/unsupported-params/api/json?tree=builds[number,queueId]{0,100}   (never built)
{"_class":"hudson.model.FreeStyleProject","builds":[]}

GET /job/demo/api/json?tree=builds[number,queueId]{0,100}                          (a folder)
{"_class":"com.cloudbees.hudson.plugins.folder.Folder"}                             <- no "builds" key, 200
```

Newest build first; a running build is listed with its `queueId`.

### Build tree with test counts

```text
GET /job/demo/job/pipeline-stages/2/api/json?tree=number,result,building,timestamp,duration,estimatedDuration,actions[failCount,skipCount,totalCount]
{"_class":"org.jenkinsci.plugins.workflow.job.WorkflowRun","actions":[
  {"_class":"hudson.model.ParametersAction"},{"_class":"hudson.model.CauseAction"},
  {"_class":"org.jenkinsci.plugins.workflow.libs.LibrariesAction"},{},
  {"_class":"hudson.tasks.junit.TestResultAction","failCount":1,"skipCount":1,"totalCount":7},
  {},{},{},{},{"_class":"org.jenkinsci.plugins.displayurlapi.actions.RunDisplayAction"},...,{}],
 "building":false,"duration":1224,"estimatedDuration":1112,"number":2,"result":"FAILURE","timestamp":1796028929805}

GET /job/demo/job/freestyle-params/1/api/json?tree=...same...     (no test report)
{"_class":"hudson.model.FreeStyleBuild","actions":[{"_class":"hudson.model.ParametersAction"},{"_class":"hudson.model.CauseAction"},{},{},
 {"_class":"org.jenkinsci.plugins.displayurlapi.actions.RunDisplayAction"}],
 "building":false,"duration":126,"estimatedDuration":123,"number":1,"result":"SUCCESS","timestamp":1796028931045}

GET /job/demo/job/serial/4/api/json?tree=...same...               (running)
{...,"building":true,"duration":0,"estimatedDuration":1355,"number":4,"result":null,"timestamp":1796029685094}
```

Only the `TestResultAction` element carries the counts; every other action is `{}` or has only
`_class`. A build without tests has no element with `totalCount`.

### `wfapi/runs` (stage history of a job)

```text
GET /job/demo/job/long-running/wfapi/runs        (17 builds exist)
200, 10 entries, ids "17","16",...,"8" (newest first, strings)
[{"_links":{"self":{"href":"/job/demo/job/long-running/17/wfapi/describe"}},"id":"17","name":"#17","status":"ABORTED",
  "startTimeMillis":1796029545630,"endTimeMillis":1796029609371,"durationMillis":63741,"queueDurationMillis":2,"pauseDurationMillis":0,
  "stages":[{"_links":{...},"id":"6","name":"Wait","execNode":"","status":"ABORTED",
             "error":{"message":"Aborted by gateway-test","type":"org.jenkinsci.plugins.workflow.steps.FlowInterruptedException"},
             "startTimeMillis":1796029545723,"durationMillis":63611,"pauseDurationMillis":0}]},
 ...]

GET /job/demo/job/serial/wfapi/runs              (build #4 running)
[{"id":"4","status":"IN_PROGRESS","stages":[{"name":"Work","status":"IN_PROGRESS","durationMillis":34439,...}]},
 {"id":"3","status":"ABORTED",...},{"id":"2","status":"ABORTED",...},{"id":"1","status":"SUCCESS",...}]

GET /job/demo/job/freestyle-batch/wfapi/runs     -> 404
GET /job/demo/wfapi/runs                         -> 404 (folder)
```

- At most the **10 newest** runs, whatever their status; `since=#2&fullStages=true` returned the same
  10. A job whose last 10 builds were aborted therefore has no completed-run stage history.
- A running stage has `status: IN_PROGRESS` and a `durationMillis` that grows with every request.
- An aborted run reports its stage `ABORTED` with the `FlowInterruptedException` error.

### `consoleText`

```text
GET /job/demo/job/pipeline-stages/2/consoleText
200, Content-Type: text/plain;charset=utf-8, Transfer-Encoding: chunked (no Content-Length, no X-Text-Size)
7,235 bytes, "\n" line ends, no console notes (ESC[8m), ANSI colour sequences kept (ESC[32m...)

GET /job/demo/job/serial/4/consoleText           (running) -> 200, chunked, no X-More-Data header
GET /job/demo/job/big-log/1/consoleText          (SIZE_MB=1) -> 200, chunked, 1,048,756 bytes
GET /job/demo/job/serial/999/consoleText         -> 404
GET /job/demo/job/pipeline-stages/2/consoleText/ -> 200 (trailing slash: no redirect)
```

A running build's `consoleText` returns what is written so far and ends; nothing in the response
says that more will follow.

Two reads, as `logs.download` and the batch archive make them (decisions D9, D11):

```text
GET /job/demo/job/pipeline-stages/3/consoleText   (finished)  twice -> 200, 7,248 bytes each, byte-identical
GET /job/demo/job/pipeline-stages/999999/consoleText          -> 404
Response headers: Server, Vary: Accept-Encoding, Content-Security-Policy-Report-Only,
Content-Type: text/plain;charset=utf-8, Transfer-Encoding: chunked (no Content-Length, no Content-Disposition)
```

A finished build's log is identical in both reads, so the counted length of the first read is the whole log. Not
measured here: the two reads of a running build (`LogsDownloadIntegrationTest` asserts that the downloaded log is a
prefix of what Jenkins serves later).

### Folder and index `tree=` queries

```text
GET /job/demo/api/json?tree=_class,jobs[name,fullName,_class,color,buildable,jobs[name]{0,1},lastBuild[number,result,building,timestamp],property[parameterDefinitions[name,type,defaultParameterValue[value],choices]]]{0,2000}
{"_class":"com.cloudbees.hudson.plugins.folder.Folder","jobs":[
 {"_class":"hudson.model.FreeStyleProject","fullName":"demo/big-log","name":"big-log","buildable":true,"color":"blue",
  "lastBuild":{"_class":"hudson.model.FreeStyleBuild","building":false,"number":4,"result":"SUCCESS","timestamp":1796029655644},
  "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[...SIZE_MB...]}]},
 {"_class":"hudson.model.FreeStyleProject","fullName":"demo/disabled-job","name":"disabled-job","buildable":false,"color":"disabled",
  "lastBuild":null,"property":[]},
 {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","fullName":"demo/serial",...,"color":"aborted_anime",
  "lastBuild":{...,"building":true,"number":4,"result":null,...},"property":[{...},{...}]},     <- 2 properties, one with parameters
 ...9 items, alphabetical]}

GET /api/json?tree=<same jobs[...] part>                                  (root)
{"_class":"hudson.model.Hudson","jobs":[
 {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"demo","name":"demo","jobs":[{"_class":"hudson.model.FreeStyleProject","name":"big-log"}]},
 {"_class":"...Folder","fullName":"platform","name":"platform","jobs":[{"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","name":"payments"}]},
 {"_class":"...Folder","fullName":"secret","name":"secret","jobs":[{"_class":"hudson.model.FreeStyleProject","name":"forbidden-job"}]}]}
```

- Folders return no `color`, `buildable`, `lastBuild` or `property` keys (absent, not null); jobs
  return no `jobs` key. `jobs[name]{0,1}` gives a container exactly one child.
- `lastBuild` is `null` for a job that was never built; `color` ends in `_anime` while it builds.

Whole-tree index (`fullName,_class` nested 8 levels deep, `{0,5000}` per level; the root itself has
no `fullName`):

```text
GET /api/json?tree=jobs[fullName,_class,jobs[fullName,_class,jobs[...]{0,5000}]{0,5000}]{0,5000}
200, 1,421 bytes, ~4 ms
{"_class":"hudson.model.Hudson","jobs":[
 {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"demo","jobs":[
   {"_class":"hudson.model.FreeStyleProject","fullName":"demo/big-log"},...]},
 {"_class":"...Folder","fullName":"platform","jobs":[
   {"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","fullName":"platform/payments","jobs":[
     {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","fullName":"platform/payments/feature%2Flogin"},
     {"_class":"...WorkflowJob","fullName":"platform/payments/main"}]}]},
 {"_class":"...Folder","fullName":"secret","jobs":[{"_class":"hudson.model.FreeStyleProject","fullName":"secret/forbidden-job"}]}]}
```

### Artifact `Content-Length`

| Request (`GET` and `HEAD` answer the same headers) | Content-Type | Length |
| --- | --- | --- |
| `.../freestyle-batch/10/artifact/out/result.txt` | `text/plain;charset=utf-8` | `Content-Length: 46` (= body bytes) |
| `.../freestyle-batch/10/artifact/out/nested/data.bin` | `application/octet-stream` | `Content-Length: 4096` |
| `.../pipeline-stages/1/artifact/build/app.txt` | `text/plain;charset=utf-8` | `Content-Length: 22` |
| `.../pipeline-stages/1/artifact/dist/app.tar.gz` | `application/gzip` | `Content-Length: 174` |
| `.../freestyle-batch/10/artifact/*zip*/archive.zip` | `application/zip` | `Content-Length: 661` |
| `.../pipeline-stages/1/artifact/reports/` (a directory) | `text/html;charset=utf-8` | none, `Transfer-Encoding: chunked` |

Artifact files carry an exact `Content-Length` (also on `HEAD`); only directory listings are
chunked. The build's `artifacts[relativePath,fileName]` list has no sizes (see [Artifacts](#artifacts)).
