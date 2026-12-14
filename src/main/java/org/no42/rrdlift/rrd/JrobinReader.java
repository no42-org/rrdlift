/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.rrd;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jrobin.core.RrdDb;
import org.jrobin.core.RrdException;

/** Reads JRobin files with JRobin itself, read-only. */
public final class JrobinReader {

    // JRobin 1.6 on-disk layout in bytes. Strings are 20 UTF-16 chars, numbers big-endian.
    // Header: signature, step, dsCount, arcCount, lastUpdate.
    static final int HEADER_BYTES = 64;
    static final int DS_COUNT_AT = 48;
    static final int ARC_COUNT_AT = 52;
    static final int DS_BYTES = 128;
    // Archive: consolFun, xff, steps, rows, then per data source an ArcState and a robin pointer,
    // then rows * 8 bytes of values per data source.
    static final int ARCHIVE_BYTES = 56;
    static final int ARCHIVE_DS_BYTES = 20;

    private JrobinReader() {}

    public static RrdFile read(Path file) throws IOException {
        long size = Files.size(file);
        long definitionBytes = definitionBytes(file, size);
        RrdDb db;
        try {
            db = new RrdDb(file.toString(), true);
        } catch (RrdException e) {
            throw new IOException(file + ": " + e.getMessage(), e);
        }
        try {
            int dsCount = db.getDsCount();
            List<DataSource> dataSources = new ArrayList<>(dsCount);
            for (int i = 0; i < dsCount; i++) {
                org.jrobin.core.Datasource d = db.getDatasource(i);
                dataSources.add(new DataSource(d.getDsName(), d.getDsType(), d.getHeartbeat(),
                        d.getMinValue(), d.getMaxValue(), d.getLastValue(), d.getAccumValue(), d.getNanSeconds()));
            }
            requireValuesFit(file, size, definitionBytes, db, dsCount);
            List<Archive> archives = new ArrayList<>(db.getArcCount());
            for (int a = 0; a < db.getArcCount(); a++) {
                org.jrobin.core.Archive arc = db.getArchive(a);
                double[][] rows = new double[arc.getRows()][dsCount];
                for (int i = 0; i < dsCount; i++) {
                    double[] values = arc.getRobin(i).getValues(); // oldest first
                    for (int j = 0; j < values.length; j++) {
                        rows[j][i] = values[j];
                    }
                }
                archives.add(new Archive(arc.getConsolFun(), arc.getSteps(), arc.getXff(), rows));
            }
            return new RrdFile(db.getHeader().getSignature(), db.getHeader().getStep(),
                    db.getLastUpdateTime(), List.copyOf(dataSources), List.copyOf(archives));
        } finally {
            db.close();
        }
    }

    /**
     * Returns the bytes the header and the data source and archive definitions take, without the archive
     * values. Rejects a file that is not JRobin, has no data sources, or whose counts it cannot hold, before
     * {@link RrdDb} allocates arrays sized by those counts.
     */
    private static long definitionBytes(Path file, long size) throws IOException {
        byte[] head;
        try (InputStream in = Files.newInputStream(file)) {
            head = in.readNBytes(HEADER_BYTES);
        }
        ByteBuffer header = ByteBuffer.wrap(head);
        // JRobin itself accepts any signature starting with "JR" (UTF-16), checked here before the counts.
        if (head.length < HEADER_BYTES || header.getChar(0) != 'J' || header.getChar(2) != 'R') {
            throw new IOException(file + ": not a JRobin RRD file");
        }
        int ds = header.getInt(DS_COUNT_AT);
        int arc = header.getInt(ARC_COUNT_AT);
        // Without data sources the row arrays take no file bytes, so nothing would bound the row count.
        if (ds == 0) {
            throw new IOException(file + ": header has no data sources");
        }
        if (ds < 0 || arc < 0) {
            throw countsDoNotFit(file);
        }
        return requireFits(file, size, HEADER_BYTES + (long) ds * DS_BYTES, arc,
                ARCHIVE_BYTES + (long) ds * ARCHIVE_DS_BYTES);
    }

    /**
     * Rejects row counts the file cannot hold, before this reader allocates {@code rows x dsCount} arrays.
     * With the values added the bound is the exact size JRobin writes, so one missing byte is rejected.
     */
    private static void requireValuesFit(Path file, long size, long definitionBytes, RrdDb db, int dsCount)
            throws IOException {
        long rows = 0;
        for (int a = 0; a < db.getArcCount(); a++) {
            int n = db.getArchive(a).getRows();
            if (n < 0) {
                throw countsDoNotFit(file);
            }
            rows += n;
        }
        requireFits(file, size, definitionBytes, rows, (long) dsCount * Double.BYTES);
    }

    /** Returns {@code fixed + count * each}, rejecting the file when that overflows or exceeds its size. */
    private static long requireFits(Path file, long size, long fixed, long count, long each) throws IOException {
        long bytes;
        try {
            bytes = Math.addExact(fixed, Math.multiplyExact(count, each));
        } catch (ArithmeticException e) {
            throw countsDoNotFit(file);
        }
        if (bytes > size) {
            throw countsDoNotFit(file);
        }
        return bytes;
    }

    private static IOException countsDoNotFit(Path file) {
        return new IOException(file + ": header counts do not fit the file size");
    }
}
