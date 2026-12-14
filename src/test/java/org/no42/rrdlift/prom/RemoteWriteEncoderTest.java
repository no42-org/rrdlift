/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RemoteWriteEncoderTest {

    @Test
    void roundTripsWithSortedLabels() {
        TimeSeries ts = new TimeSeries(Map.of("resourceId", "snmp/1/x", "__name__", "ifInOctets", "mtype", "count"),
                new long[] {1000, 2000}, new double[] {-5.5, 1.0E19});
        byte[] bytes = RemoteWriteEncoder.encode(List.of(ts));
        List<TimeSeries> back = RemoteWriteEncoder.decode(bytes);
        assertThat(back).hasSize(1);
        assertThat(back.get(0).labels().keySet()).containsExactly("__name__", "mtype", "resourceId");
        assertThat(back.get(0).labels()).isEqualTo(ts.labels());
        assertThat(back.get(0).timesMs()).containsExactly(1000, 2000);
        assertThat(back.get(0).values()).containsExactly(-5.5, 1.0E19);
    }

    // Bytes from the encoder before it was rewritten for speed: a rewrite must not change the wire format.
    @Test
    void wireBytesMatchTheReferenceEncoding() {
        TimeSeries a = new TimeSeries(Map.of("resourceId", "snmp/1/x", "__name__", "ifInOctets", "mtype", "count"),
                new long[] {1000, 1759104000000L}, new double[] {-5.5, 1.0E19});
        TimeSeries b = new TimeSeries(Map.of("__name__", "ifSpeed", "node", "fs:fid"), new long[] {0}, new double[] {0.0});
        TimeSeries c = new TimeSeries(Map.of("__name__", "empty"), new long[] {}, new double[] {});
        assertThat(HexFormat.of().formatHex(RemoteWriteEncoder.encode(List.of(a, b, c)))).isEqualTo(
                "0a600a160a085f5f6e616d655f5f120a6966496e4f63746574730a0e0a056d747970651205636f756e740a160a0a7265736f"
                + "7572636549641208736e6d702f312f78120c0900000000000016c010e807121009003d9160e458e1431080c0939699330a"
                + "320a130a085f5f6e616d655f5f1207696653706565640a0e0a046e6f6465120666733a666964120b0900000000000000"
                + "0010000a130a110a085f5f6e616d655f5f1205656d707479");
    }
}
