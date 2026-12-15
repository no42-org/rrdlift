/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.no42.rrdlift.labels.LabelIndex;
import org.no42.rrdlift.opennms.MetaTagConfig;
import org.no42.rrdlift.repo.RepositoryWalker;
import org.no42.rrdlift.repo.WalkResult;
import org.no42.rrdlift.repo.WorkItem;
import org.no42.rrdlift.rrd.RrdOpener;

/**
 * A tree written by Horizon 37.0.0 that collected with storeByForeignSource=false, then true, in the 2026-12-15 #7
 * lab: node 1 is router-a, whose history before the switch stays under snmp/1.
 */
class SwitchedLayoutFixtureTest {

    static final Path ROOT = Path.of("src/test/resources/fixtures/layouts/fs-switch");
    static final String FS = "snmp/fs/lab/router-a";

    @Test
    void walkerFindsBothLayoutsSideBySide() throws Exception {
        WalkResult result = RepositoryWalker.walk(ROOT.resolve("rrd"));

        assertThat(result.skipped()).isEmpty();
        assertThat(result.items()).extracting(WorkItem::resourceId).containsOnly(
                "response/172.21.0.3/icmp", "snmp/1/ucd-loadavg", FS + "/ucd-loadavg",
                FS + "/uplink-469b622876d3/mib2-X-interfaces", FS + "/spare-3a97f77bc9a8/mib2-X-interfaces");
    }

    @Test
    void historyBeforeTheSwitchKeepsItsOldResourceIdAsAnOrphan() throws Exception {
        LabelIndex live = LabelIndex.load(ROOT.resolve("labels-prometheus.json"));
        Plan plan = Planner.plan(ROOT.resolve("rrd"), new RrdOpener(RrdOpener.Mode.NATIVE, null), live, null,
                new PlanOptions(false, false, false, MetaTagConfig.load(ROOT.resolve("opennms")), null));

        assertThat(plan.entries()).filteredOn(e -> !e.resourceId().startsWith("snmp/1/")).hasSize(live.all().size())
                .allSatisfy(e -> assertThat(e.entryClass()).isEqualTo(EntryClass.MATCHED));
        assertThat(plan.entries()).filteredOn(e -> e.resourceId().startsWith("snmp/1/")).hasSize(3)
                .allSatisfy(e -> {
                    assertThat(e.entryClass()).isEqualTo(EntryClass.ORPHAN_PARTIAL);
                    assertThat(e.labels()).containsEntry("resourceId", "snmp/1/ucd-loadavg");
                });
    }
}
