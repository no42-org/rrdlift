# Production cutover from RRDtool to Mimir

This runbook moves an OpenNMS Horizon 37.0.0 installation from RRDtool or JRobin to Grafana Mimir.
rrdlift copies the history.
OpenNMS writes new data through the Prometheus remote-write plugin.

Each phase has steps, a gate to pass before the next phase, and a rollback with its data cost.
Read the whole file, including [Risks and how to prepare](#risks-and-how-to-prepare), before you book a maintenance window.

## Before you start

### Scope

- OpenNMS Horizon 37.0.0.
- Prometheus remote-write plugin 2.2.0 or later.
  It is built against integration API 2.0.0, and Horizon 37.0.0 ships 2.0.1.
- Grafana Mimir.
  The setting names below are from Mimir 3.2.
- Users read graphs in Grafana through a Prometheus data source that queries Mimir.
  OpenNMS graphs and Helm dashboards read through the OpenNMS integration layer and are not covered here.

### Prerequisites

- A dedicated Mimir tenant that only OpenNMS writes to: the production tenant.
  Phase 0 sets a year-long out-of-order window and raises limits on it.
  Other writers in the same tenant would get those settings too, and the sizing below would undercount.
- A second Mimir tenant you can throw away: the rehearsal tenant.
- A filesystem snapshot (LVM, ZFS, btrfs) for `share/rrd`, or disk space for two full copies of it.
  The rehearsal needs one copy and the cutover another.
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
| T_cut | The time OpenNMS stops for the cutover |
| dual-write mode | `strategy=rrd` with the plugin writing to Mimir in parallel |

rrdlift writes to `$MIMIR/api/v1/push` and reads from `$MIMIR/prometheus`.
rrdlift never reads the live `share/rrd` in this runbook.
OpenNMS keeps writing to it in dual-write mode, and those rows would overlap Mimir.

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

2. Configure the rehearsal tenant with the same values.
   The phase 1 throughput test needs them.
3. Check that the production tenant accepts old samples:
   ```sh
   OLDEST=$(( $(date +%s) - 400 * 86400 ))
   rrdlift preflight --oldest-epoch "$OLDEST" --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$TENANT"
   ```
   The probe writes one series named `rrdlift_probe` into the tenant.
4. Back up `$OPENNMS_HOME/etc`.
5. Freeze the meta-tag settings (`org.opennms.timeseries.tin.metatags.*`) and the collection configuration until phase 3 passes.
   A change splits series into two label sets, and rrdlift's drift guard stops the backfill when it sees one.
6. Install the Prometheus remote-write plugin as its README describes, but do not configure it yet.
7. Add two Grafana data sources of type Prometheus, URL `$MIMIR/prometheus`, one with header `X-Scope-OrgID: $REHEARSAL_TENANT` and one with `X-Scope-OrgID: $TENANT`.
8. Tell users about:
   - the restart gap in phase 2, usually a few minutes;
   - the resolution of the migrated history: 5 minutes for the last 7 days, hourly to 62 days, daily to a year with the default RRAs;
   - that the 1-day MIN and MAX archives are not migrated.
9. Agree on the rollback criteria for phases 2 and 3, the soak period, and who accepts `not-migrated.txt`.
   See [Before you book the window](#before-you-book-the-window).

**Gate**

- `rrdlift preflight` exits 0.
- The decisions in step 9 are written down.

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
4. Collect the plugin's `samplesLost` meter, as the plugin README describes under its JMX collection snippet (`org.opennms.plugins.tss.prometheus:name=samplesLost,type=meters`).
5. After one collection cycle of your longest collection interval, take `$REHEARSAL_COPY` as a snapshot or copy of `$OPENNMS_HOME/share/rrd`.
   `snapshot-labels` counts a series as live only if it has samples newer than the newest file in `--rrd-dir`.
   The live directory keeps moving that time forward, so rrdlift would find no live series in it.
6. Wait one more collection cycle, then plan against the rehearsal tenant:
   ```sh
   rrdlift preflight --rrd-dir "$REHEARSAL_COPY" --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT"
   rrdlift snapshot-labels --rrd-dir "$REHEARSAL_COPY" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT" --opennms-home "$OPENNMS_HOME"
   rrdlift plan --rrd-dir "$REHEARSAL_COPY" --labels labels-prometheus.json --opennms-home "$OPENNMS_HOME" --opennms-url http://opennms:8980/opennms --opennms-password-file ~/.opennms-pass
   ```
7. Open `labels-report.html` and `not-migrated.txt`.
   Fix the causes of `AMBIGUOUS`, `MTYPE_MISMATCH` and `ORPHAN_PARTIAL` entries where you can, and rerun the two commands above.
   The number of planned data sources is the number of active series after the cutover.
   Check `max_global_series_per_user` on the production tenant against it.
8. Optional: measure backfill throughput into the rehearsal tenant.
   ```sh
   rrdlift backfill --plan plan.json --write-url "$MIMIR/api/v1/push" --read-url "$MIMIR/prometheus" --org-id "$REHEARSAL_TENANT" --opennms-home "$OPENNMS_HOME" --rate 20000
   ```
   Raise `--rate` while the Mimir distributors and ingesters stay healthy, and note the value for phase 3.
   Do not use `verify` as a gate here.
   The copy overlaps the rehearsal's live samples, so mismatches are expected.

**Gate**

- `samplesLost` stays at 0 for the whole rehearsal.
- The Mimir distributors reject nothing for the rehearsal tenant: no 4xx or 429 responses.
- The active series in the rehearsal tenant match the plan's count of matched data sources.
- OpenNMS collection takes no longer than before dual write.
- The Grafana dashboards users need work against the rehearsal tenant data source.

**Rollback**

Remove `$OPENNMS_HOME/etc/featuresBoot.d/timeseries.boot` and restart OpenNMS.
RRD stayed the strategy all along.
Data cost: none.

**When the gate passes**

1. Stop the rehearsal writes: remove `timeseries.boot` and restart OpenNMS.
2. Delete the rehearsal tenant's data, or let its retention expire:
   ```sh
   curl -X POST -H "X-Scope-OrgID: $REHEARSAL_TENANT" "$MIMIR/compactor/delete_tenant"
   curl -H "X-Scope-OrgID: $REHEARSAL_TENANT" "$MIMIR/compactor/delete_tenant_status"
   ```
   Check the header twice.
   This call deletes every block of the tenant it names.
3. Delete `$REHEARSAL_COPY`.

## Phase 2: Cut over

Run this in a maintenance window.

**Steps**

1. Stop OpenNMS and write down the time as T_cut.
2. Switch the strategy and point the plugin at the production tenant:
   ```sh
   echo 'org.opennms.timeseries.strategy=integration' > "$OPENNMS_HOME/etc/opennms.properties.d/timeseries.properties"
   echo 'opennms-timeseries-api' > "$OPENNMS_HOME/etc/featuresBoot.d/timeseries.boot"
   sed -i "s/^organizationId=.*/organizationId=$TENANT/" "$OPENNMS_HOME/etc/org.opennms.plugins.tss.prometheus.cfg"
   grep '^organizationId=' "$OPENNMS_HOME/etc/org.opennms.plugins.tss.prometheus.cfg"
   ```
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
Set `org.opennms.timeseries.strategy=rrd` in `timeseries.properties`, keep `timeseries.boot` and the plugin pointed at the production tenant, and restart OpenNMS.
Mimir keeps receiving live data, so it stays complete from T_cut onward.
Data cost: RRD has a gap from T_cut to the rollback.
Those samples stay in Mimir.

**Cutting over again after a rollback**

Set the strategy back to `integration` and restart.
Do not take a new copy and do not plan against the live `share/rrd`: it overlaps Mimir after T_cut.
The T_cut copy stays the only source of history, and phase 3 runs or resumes against it with the same `plan.json`.

## Phase 3: Backfill and verify

**Steps**

Follow steps 3 to 8 of the [README workflow](README.md#workflow) against the production tenant.
Two things differ from the README:

- every command that reads RRD files gets `--rrd-dir "$TCUT_COPY"`;
- every command that talks to Mimir gets `--org-id "$TENANT"`.

```sh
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

**Gate**

- `rrdlift verify --all` exits 0.
- The person named in phase 0 has reviewed and accepted `not-migrated.txt`.
  Nothing listed there is in Mimir.

**Rollback**

Same as phase 2: back to dual-write mode.
A failed or partial backfill does not touch live data.
After a new cutover, rerun the same `backfill` command to resume.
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

Possible until the T_cut copy is archived or deleted, as described in phase 2.
Deleting the T_cut copy is the point of no return.
Data cost: after that point, history that is missing from Mimir cannot be backfilled again.

## Risks and how to prepare

| Risk | Likelihood | Impact | How you notice | How to prepare |
|---|---|---|---|---|
| Mimir unavailable or throttling after the cutover | Medium | High: once the plugin's retries run out, live samples are dropped. RRD would have kept them. | `samplesLost` rises, distributors return 5xx or 429. | Run Mimir highly available, keep the ingestion limits well above the rehearsal peak, alert on `samplesLost`. |
| Out-of-order window, past grace period or retention too short | Medium | High: the backfill is rejected, or old blocks are deleted after upload. | `rrdlift preflight` exits 1. | Set the phase 0 values and run `preflight` before the window. |
| Backfill load competes with live ingest | Medium | Medium: live samples get throttled while the backfill runs. | 429 responses, `samplesLost` rises during the backfill. | Use the `--rate` measured in phase 1, keep ingestion limits above live plus backfill rate. |
| Label drift | Low | High: one series splits into two label sets, and history no longer joins live data. | `rrdlift backfill` exits 1 and reports the drift guard or canary. | Freeze meta tags and collection configuration from phase 0 until phase 3 passes. |
| Coarse history looks sparse in Grafana | High | Low: hourly and daily samples older than 7 days show as dots or gaps at short query steps, because PromQL looks back only 5 minutes. | Panels over long ranges look broken after the backfill. | Set the panel or data source minimum interval to the sample spacing for long ranges. The rehearsal holds only live data, so check this after phase 3. |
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
