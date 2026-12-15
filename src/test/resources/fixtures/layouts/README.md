# Storage-layout fixtures

These trees were written by Horizon 36.0.4 (RRDtool, aarch64) in the #7 storage-layout lab on 2026-09-30.
The agents were snmpsim Net-SNMP simulators on private lab addresses, so the trees hold no customer data.

| Directory | storeByForeignSource | storeByGroup |
|---|---|---|
| `fs-group` | true | true |
| `fs-metric` | true | false |
| `id-group` | false | true |
| `id-metric` | false | false |

Each tree keeps one node-level group (`ucd-loadavg`), the `mib2-X-interfaces` data of `eth0` and `eth2`, and `response/<ip>/icmp` of node `router-a`.
`eth2` was removed from the agent before the cutover, so it has no live series.
`ds.properties` lists only the groups kept here.

`labels-prometheus.json` holds the label sets the Prometheus remote-write plugin wrote live for these resources, taken from `rrdlift snapshot-labels`.
`opennms/etc/opennms.properties.d/zz-lab.properties` is the lab's layout and meta-tag configuration.

## Horizon 37.0.0 trees, 2026-12-15

These trees were written by Horizon 37.0.0 (RRDtool, x86_64) in the second #7 lab on 2026-12-15.
The agents were Net-SNMP containers on private lab addresses with dummy interfaces, so the trees hold no customer data.

| Directory | storeByForeignSource | storeByGroup | storeByIfAlias |
|---|---|---|---|
| `fs-group-alias` | true | true | true |
| `id-metric-alias` | false | false | true |
| `fs-switch` | false, then true on the same install | true | false |

Each tree keeps node `router-a`: its load averages, the `ifHCInOctets` and `ifHCOutOctets` data of the interfaces `uplink` and `spare`, and `response/<ip>/icmp`.
In the alias trees `uplink` has the ifAlias `uplink-router-a` and collectd ran with `domain=labdomain`.
OpenNMS wrote that interface twice: under the node and under `snmp/labdomain/uplink-router-a`.
`spare` has no ifAlias.
The alias trees also keep `snmp/labdomain/uplink-router-b`, so a test can check that tags never cross from one node's alias directory to another.
`fs-switch` keeps `snmp/1/ucd-loadavg`, router-a's history from before the switch, next to the new `snmp/fs/lab/router-a` tree.
Its old interface directories are left out.
