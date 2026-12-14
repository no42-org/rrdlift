/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.repo;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepositoryWalkerTest {

    @Test
    void findsStoreByGroupAndResponseResources(@TempDir Path tmp) throws Exception {
        WalkResult result = RepositoryWalker.walk(TestRepos.create(tmp));
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly(
                "response/10.0.0.1/icmp",
                "snmp/1/eth0-0011/mib2-interfaces",
                "snmp/fs/fs1/fid1/node-empty");
        assertThat(result.items().get(1).file()).isEqualTo(tmp.resolve("snmp/1/eth0-0011/mib2-interfaces.rrd"));
        assertThat(result.items().get(1).group()).isEqualTo("mib2-interfaces");
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void findsStoreByMetricResources(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/2/eth1-0022"));
        Files.writeString(dir.resolve("ifInOctets.meta"), "GROUP=mib2-interfaces\n");
        Files.write(dir.resolve("ifInOctets.jrb"), new byte[] {0});
        Files.writeString(dir.resolve("ifOutOctets.meta"), "GROUP=mib2-interfaces\n");
        Files.write(dir.resolve("ifOutOctets.rrd"), new byte[] {0});

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).extracting(WorkItem::file).containsExactly(
                dir.resolve("ifInOctets.jrb"), dir.resolve("ifOutOctets.rrd"));
        assertThat(result.items()).extracting(WorkItem::resourceId)
                .containsOnly("snmp/2/eth1-0022/mib2-interfaces");
    }

    @Test
    void prefersNewerFileWhenBothFormatsExist(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/3/eth0"));
        Files.writeString(dir.resolve("ds.properties"), "ifInOctets=mib2-interfaces\n");
        Path jrb = Files.write(dir.resolve("mib2-interfaces.jrb"), new byte[] {0});
        Path rrd = Files.write(dir.resolve("mib2-interfaces.rrd"), new byte[] {0});
        Files.setLastModifiedTime(jrb, FileTime.fromMillis(2_000_000));
        Files.setLastModifiedTime(rrd, FileTime.fromMillis(1_000_000));

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).extracting(WorkItem::file).containsExactly(jrb);
        assertThat(result.skipped()).extracting(WalkResult.Skipped::file).containsExactly(rrd);
        assertThat(result.skipped().get(0).reason()).contains("older duplicate");
    }

    @Test
    void reportsFilesWithoutGroupInformation(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/4"));
        Path stray = Files.write(dir.resolve("mystery.rrd"), new byte[] {0});
        Files.writeString(Files.createDirectories(tmp.resolve("snmp/5")).resolve("ds.properties"), "a=missing\n");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).isEmpty();
        assertThat(result.skipped()).extracting(WalkResult.Skipped::reason)
                .containsExactlyInAnyOrder("no group information", "listed in ds.properties but no .rrd or .jrb file");
        assertThat(result.skipped()).extracting(WalkResult.Skipped::file).contains(stray);
    }

    @Test
    void nodePrefixHandlesBothNodeLayouts() {
        assertThat(RepositoryWalker.nodePrefix("snmp/1/eth0-0011/mib2-interfaces")).isEqualTo("snmp/1");
        assertThat(RepositoryWalker.nodePrefix("snmp/fs/fs1/fid1/mib2-tcp")).isEqualTo("snmp/fs/fs1/fid1");
        assertThat(RepositoryWalker.nodePrefix("response/10.0.0.1/icmp")).isEqualTo("response/10.0.0.1");
    }

    @Test
    void handlesISO8859_1BytesInProperties(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/6/eth2"));
        // Write ds.properties with ISO-8859-1 byte (é = 0xE9): "mib2-interféces"
        Files.write(dir.resolve("ds.properties"),
                new byte[] {0x6D, 0x69, 0x62, 0x32, 0x2D, 0x69, 0x6E, 0x74, 0x65, 0x72, 0x66,
                            (byte)0xE9, 0x63, 0x65, 0x73, 0x3D, 0x6D, 0x69, 0x62, 0x32, 0x2D, 0x69,
                            0x6E, 0x74, 0x65, 0x72, 0x66, (byte)0xE9, 0x63, 0x65, 0x73, 0x0A});
        Files.write(dir.resolve("mib2-interféces.rrd"), new byte[] {0});

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).group()).isEqualTo("mib2-interféces");
        assertThat(result.items().get(0).resourceId()).isEqualTo("snmp/6/eth2/mib2-interféces");
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void ignoresDirectoriesNamedMeta(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/7/eth3"));
        Files.createDirectories(dir.resolve("broken.meta"));  // Directory, not a file
        Files.writeString(dir.resolve("ds.properties"), "ifInOctets=mib2-interfaces\n");
        Files.write(dir.resolve("mib2-interfaces.rrd"), new byte[] {0});

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).group()).isEqualTo("mib2-interfaces");
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void reportsMetaWithGroupButNoFile(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("snmp/8/eth4"));
        Files.writeString(dir.resolve("ifInOctets.meta"), "GROUP=mib2-interfaces\n");
        // No ifInOctets.rrd or ifInOctets.jrb

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).isEmpty();
        assertThat(result.skipped()).extracting(WalkResult.Skipped::reason)
                .containsExactly("listed in .meta but no .rrd or .jrb file");
        assertThat(result.skipped()).extracting(WalkResult.Skipped::file)
                .containsExactly(dir.resolve("ifInOctets"));
    }

    static boolean symlink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void followsSymlinkedNodeDirectories(@TempDir Path tmp) throws Exception {
        Path target = Files.createDirectories(tmp.resolve("elsewhere/9/eth0"));
        Files.writeString(target.resolve("ds.properties"), "ifInOctets=mib2-interfaces\n");
        Files.copy(org.no42.rrdlift.rrd.Fixtures.path("aarch64", "grp.rrd"), target.resolve("mib2-interfaces.rrd"));
        Path snmp = Files.createDirectories(tmp.resolve("rrd/snmp"));
        Assumptions.assumeTrue(symlink(snmp.resolve("9"), tmp.resolve("elsewhere/9")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp.resolve("rrd"));
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly("snmp/9/eth0/mib2-interfaces");
        assertThat(result.items().get(0).file()).isEqualTo(snmp.resolve("9/eth0/mib2-interfaces.rrd"));
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void skipsSymlinkToDirectoryInsideTheTree(@TempDir Path tmp) throws Exception {
        Path alias = TestRepos.create(tmp).resolve("snmp/node-one-alias");
        Assumptions.assumeTrue(symlink(alias, Path.of("1")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly(
                "response/10.0.0.1/icmp",
                "snmp/1/eth0-0011/mib2-interfaces",
                "snmp/fs/fs1/fid1/node-empty");
        assertThat(result.skipped()).containsExactly(
                new WalkResult.Skipped(alias, "symlink to snmp/1, planned there"));
    }

    @Test
    void skipsSymlinkFromOneRootToAnother(@TempDir Path tmp) throws Exception {
        Path alias = TestRepos.create(tmp).resolve("response/snmp-alias");
        Assumptions.assumeTrue(symlink(alias, Path.of("../snmp")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).hasSize(3);
        assertThat(result.skipped()).containsExactly(
                new WalkResult.Skipped(alias, "symlink to snmp, planned there"));
    }

    @Test
    void skipsRootLinkedToAnotherRoot(@TempDir Path tmp) throws Exception {
        Path icmp = Files.createDirectories(tmp.resolve("response/10.0.0.1"));
        Files.writeString(icmp.resolve("ds.properties"), "icmp=icmp\n");
        Files.write(icmp.resolve("icmp.rrd"), new byte[] {0});
        Assumptions.assumeTrue(symlink(tmp.resolve("snmp"), Path.of("response")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly("response/10.0.0.1/icmp");
        assertThat(result.skipped()).containsExactly(
                new WalkResult.Skipped(tmp.resolve("snmp"), "symlink to response, planned there"));
    }

    @Test
    void skipsSymlinkToParentOfTheRoots(@TempDir Path tmp) throws Exception {
        Path self = TestRepos.create(tmp).resolve("snmp/self");
        Assumptions.assumeTrue(symlink(self, Path.of("..")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).hasSize(3);
        assertThat(result.skipped()).containsExactly(
                new WalkResult.Skipped(self, "symlink to a parent of snmp, not followed"));
    }

    @Test
    void plansDirectoryBehindTwoOutsideLinksOnce(@TempDir Path tmp) throws Exception {
        Path target = Files.createDirectories(tmp.resolve("elsewhere/9/eth0"));
        Files.writeString(target.resolve("ds.properties"), "ifInOctets=mib2-interfaces\n");
        Files.write(target.resolve("mib2-interfaces.rrd"), new byte[] {0});
        Path rrd = tmp.resolve("rrd");
        Path snmp = Files.createDirectories(rrd.resolve("snmp"));
        Assumptions.assumeTrue(symlink(snmp.resolve("9"), tmp.resolve("elsewhere/9")), "symlinks not supported");
        symlink(snmp.resolve("9b"), tmp.resolve("elsewhere/9"));

        WalkResult result = RepositoryWalker.walk(rrd);
        assertThat(result.items()).hasSize(1);
        // Which link wins depends on the directory listing order.
        String kept = RepositoryWalker.nodePrefix(result.items().get(0).resourceId());
        String other = kept.equals("snmp/9") ? "snmp/9b" : "snmp/9";
        assertThat(result.skipped()).containsExactly(
                new WalkResult.Skipped(rrd.resolve(other), "same directory as " + kept));
    }

    @Test
    void walksSymlinkedRoot(@TempDir Path tmp) throws Exception {
        Path real = TestRepos.create(tmp.resolve("real"));
        Path rrd = Files.createDirectories(tmp.resolve("rrd"));
        Assumptions.assumeTrue(symlink(rrd.resolve("snmp"), real.resolve("snmp")), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(rrd);
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly(
                "snmp/1/eth0-0011/mib2-interfaces",
                "snmp/fs/fs1/fid1/node-empty");
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void reportsSymlinkLoopAsSkipped(@TempDir Path tmp) throws Exception {
        Path node = Files.createDirectories(tmp.resolve("snmp/10"));
        Files.writeString(node.resolve("ds.properties"), "ifInOctets=mib2-interfaces\n");
        Files.write(node.resolve("mib2-interfaces.rrd"), new byte[] {0});
        Assumptions.assumeTrue(symlink(node.resolve("loop"), node), "symlinks not supported");

        WalkResult result = RepositoryWalker.walk(tmp);
        assertThat(result.items()).extracting(WorkItem::resourceId).containsExactly("snmp/10/mib2-interfaces");
        assertThat(result.skipped()).singleElement().satisfies(s -> {
            assertThat(s.file()).isEqualTo(node.resolve("loop"));
            assertThat(s.reason()).startsWith("cannot read: ");
        });
    }
}
