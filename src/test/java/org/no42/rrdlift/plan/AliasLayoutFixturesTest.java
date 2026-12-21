/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.no42.rrdlift.labels.LabelIndex;
import org.no42.rrdlift.opennms.MetaTagConfig;
import org.no42.rrdlift.repo.RepositoryWalker;
import org.no42.rrdlift.repo.WalkResult;
import org.no42.rrdlift.repo.WorkItem;
import org.no42.rrdlift.rrd.RrdOpener;

/** Trees written by Horizon 37.0.0 with storeByIfAlias in the 2026-12-15 #7 lab. */
class AliasLayoutFixturesTest {

    static final RrdOpener OPENER = new RrdOpener(RrdOpener.Mode.NATIVE, null);
    static final String ALIASED = "snmp/labdomain/uplink-router-a/mib2-X-interfaces";
    static final String ALIASED_B = "snmp/labdomain/uplink-router-b/mib2-X-interfaces";

    record Fixture(String layout, String node, String ip, String uplink, String spare) {
        @Override
        public String toString() {
            return layout;
        }
    }

    static Stream<Fixture> layouts() {
        return Stream.of(
                new Fixture("fs-group-alias", "snmp/fs/lab/router-a", "172.19.0.3", "eed147f9098a", "06335089b148"),
                new Fixture("id-metric-alias", "snmp/1", "172.20.0.4", "16cff991b630", "f2699b213722"));
    }

    static Path root(String layout) {
        return Path.of("src/test/resources/fixtures/layouts", layout);
    }

    static Plan plan(String layout, LabelIndex live) throws Exception {
        MetaTagConfig config = MetaTagConfig.load(root(layout).resolve("opennms"));
        return Planner.plan(root(layout).resolve("rrd"), OPENER, live, null,
                new PlanOptions(false, false, false, config, null));
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void walkerFindsAliasedAndPlainInterfaces(Fixture fixture) throws Exception {
        WalkResult result = RepositoryWalker.walk(root(fixture.layout()).resolve("rrd"));

        assertThat(result.skipped()).isEmpty();
        assertThat(result.items()).extracting(WorkItem::resourceId).containsOnly(
                "response/" + fixture.ip() + "/icmp", fixture.node() + "/ucd-loadavg", ALIASED, ALIASED_B,
                fixture.node() + "/uplink-" + fixture.uplink() + "/mib2-X-interfaces",
                fixture.node() + "/spare-" + fixture.spare() + "/mib2-X-interfaces");
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void planMatchesEveryLiveSeriesIncludingTheAliasDirectory(Fixture fixture) throws Exception {
        LabelIndex live = LabelIndex.load(root(fixture.layout()).resolve("labels-prometheus.json"));
        Plan plan = plan(fixture.layout(), live);

        assertThat(plan.entries()).hasSize(live.all().size())
                .allSatisfy(e -> assertThat(e.entryClass()).isEqualTo(EntryClass.MATCHED));
        assertThat(plan.entries()).filteredOn(e -> e.resourceId().equals(ALIASED))
                .extracting(PlanEntry::dsName).containsOnly("ifHCInOctets", "ifHCOutOctets");
        assertThat(plan.entries()).filteredOn(e -> e.resourceId().equals(ALIASED))
                .allSatisfy(e -> assertThat(e.labels()).containsEntry("resourceId", ALIASED)
                        .containsEntry("node", "router-a"));
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void orphanInAnAliasDirectoryTakesNodeTagsFromItsAliasDirectory(Fixture fixture) throws Exception {
        LabelIndex all = LabelIndex.load(root(fixture.layout()).resolve("labels-prometheus.json"));
        LabelIndex kept = new LabelIndex();
        all.all().stream()
                .filter(l -> !(ALIASED.equals(l.get("resourceId")) && "ifHCOutOctets".equals(l.get("__name__"))))
                .forEach(kept::add);
        Map<String, String> gone = all.all().stream()
                .filter(l -> ALIASED.equals(l.get("resourceId")) && "ifHCOutOctets".equals(l.get("__name__")))
                .findFirst().orElseThrow();

        PlanEntry orphan = plan(fixture.layout(), kept).entries().stream()
                .filter(e -> e.resourceId().equals(ALIASED) && e.dsName().equals("ifHCOutOctets"))
                .findFirst().orElseThrow();

        assertThat(orphan.entryClass()).isEqualTo(EntryClass.ORPHAN_COMPLETE);
        assertThat(orphan.labels()).isEqualTo(gone);
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void aliasDirectoryWithoutLiveSeriesTakesNoTagsFromAnotherNodesAliasDirectory(Fixture fixture) throws Exception {
        LabelIndex kept = new LabelIndex();
        LabelIndex.load(root(fixture.layout()).resolve("labels-prometheus.json")).all().stream()
                .filter(l -> !ALIASED.equals(l.get("resourceId")))
                .forEach(kept::add);

        List<PlanEntry> orphans = plan(fixture.layout(), kept).entries().stream()
                .filter(e -> e.resourceId().equals(ALIASED)).toList();

        assertThat(orphans).hasSize(2).allSatisfy(e -> {
            assertThat(e.entryClass()).isEqualTo(EntryClass.ORPHAN_PARTIAL);
            assertThat(e.labels()).doesNotContainKey("node").doesNotContainValue("router-b");
        });
    }
}
