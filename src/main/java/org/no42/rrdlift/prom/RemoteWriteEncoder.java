/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Hand-written protobuf encoding of the remote-write 1.0 WriteRequest; no generated code. */
public final class RemoteWriteEncoder {

    private RemoteWriteEncoder() {}

    public static byte[] encode(List<TimeSeries> series) {
        // Sizes first, then one pass into an exact array: no per-sample streams or buffers on the hot path.
        List<Map<String, String>> sortedLabels = new ArrayList<>(series.size());
        int[] sizes = new int[series.size()];
        int total = 0;
        for (int i = 0; i < series.size(); i++) {
            Map<String, String> labels = new TreeMap<>(series.get(i).labels());
            sortedLabels.add(labels);
            sizes[i] = seriesSize(labels, series.get(i));
            total += lengthDelimitedSize(1, sizes[i]);
        }
        byte[] request = new byte[total];
        CodedOutputStream out = CodedOutputStream.newInstance(request);
        try {
            for (int i = 0; i < series.size(); i++) {
                writeSeries(out, sizes[i], sortedLabels.get(i), series.get(i));
            }
            out.checkNoSpaceLeft();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return request;
    }

    private static int seriesSize(Map<String, String> labels, TimeSeries ts) {
        int size = 0;
        for (Map.Entry<String, String> label : labels.entrySet()) {
            size += lengthDelimitedSize(1, labelSize(label));
        }
        for (int i = 0; i < ts.timesMs().length; i++) {
            size += lengthDelimitedSize(2, sampleSize(ts.values()[i], ts.timesMs()[i]));
        }
        return size;
    }

    private static void writeSeries(CodedOutputStream out, int size, Map<String, String> labels, TimeSeries ts)
            throws IOException {
        out.writeTag(1, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeUInt32NoTag(size);
        for (Map.Entry<String, String> label : labels.entrySet()) {
            out.writeTag(1, WireFormat.WIRETYPE_LENGTH_DELIMITED);
            out.writeUInt32NoTag(labelSize(label));
            out.writeString(1, label.getKey());
            out.writeString(2, label.getValue());
        }
        for (int i = 0; i < ts.timesMs().length; i++) {
            double value = ts.values()[i];
            long timeMs = ts.timesMs()[i];
            out.writeTag(2, WireFormat.WIRETYPE_LENGTH_DELIMITED);
            out.writeUInt32NoTag(sampleSize(value, timeMs));
            out.writeDouble(1, value);
            out.writeInt64(2, timeMs);
        }
    }

    private static int labelSize(Map.Entry<String, String> label) {
        return CodedOutputStream.computeStringSize(1, label.getKey())
                + CodedOutputStream.computeStringSize(2, label.getValue());
    }

    private static int sampleSize(double value, long timeMs) {
        return CodedOutputStream.computeDoubleSize(1, value) + CodedOutputStream.computeInt64Size(2, timeMs);
    }

    private static int lengthDelimitedSize(int field, int size) {
        return CodedOutputStream.computeTagSize(field) + CodedOutputStream.computeUInt32SizeNoTag(size) + size;
    }

    public static List<TimeSeries> decode(byte[] bytes) {
        try {
            List<TimeSeries> out = new ArrayList<>();
            CodedInputStream in = CodedInputStream.newInstance(bytes);
            for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
                if (WireFormat.getTagFieldNumber(tag) == 1) {
                    out.add(decodeSeries(in.readByteArray()));
                } else {
                    in.skipField(tag);
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static TimeSeries decodeSeries(byte[] bytes) throws IOException {
        Map<String, String> labels = new TreeMap<>();
        List<long[]> times = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        CodedInputStream in = CodedInputStream.newInstance(bytes);
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            CodedInputStream m = CodedInputStream.newInstance(in.readByteArray());
            if (WireFormat.getTagFieldNumber(tag) == 1) {
                String name = null, value = null;
                for (int t = m.readTag(); t != 0; t = m.readTag()) {
                    if (WireFormat.getTagFieldNumber(t) == 1) {
                        name = m.readString();
                    } else {
                        value = m.readString();
                    }
                }
                labels.put(name, value);
            } else {
                double v = 0;
                long ts = 0;
                for (int t = m.readTag(); t != 0; t = m.readTag()) {
                    if (WireFormat.getTagFieldNumber(t) == 1) {
                        v = m.readDouble();
                    } else {
                        ts = m.readInt64();
                    }
                }
                times.add(new long[] {ts});
                values.add(v);
            }
        }
        return new TimeSeries(labels, times.stream().mapToLong(a -> a[0]).toArray(),
                values.stream().mapToDouble(Double::doubleValue).toArray());
    }
}
