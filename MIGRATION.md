# Production cutover from RRDtool to Mimir

This runbook moves an OpenNMS Horizon 37.0.0 installation from RRDtool or JRobin to Grafana Mimir.
rrdlift copies the history.
OpenNMS writes new data through the Prometheus remote-write plugin.

Each phase has steps, a gate to pass before the next phase, and a rollback with its data cost.
Read the whole file, including [Risks and how to prepare](#risks-and-how-to-prepare), before you book a maintenance window.

## Before you start

### Scope

- OpenNMS Horizon 37.0.0.
- The Prometheus remote-write plugin 2.2.0 that ships with Horizon 37.0.0.
  Do not install a different version from a `.kar` file during the migration.
  Horizon then starts the highest version it finds, and a plugin change can change the labels it writes.
- Grafana Mimir.
  The setting names below are from Mimir 3.2.
- Users read graphs in Grafana through a Prometheus data source that queries Mimir.
  OpenNMS graphs and Helm dashboards read through the OpenNMS integration layer and are not covered here.

### Prerequisites

- A dedicated Mimir tenant that only OpenNMS writes to: the production tenant.
  Phase 0 sets a year-long out-of-order window and raises limits on it.
  Other writers in the same tenant would get those settings too, and the sizing below would undercount.
- A second Mimir tenant you can throw away: the rehearsal tenant.
- Mimir runs with multi-tenancy enabled (`multitenancy_enabled: true`, the default).
  With it disabled, Mimir ignores the tenant header and stores every write in one `anonymous` tenant.
  The rehearsal and production tenants are then the same, and the phase 1 cleanup would delete production data.
  Phase 0 checks this.
- A filesystem snapshot for `share/rrd` on ZFS, btrfs or thin LVM, or disk space for two full copies of it.
  The rehearsal needs one copy and the cutover another.
  The T_cut copy must survive the whole soak of 62 days or more.
  Do not use a classic (thick) LVM snapshot for it.
  It becomes invalid once its copy-on-write space fills, and a rollback rewrites every RRD file every few minutes.
- The rrdlift jar or image on a host that can read those copies and reach Mimir.

### Why a hard cutover

OpenNMS reads from one time series strategy only.
Horizon can write to RRD and to the plugin in parallel, but only while RRD is the strategy.
With `org.opennms.timeseries.strategy=integration`, RRD receives nothing.

A long dual write into the production tenant does not make the switch safer:

- RRD keeps 5-minute rows for 7 days by default.
  Every day RRD stays primary, one more day of 5-minute history ages into hourly averages before you can copy it.
- rrdlift copies every row up to the file's last update.
  Files that are still written overlap the live samples in Mimir.
  For counters, rrdlift's synthetic counters would sit next to the real ones, and `rate()` would report false resets.
- A rollback after the switch leaves the same gap in RRD either way.

So this runbook rehearses with dual write into the rehearsal tenant, then switches in one restart.
The RRD files freeze at that moment, and rrdlift backfills from a copy of them.

### Names used below

| Name | Meaning |
|---|---|
| `MIMIR` | Mimir base URL, for example `http://mimir:8080` |
| `TENANT` | The production tenant |
| `REHEARSAL_TENANT` | The rehearsal tenant |
| `REHEARSAL_COPY` | Snapshot or copy of `share/rrd` used in phase 1 |
| `TCUT_COPY` | Snapshot or copy of `share/rrd` taken at the cutover: the T_cut copy |
| `OPENNMS_HOME` | OpenNMS install directory, usually `/opt/opennms` |
| `WORK` | rrdlift working directory of the current phase: `plan.json`, `labels-prometheus.json`, its `.meta.json` and `state/` |
| T_cut | The time OpenNMS stops for the cutover |
| dual-write mode | `strategy=rrd` with the plugin writing to Mimir in parallel |

rrdlift writes to `$MIMIR/api/v1/push` and reads from `$MIMIR/prometheus`.
rrdlift writes its files into the current directory.
Run it from `$WORK` on persistent storage, and mount `$WORK` as a volume when you use the container image.
Use a new, empty `$WORK` for each phase.
A `state/` left over from phase 1 can mark every file of phase 3 as done.

rrdlift never reads the live `share/rrd` in this runbook.
OpenNMS keeps writing to it in dual-write mode, and those rows would overlap Mimir.
`--rrd-dir` defaults to `/opt/opennms/share/rrd`, the live directory of a default install.
The runbook never uses that default: every command that reads RRD files passes `--rrd-dir`.
An unset variable expands to an empty string, and rrdlift then reads the current directory without a warning.
Run `set -u` in a new shell kept for the runbook, so an unset or misspelled variable stops the command before rrdlift starts.
`set -u` stays on until that shell ends or you run `set +u`.
```sh
set -u
```

## Phase 0: Prepare

**Steps**

1. Configure the production tenant in the Mimir runtime overrides:

   | Setting | Value | Why |
   |---|---|---|
   | `out_of_order_time_window` | at least `400d` | rrdlift writes samples as old as your oldest RRD row, usually one year. |
   | `compactor_blocks_retention_period` | longer than the out-of-order window, or `0` to keep forever | Backfilled blocks must not be deleted on arrival. |
   | `past_grace_period` | `0` (disabled) or longer than the out-of-order window | A shorter value rejects old samples. |
   | `ingestion_rate` and `ingestion_burst_size` | live rate plus the backfill `--rate`, with headroom | The defaults (10000 samples/s, burst 200000) are below a typical backfill. |
   | `max_global_series_per_user` | planned data sources plus 20 % | The default of 150000 is small for a large OpenNMS. Size it from the phase 1 plan. |
   | `query_ingesters_within` | `0` until phase 3 passes and the backfilled blocks are in storage | Mimir returns old samples only after it ships their block to storage, which takes hours. Without this, `preflight` and `verify` report accepted samples as missing. |

2. Configure the rehearsal tenant with the same values.
   The phase 1 throughput test needs them.
3. Check that the production tenant accepts old samples:
   ```sh
   OLDEST=$(( $(date +%s) - 400 * 86400 ))
   rrdlift preflight --oldest-epoch "$OLDEST" --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$TENANT"
   ```
   The probe writes one series named `rrdlift_probe` into the tenant.
4. Within the hour after step 3, check that the two tenants are separate:
   ```sh
   curl -s -H "X-Scope-OrgID: $TENANT" "$MIMIR/prometheus/api/v1/query" --data-urlencode 'query=count(last_over_time(rrdlift_probe[1h]))'
   curl -s -H "X-Scope-OrgID: $REHEARSAL_TENANT" "$MIMIR/prometheus/api/v1/query" --data-urlencode 'query=count(last_over_time(rrdlift_probe[1h]))'
   ```
   The production tenant must return one result, such as `"result":[{"metric":{},"value":[1797198200.471,"1"]}]`.
   That proves the query works.
   The rehearsal tenant must return `"result":[]`.
   If it returns the probe too, the tenants share storage: enable multi-tenancy in Mimir before you go on.
5. Back up `$OPENNMS_HOME/etc`.
6. Make `timeseries.properties` the only place that sets the strategy:
   ```sh
   grep -rn 'org.opennms.timeseries.strategy' "$OPENNMS_HOME/etc"
   ```
   Remove every match outside `$OPENNMS_HOME/etc/opennms.properties.d/timeseries.properties`.
   Then make sure that file contains the line `org.opennms.timeseries.strategy=rrd`.
   Keep every other line in it, such as `org.opennms.rrd.*` settings for JRobin or jrrd2.
   Phases 2 and 3 change only the strategy line.
7. Add the meta tags you want on the series (`org.opennms.timeseries.tin.metatags.*`) to the same file.
   The plugin writes them in the rehearsal and after the cutover.
8. Add two Grafana data sources of type Prometheus, URL `$MIMIR/prometheus`, one with header `X-Scope-OrgID: $REHEARSAL_TENANT` and one with `X-Scope-OrgID: $TENANT`.
9. Tell users about:
   - the restart gap in phase 2, usually a few minutes;
   - the resolution of the migrated history: 5 minutes for the last 7 days, hourly to 62 days, daily to a year with the default RRAs;
   - that the 1-day MIN and MAX archives are not migrated.
10. Agree on the rollback criteria for phases 2 and 3, the soak period, and who accepts `not-migrated.txt`.
   See [Before you book the window](#before-you-book-the-window).

**Gate**

- `rrdlift preflight` exits 0.
- In step 4, the production tenant returns the probe and the rehearsal tenant returns `"result":[]`.
- The decisions in step 10 are written down.

**Rollback**

Nothing has changed in OpenNMS.
Data cost: none.

## Phase 1: Rehearse

Run this for 14 days.
Two weeks cover two weekly traffic cycles, including any weekend batch jobs.

**Steps**

1. Turn on dual write.
   Leave `org.opennms.timeseries.strategy` at `rrd` and boot the time series API:
   ```sh
   echo 'opennms-timeseries-api' > "$OPENNMS_HOME/etc/featuresBoot.d/timeseries.boot"
   echo 'opennms-plugins-prometheus-remotewrite' > "$OPENNMS_HOME/etc/featuresBoot.d/prometheus-remotewrite.boot"
   ```
2. Point the plugin at the rehearsal tenant:
   ```sh
   cat > "$OPENNMS_HOME/etc/org.opennms.plugins.tss.prometheus.cfg" <<EOF
   writeUrl=$MIMIR/api/v1/push
   readUrl=$MIMIR/prometheus/api/v1
   organizationId=$REHEARSAL_TENANT
   EOF
   ```
   The plugin's other settings keep their defaults.
   If you already have this file, change only these three lines.
3. Restart OpenNMS.
4. Watch the plugin's `samplesLost` meter with a check that does not depend on Mimir.
   `opennms-cortex:stats` in the Karaf shell prints it, and an external JMX scrape of `org.opennms.plugins.tss.prometheus:name=samplesLost,type=meters` can alert on it.
   If OpenNMS collects the meter itself, the samples go to Mimir after the cutover, and a Mimir outage hides the alert meant for it.
5. After one collection cycle of your longest collection interval, take `$REHEARSAL_COPY` as a snapshot or copy of `$OPENNMS_HOME/share/rrd`.
   `snapshot-labels` counts a series as live only if it has samples newer than the newest file in `--rrd-dir`.
   The live directory keeps moving that time forward, so rrdlift would find no live series in it.
6. Wait one more collection cycle, then plan against the rehearsal tenant from a new, empty `$WORK`:
   ```sh
   cd "$WORK"
   rrdlift preflight --rrd-dir "$REHEARSAL_COPY" --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT"
   rrdlift snapshot-labels --rrd-dir "$REHEARSAL_COPY" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT" --opennms-home "$OPENNMS_HOME"
   rrdlift plan --rrd-dir "$REHEARSAL_COPY" --labels labels-prometheus.json --opennms-home "$OPENNMS_HOME" --opennms-url http://opennms:8980/opennms --opennms-password-file ~/.opennms-pass
   ```
7. Open `labels-report.html` and `not-migrated.txt`.
   Fix the causes of `AMBIGUOUS`, `MTYPE_MISMATCH` and `ORPHAN_PARTIAL` entries where you can, and rerun the commands above.
   A fix may change meta tags or the collection configuration.
   That is fine during the rehearsal, but restart the 14 days after such a change.
   The number of planned data sources is the number of active series after the cutover.
   Check `max_global_series_per_user` on the production tenant against it.
8. Optional: measure backfill throughput into the rehearsal tenant.
   ```sh
   rrdlift backfill --plan plan.json --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT" --opennms-home "$OPENNMS_HOME" --rate 20000
   ```
   Raise `--rate` while the Mimir distributors and ingesters stay healthy, and note the value for phase 3.
   Retries count against `--rate`, so take the value from a run without 429 or 5xx answers.
   Do not use `verify` as a gate here.
   The copy overlaps the rehearsal's live samples, so mismatches are expected.

**Gate**

- `samplesLost` stays at 0 for the whole rehearsal.
- The Mimir distributors reject nothing for the rehearsal tenant: no 4xx or 429 responses.
- The active series in the rehearsal tenant match the plan's count of matched data sources.
- OpenNMS collection takes no longer than before dual write.
- The Grafana dashboards users need work against the rehearsal tenant data source.

From the gate until phase 3 passes, freeze the meta tags, the collection configuration and the plugin version.
A change splits series into two label sets, and rrdlift's drift guard stops the backfill when it sees one.

**Rollback**

Stop dual write.
Removing the boot files alone is not enough.
OpenNMS installs boot features but never uninstalls them, so the plugin keeps writing after a restart.
```sh
rm "$OPENNMS_HOME/etc/featuresBoot.d/timeseries.boot" "$OPENNMS_HOME/etc/featuresBoot.d/prometheus-remotewrite.boot"
```
Then, in the Karaf shell:
```
feature:uninstall opennms-plugins-prometheus-remotewrite
feature:uninstall opennms-timeseries-api
feature:list -i | grep '(timeseries|remotewrite)'
feature:list | grep '(timeseries|remotewrite)'
```
`feature:uninstall` may print an error or close the session, so trust only the last two commands.
The first of the two must print nothing.
The second must list `opennms-timeseries-api` and `opennms-plugins-prometheus-remotewrite` as `Uninstalled`, which shows the pattern matches.
Karaf's `grep` has no `-E` option, so keep the parentheses.
The writes stop as soon as the uninstall finishes and stay stopped after a restart.
RRD stayed the strategy all along.
Data cost: none.

**When the gate passes**

1. Stop the rehearsal writes exactly as in the rollback above, including both `feature:uninstall` commands.
   Otherwise the plugin keeps filling the rehearsal tenant until the cutover.
2. Delete the rehearsal tenant's data, or let its retention expire.
   First rerun `rrdlift preflight` and the tenant check from phase 0, steps 3 and 4.
   The probe from phase 0 is older than the one-hour window by now.
   Do not call `delete_tenant` if the rehearsal tenant returns the probe: the tenants share storage, and the call would delete production data.
   Stop before phase 2.
   The rehearsal writes, and any rehearsal backfill, then sit in the production series.
   Find out when isolation broke and how to remove that data before you cut over.
   ```sh
   curl -X POST -H "X-Scope-OrgID: $REHEARSAL_TENANT" "$MIMIR/compactor/delete_tenant"
   curl -H "X-Scope-OrgID: $REHEARSAL_TENANT" "$MIMIR/compactor/delete_tenant_status"
   ```
   Check the header twice.
   This call deletes every block of the tenant it names.
3. Delete `$REHEARSAL_COPY` and the phase 1 `$WORK`.

## Phase 2: Cut over

Run this in a maintenance window.

**Steps**

1. Stop OpenNMS and write down the time as T_cut.
2. Switch the strategy and point the plugin at the production tenant:
   ```sh
   sed -i 's/^org.opennms.timeseries.strategy=.*/org.opennms.timeseries.strategy=integration/' "$OPENNMS_HOME/etc/opennms.properties.d/timeseries.properties"
   grep -rn 'org.opennms.timeseries.strategy' "$OPENNMS_HOME/etc"
   echo 'opennms-timeseries-api' > "$OPENNMS_HOME/etc/featuresBoot.d/timeseries.boot"
   echo 'opennms-plugins-prometheus-remotewrite' > "$OPENNMS_HOME/etc/featuresBoot.d/prometheus-remotewrite.boot"
   sed -i "s/^organizationId=.*/organizationId=$TENANT/" "$OPENNMS_HOME/etc/org.opennms.plugins.tss.prometheus.cfg"
   grep '^organizationId=' "$OPENNMS_HOME/etc/org.opennms.plugins.tss.prometheus.cfg"
   ```
   The first `grep` must print exactly one line, ending in `=integration`.
   The last line must print the production tenant.
   If the plugin still names the rehearsal tenant, every live sample lands in the wrong tenant.
3. Start OpenNMS.
4. Right after the start, take `$TCUT_COPY` as a read-only snapshot or copy of `$OPENNMS_HOME/share/rrd`.
   The files stopped changing at T_cut, so taking it now does not lengthen the restart.
   Take it before any rollback, because a rollback starts writing to `share/rrd` again.
   Keep it at the same path until phase 4 ends: `plan.json` records the directory it was built from.

**Gate**

- Within one collection cycle of your longest interval, live series appear in Grafana through the production tenant data source.
- `samplesLost` stays at 0.

**Rollback**

Go back to dual-write mode.
Keep both boot files and the plugin pointed at the production tenant, set the strategy back, and restart OpenNMS:
```sh
sed -i 's/^org.opennms.timeseries.strategy=.*/org.opennms.timeseries.strategy=rrd/' "$OPENNMS_HOME/etc/opennms.properties.d/timeseries.properties"
```
The other lines of `timeseries.properties`, such as JRobin settings, are unchanged, so RRD resumes in the same files.
Mimir keeps receiving live data, so it stays complete from T_cut onward.
Data cost: RRD has a gap from T_cut to the rollback.
Those samples stay in Mimir.

**Cutting over again after a rollback**

Set the strategy back to `integration` and restart.
Do not take a new copy and do not plan against the live `share/rrd`: it overlaps Mimir after T_cut.
The T_cut copy stays the only source of history, and phase 3 runs or resumes against it with the same `plan.json`.

## Phase 3: Backfill and verify

**Steps**

Wait one collection cycle of your longest interval after the start in phase 2.
Then follow steps 3 to 8 of the [README workflow](README.md#workflow) against the production tenant, from a new, empty `$WORK`.
Two things differ from the README:

- every command that reads RRD files gets `--rrd-dir "$TCUT_COPY"`;
- every command that talks to Mimir gets `--org-id "$TENANT"`.

```sh
cd "$WORK"
rrdlift preflight --rrd-dir "$TCUT_COPY" --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$TENANT"
rrdlift snapshot-labels --rrd-dir "$TCUT_COPY" --read-url "$MIMIR/prometheus" --org-id "$TENANT" --opennms-home "$OPENNMS_HOME"
rrdlift plan --rrd-dir "$TCUT_COPY" --labels labels-prometheus.json --opennms-home "$OPENNMS_HOME" --opennms-url http://opennms:8980/opennms --opennms-password-file ~/.opennms-pass
rrdlift backfill --plan plan.json --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$TENANT" --opennms-home "$OPENNMS_HOME" --rate 20000
rrdlift verify --plan plan.json --read-url "$MIMIR/prometheus" --org-id "$TENANT" --all
```

Use the `--rate` you measured in phase 1, or 20000 if you skipped the test.
The backfill shares the tenant's ingestion limit with live data, so leave headroom.
Rerun `backfill` to resume after an interruption.
Its exit codes are described in the README.
Keep `$WORK` with the T_cut copy until phase 4 ends: a re-cutover resumes with the same `plan.json` and `state/`.

If `not-migrated.txt` lists `PENDING` entries, their live series had not appeared when `snapshot-labels` ran.
Rerun `snapshot-labels` and `plan`, then `backfill`, until no `PENDING` entry is left.

**Gate**

- `rrdlift verify --all` exits 0.
- `not-migrated.txt` has no `PENDING` entry.
  `verify` ignores not-migrated entries, so it does not catch these.
  `PENDING` entries are not losses to accept: they are data still to be written.
- The person named in phase 0 has reviewed and accepted `not-migrated.txt`.
  Nothing listed there is in Mimir.

**When the gate passes**

Remove the `query_ingesters_within` override for the production tenant, so it falls back to the global value.
With `0`, every query on the tenant also reads from the ingesters, which costs query performance.
Wait until Mimir has shipped the backfilled blocks to storage, which takes hours, before you remove it.
Until then the history is visible only through the ingesters, and Grafana would show none of it.
After you remove it, check a sample of files:
```sh
cd "$WORK"
rrdlift verify --plan plan.json --read-url "$MIMIR/prometheus" --org-id "$TENANT" --sample 5
```
If it reports that every mismatch is a missing sample, the blocks are not in storage yet.
Set the override back to `0`, wait longer, and try again.
The data is not lost.

**Rollback**

Same as phase 2: back to dual-write mode.
A failed or partial backfill does not touch live data.
After a new cutover, set `query_ingesters_within` to `0` again, then rerun the same `backfill` command to resume.
Data cost: RRD has a gap from T_cut to the rollback.
Those samples stay in Mimir.

## Phase 4: Soak and retire RRD

**Steps**

1. Keep `$OPENNMS_HOME/share/rrd` and the T_cut copy for at least 62 days.
   That covers the hourly archive, so any doubt about recent history can still be checked against RRD.
2. When the soak ends without a rollback, archive or delete the T_cut copy, then `share/rrd`.

**Gate**

The soak period agreed in phase 0 has passed and nobody has asked for a rollback.

**Rollback**

A rollback to RRD needs `share/rrd`, and works as described in phase 2 until `share/rrd` is archived or deleted.
A new backfill needs the T_cut copy.
Deleting the T_cut copy is the point of no return for the history.
Data cost: after that point, history that is missing from Mimir cannot be backfilled again.

## Risks and how to prepare

| Risk | Likelihood | Impact | How you notice | How to prepare |
|---|---|---|---|---|
| Mimir unavailable or throttling after the cutover | Medium | High: once the plugin's retries run out, live samples are dropped. RRD would have kept them. | `samplesLost` rises, distributors return 5xx or 429. | Run Mimir highly available, keep the ingestion limits well above the rehearsal peak, alert on `samplesLost` with a check that does not depend on Mimir. |
| Out-of-order window, past grace period or retention too short | Medium | High: the backfill is rejected, or old blocks are deleted after upload. | `rrdlift preflight` exits 1. | Set the phase 0 values and run `preflight` before the window. |
| Backfill load competes with live ingest | Medium | Medium: live samples get throttled while the backfill runs. | 429 responses, `samplesLost` rises during the backfill. | Use the `--rate` measured in phase 1, keep ingestion limits above live plus backfill rate. |
| Label drift | Low | High: one series splits into two label sets, and history no longer joins live data. | `rrdlift backfill` exits 1 and reports the drift guard or canary. | Freeze meta tags, collection configuration and the plugin version from the phase 1 gate until phase 3 passes. |
| Coarse history looks sparse in Grafana | High | Low: hourly and daily samples older than 7 days show as dots or gaps at short query steps, because PromQL looks back only 5 minutes. | Panels over long ranges look broken after the backfill. | Set the panel or data source minimum interval to the sample spacing for long ranges. The rehearsal holds only live data, so check this after phase 3. |
| Tenants share storage | Low | High: the phase 1 cleanup deletes production data. | The rehearsal tenant returns `rrdlift_probe` in the phase 0 check. | Enable multi-tenancy in Mimir. Rerun the check before `delete_tenant`. |
| Restart gap | Certain | Low: gauge samples of the restart minutes are lost. Counters span the gap. | A short gap in every graph at T_cut. | Keep the window short. Have the configuration changes ready before you stop OpenNMS. |
| Late rollback | Low | Medium: RRD has a gap from T_cut to the rollback. The data stays in Mimir. | The rollback decision itself. | Agree on the rollback criteria before phase 2. |
| Losing the T_cut copy | Low | High: after a rollback the live `share/rrd` overlaps Mimir and cannot be backfilled, so missing history is gone. | `ls "$TCUT_COPY"` fails before a rollback or a resumed backfill. | Keep the T_cut copy read-only, at the same path, until phase 4 ends. |
| Values that differ from RRD on purpose | Certain | Low | `not-migrated.txt` and the README precision note. | Tell users that the 1-day MIN and MAX archives are not migrated, and that 32-bit counters wrap at 2^32 - 1 as RRDtool stored them. |

### Before you book the window

- [ ] Rollback criteria for phases 2 and 3 are written down, with who decides.
- [ ] The soak period is agreed: at least 62 days.
- [ ] One person owns accepting `not-migrated.txt`.
- [ ] The production tenant is dedicated to OpenNMS, and its limits are set.
- [ ] Snapshot capability or disk space for the T_cut copy is in place.
- [ ] The phase 1 gate passed, and the measured `--rate` is noted.
- [ ] Users know about the restart gap, the history resolution and the missing MIN and MAX.
