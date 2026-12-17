# rrdlift

[![ci](https://github.com/no42-org/rrdlift/actions/workflows/ci.yml/badge.svg)](https://github.com/no42-org/rrdlift/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/no42-org/rrdlift)](https://github.com/no42-org/rrdlift/releases/latest)
[![license](https://img.shields.io/github/license/no42-org/rrdlift)](LICENSE)

Migrates OpenNMS RRDtool and JRobin history into Prometheus-compatible backends via remote write.
The history lands in the same series the OpenNMS Prometheus remote-write plugin writes live, so graphs continue across the cutover.
It reads both file formats natively and needs only a Java 17 runtime; no `rrdtool` binary and no JRobin-to-RRDtool conversion.

## Quick start

Download the jar from the [latest release](https://github.com/no42-org/rrdlift/releases/latest) and run it with Java 17 or later:

```
gh release download --repo no42-org/rrdlift --pattern 'rrdlift_*.jar'
java -jar rrdlift_*.jar --help
```

Or run the container image.
Mount the RRD directory read-only and a working directory for the plan, label index and state files:

```
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD":/work \
  -v /opt/opennms/share/rrd:/opt/opennms/share/rrd:ro ghcr.io/no42-org/rrdlift --help
```

Then follow the [workflow](#workflow) below.

## How it works

You switch OpenNMS to the timeseries integration layer with the Prometheus remote-write plugin first.
From then on OpenNMS writes new data to the backend and `share/rrd` no longer changes.
rrdlift then copies the history out of `share/rrd` in the background.

Counters are written as synthetic raw counters anchored on the last reading, so `rate()` over the backfilled range returns the rates RRD stored.
The finest resolution comes from the longest one-step AVERAGE, MIN, MAX, LAST, FIRST or TOTAL archive, never from a Holt-Winters archive such as HWPREDICT.
Only AVERAGE archives are used beyond the finest resolution; the 1-day MIN and MAX archives are not migrated.
Rows coarser than the base step are written once per base step across their interval: gauges with the row's value, counters rising at the row's rate.
OpenNMS reads gauges with a 5-minute lookback and counters with `rate()` over 2.1 steps, so one sample per hour or day would not show in its graphs at a fine step.
With the default OpenNMS archives this writes about 105,000 samples per data source for a year of history.

### Precision note

RRDtool wraps 32-bit counters with 2^32 - 1, not 2^32.
rrdlift reproduces the rates RRD stored, including that quirk.

## Backend requirements

Every backfilled sample is older than the live samples of its series.
The backend must accept such out-of-order samples as far back as your oldest RRD data, usually about one year, and its retention must cover that range.

| Backend | Setting |
|---|---|
| Prometheus | `--web.enable-remote-write-receiver`, `storage.tsdb.out_of_order_time_window` longer than the oldest RRD sample, retention longer than that |
| Mimir, Cortex, Thanos Receive | out-of-order window per tenant; pass `--org-id` for the tenant. Mimir: also set `query_ingesters_within: 0` for the tenant while `preflight`, `backfill` and `verify` run, or old samples stay unreadable until their block is shipped. |
| VictoriaMetrics | `-retentionPeriod` covering the oldest sample. `-search.disableCache` during the backfill. VictoriaMetrics stores about 14 significant digits, so run `verify` with `--tolerance 1e-11` against it. Instant queries hide recent samples via `-search.latencyOffset`, but rrdlift reads back with range selectors so it is not affected. |

`rrdlift preflight` checks this before anything is written.

### Backend authentication

`preflight`, `snapshot-labels`, `backfill` and `verify` send credentials on remote write and on every query when you give them.
Secrets come from a file or an environment variable, never from the command line, so they do not appear in the process list.

| Scheme | Options |
|---|---|
| Bearer token | `--bearer-token-file <path>`, else `RRDLIFT_BEARER_TOKEN` |
| HTTP basic auth | `--basic-auth-user <name>` with `--basic-auth-password-file <path>`, else `RRDLIFT_BASIC_AUTH_PASSWORD` |

Leading and trailing whitespace in a secret file is ignored, so a trailing newline is fine.
A bearer token together with `--basic-auth-user` is an error, also when the token comes from `RRDLIFT_BEARER_TOKEN`.
`RRDLIFT_BASIC_AUTH_PASSWORD` is read only when `--basic-auth-user` is given.
`--org-id` works with both schemes.
A missing or wrong credential fails with the backend's HTTP 401 or 403 in the message.
rrdlift never prints the response body of a 401 or 403, because a proxy may echo the credentials in it.
`backfill` pauses with exit 2 on a 401 or 403, so a rerun with fixed credentials resumes where it stopped.
Credentials travel in plain text over `http://` URLs; use `https://` for any backend outside the local host.

Grafana Cloud uses basic auth: the user is the Prometheus instance ID and the password an access policy token.
Take the host from the stack's Prometheus details page:

```
rrdlift preflight --rrd-dir /opt/opennms/share/rrd \
  --basic-auth-user 123456 --basic-auth-password-file ~/.grafana-cloud-token \
  --write-url https://<prometheus-host>/api/prom/push --read-url https://<prometheus-host>/api/prom
```

A Prometheus out-of-order window of a year raises memory use and compaction load while the backfill runs.
Use a moderate `--rate`, or prefer VictoriaMetrics or Mimir for very large repositories.

## Workflow

For a production cutover to Mimir with a rehearsal and rollback, follow [MIGRATION.md](MIGRATION.md).

1. Stop OpenNMS, set `org.opennms.timeseries.strategy=integration`, install and configure the Prometheus remote-write plugin, start OpenNMS.
2. Wait for at least one collection cycle of your longest collection interval.
3. Check the backend:
   ```
   rrdlift preflight --rrd-dir /opt/opennms/share/rrd --write-url http://prometheus:9090/api/v1/write --read-url http://prometheus:9090
   ```
4. Copy the live labels:
   ```
   rrdlift snapshot-labels --rrd-dir /opt/opennms/share/rrd --read-url http://prometheus:9090 --opennms-home /opt/opennms
   ```
   This also writes `labels-prometheus.meta.json` with the snapshot time, the cutover time and the meta-tag config hash.
   Only series with samples after the cutover count as live, so a re-snapshot after a backfill ignores rrdlift's own series.
   On VictoriaMetrics `/api/v1/series` is indexed by day, so orphans whose last sample is on the cutover's UTC day can still appear in a re-snapshot taken the same day.
   Rerun `snapshot-labels` a day after the cutover.
5. Plan, and read the report:
   ```
   rrdlift plan --rrd-dir /opt/opennms/share/rrd --labels labels-prometheus.json \
     --opennms-home /opt/opennms --opennms-url http://opennms:8980/opennms --opennms-password-file ~/.opennms-pass
   ```
   Every data source gets one class:
   - `MATCHED` joins a live series.
   - `PENDING` is still collected and waits for its live series.
     It is not written.
     Rerun `snapshot-labels` and `plan` after the time in `labels-report.html`.
     It stays `PENDING` on every rerun until its live series appears.
     Interface history left under the old path after a `storeByForeignSource` switch is not `PENDING` once its series is live under the new path.
     `plan --no-pending` disables the rule.
   - `ORPHAN_COMPLETE` has no live series and carries every configured meta tag.
   - `ORPHAN_PARTIAL` has no live series and misses some tags.
     The report lists them.
     `--skip-partial` leaves these entries out.
     With `storeByIfAlias`, node tags and categories come only from series in the same alias directory.
     Otherwise they stay unresolved.
   - `ORPHAN_MINIMAL` belongs to a node that no longer exists.
     It gets the labels `__name__`, `resourceId`, `mtype`.
   - `AMBIGUOUS` data sources match more than one live series and are skipped.
   - `MTYPE_MISMATCH` data sources match a live series whose `mtype` label contradicts the RRD data source type, and are skipped.

   `--skip-orphans` leaves out every `ORPHAN_*` class, not only `ORPHAN_MINIMAL`.

   `plan` writes `labels-report.html` next to `--out`.
   `--report` changes the path.
   Open `labels-report.html` before backfilling.
   `not-migrated.txt` lists every data source or file that will not be written, with its class and the reason.

   `plan`, `backfill` and `snapshot-labels` exit 1 when `--opennms-home` is not a directory.
   Only `plan` has `--opennms-url` and the OpenNMS password options.
   `plan` also exits 1 when the URL does not answer the OpenNMS REST API, or when the password is blank.
   The password comes from `--opennms-password-file` or `RRDLIFT_OPENNMS_PASSWORD`, never from the command line.
6. Backfill; rerun the same command to resume after an interruption:
   ```
   rrdlift backfill --plan plan.json --write-url http://prometheus:9090/api/v1/write --read-url http://prometheus:9090 --opennms-home /opt/opennms --rate 20000
   ```
   `--rate` counts the samples of every request, so a batch resent after a 429, 5xx or network error is charged again.
   Before each pass backfill re-reads a sample of live series (`--canary`, default 50) and checks the meta-tag config.
   It stops with exit 1 when either changed since the snapshot.
   It also stops when a live series appeared for a planned orphan.
   A live series for a `PENDING` resource does not stop the backfill.
   Backfill prints how many sampled pending resources now have one, so you can rerun `snapshot-labels` and `plan` after it.
   A series counts as live only with samples after the cutover, so rrdlift's own earlier writes do not trigger this.
   `--canary 0` disables both canaries.
   A `--canary` above 0 needs `--read-url`.
   This is a change from rrdlift 0.1, where `backfill` ran without `--read-url`.
   Pass `--read-url`, or `--canary 0`.
   `--skip-config-check` skips the config check.
   After each run backfill reports how many planned files are done in both passes, counted from the checkpoint.
   Exit code 0 means every planned file is done in both passes.
   Exit code 1 means some files are not done yet, or the run aborted on a local error such as an unwritable state directory.
   A plain rerun does not retry failed files and still exits 1.
   Use `--retry-failed` to retry the failed files.
   It retries failed files only.
   Files whose planned labels changed are picked up by a plain `backfill` run.
   Backfill rewrites them and logs how many.
   Remote write cannot delete, so the series under the old labels remain in the backend.
   Checkpoint lines written by rrdlift 0.1 carry no label hash, so backfill never rewrites those files.
   Delete `state/` to force a rewrite.
   Exit code 2 means paused because the backend was unavailable or rejected the credentials (HTTP 401 or 403).
   Every command exits 64 on invalid options.
7. Verify:
   ```
   rrdlift verify --plan plan.json --read-url http://prometheus:9090
   ```
   Verify first reports how many planned files are done in both passes and lists up to 20 that are not.
   It then prints the not-migrated counts per class under `NOT MIGRATED (by plan):`.
   Then it reads a sample of files back and compares them.
   It exits 1 on any mismatch or any file not done, and 0 otherwise.
   Not-migrated entries do not change the exit code.
   Verify compares the backend with rrdlift's own sample generator, not with an independent reconstruction of the RRD files.
   `--tolerance` is relative.
   For counters the allowed delta error is the tolerance times the counter value.
   VictoriaMetrics needs `--tolerance 1e-11`.
   A backfill finished by an rrdlift build from before 2026-12-16 holds one sample per coarse row.
   Verify reports the missing ones.
   Rerun `backfill` with a fresh `--state-dir` to write them, and pass the same `--state-dir` to `verify`.
8. Run `rrdlift verify --plan plan.json --read-url http://prometheus:9090 --all`.
   Cutover is complete when it exits 0.
   By default verify samples only 1% of files plus every file that needed a retry.
   Review `not-migrated.txt` before archiving or deleting `share/rrd`, because nothing listed there is in the backend.
   Until then `share/rrd` is your rollback path.

## Sizing

`snapshot-labels` and `plan` hold the live label index and the whole plan in memory, so their heap grows with the number of RRD files.
`backfill`, `verify` and `explain` read `plan.json` one RRD file at a time, so their heap stays small at any repository size.

Peak heap after garbage collection, measured with 8 data sources per file and a year of history:

| RRD files | `snapshot-labels` | `plan` | `-Xmx` for `plan` |
|---|---|---|---|
| 10,000 | 57 MiB | 225 MiB | `1g` |
| 100,000 | 1.4 GiB | 2.3 GiB | `4g` |
| 1,000,000 | 13.5 GiB | 22.1 GiB | `28g` |

At 1,000,000 files `backfill` peaked at 260 MiB and `verify` at 672 MiB, so `-Xmx2g` is enough for both.
Since coarse rows are written at the base step, `backfill` peaked at 351 MiB and `verify` at 557 MiB at 10,000 files, with `-Xmx2g`.
Each pass reads `plan.json` again: 43 s for an 8.7 GB plan.
A `plan.json` written by an older rrdlift is loaded whole and needs about four times its size in heap.
Rerun `plan` to get a plan that streams.

`plan` can run on another machine that sees `share/rrd` at the same absolute path, because `plan.json` stores absolute paths.
The process needs about 2 GiB of memory beyond `-Xmx`.
Without `-Xmx` the JVM takes a quarter of the RAM or of the container memory limit.
Pass the heap to the jar as `java -Xmx28g -jar rrdlift_*.jar` and to the container as `docker run -e JAVA_TOOL_OPTIONS=-Xmx28g`.

`--threads 16 --batch-samples 10000` backfilled 10,000 files in 2 min 53 s, against 4 min 31 s with the defaults of 4 threads and 2000 samples.
At a million files the backend set the pace.
VictoriaMetrics used about 10 cores to index a year of history per day while rrdlift used one.
`plan` time grows faster than the file count: 48 s for 10,000 files, 11 min for 100,000 and 1 h 52 min for 1,000,000.

## Explaining one series

`rrdlift explain` prints the class, the labels and the source of each label for one resource.
```
rrdlift explain --plan plan.json snmp/1/eth0-0011/mib2-interfaces
```
Add `--ds <name>` to show one data source.
It exits 1 when the resource is not in the plan.

## Build

```
make setup        # pinned toolchain through mise (https://mise.jdx.dev)
make build        # build/rrdlift-<version>.jar
make test         # unit and integration tests; the integration tests need Docker
make check        # the PR gate: fmt-check, lint, test, build
make image        # container image rrdlift:<version> from the jar make build left
```

Run `make help` for every target.

## License

AGPL-3.0-or-later.
Parts are derived from OpenNMS (`NewtsConverter`) and the OpenNMS Prometheus remote-write plugin (`CortexTSS`).

[CONTRIBUTING.md](CONTRIBUTING.md) covers the DCO and AI-assisted contributions.
[RELEASING.md](RELEASING.md) covers releases and signature verification.
