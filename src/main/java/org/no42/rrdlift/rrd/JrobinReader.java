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

    // JRobin 1.6 on-disk sizes in bytes. Strings are 20 UTF-16 chars, numbers big-endian.
    private static final int HEADER_BYTES = 64; // signature, step, dsCount at 48, arcCount at 52, lastUpdate
    private static final int DS_BYTES = 128;
    private static final int ARCHIVE_BYTES = 56; // consolFun, xff, steps, rows; then per data source:
    private static final int ARCHIVE_DS_BYTES = 20; // ArcState and the robin pointer, before rows * 8 values

    private JrobinReader() {}

    public static RrdFile read(Path file) throws IOException {
        long size = Files.size(file);
        checkCounts(file, size);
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
            checkRows(file, size, db, dsCount);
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
     * Rejects header counts the file cannot hold, before {@link RrdDb} allocates arrays sized by them.
     * The sizes are lower bounds, so a valid file is never rejected.
     */
    private static void checkCounts(Path file, long size) throws IOException {
        byte[] head;
        try (InputStream in = Files.newInputStream(file)) {
            head = in.readNBytes(HEADER_BYTES);
        }
        if (head.length < HEADER_BYTES) {
            throw countsDoNotFit(file);
        }
        int ds = ByteBuffer.wrap(head).getInt(48);
        int arc = ByteBuffer.wrap(head).getInt(52);
        // Without data sources the row arrays take no file bytes, so nothing would bound the row count.
        if (ds < 1 || arc < 0) {
            throw countsDoNotFit(file);
        }
        long perArchive = ARCHIVE_BYTES + (long) ds * ARCHIVE_DS_BYTES;
        fit(file, size, HEADER_BYTES + (long) ds * DS_BYTES, arc, perArchive);
    }

    /** Rejects row counts the file cannot hold, before this reader allocates {@code rows x dsCount} arrays. */
    private static void checkRows(Path file, long size, RrdDb db, int dsCount) throws IOException {
        long rows = 0;
        for (int a = 0; a < db.getArcCount(); a++) {
            int n = db.getArchive(a).getRows();
            if (n < 0) {
                throw countsDoNotFit(file);
            }
            rows += n;
        }
        fit(file, size, 0, rows, (long) dsCount * Double.BYTES);
    }

    private static void fit(Path file, long size, long fixed, long count, long each) throws IOException {
        try {
            if (Math.addExact(fixed, Math.multiplyExact(count, each)) > size) {
                throw countsDoNotFit(file);
            }
        } catch (ArithmeticException e) {
            throw countsDoNotFit(file);
        }
    }

    private static IOException countsDoNotFit(Path file) {
        return new IOException(file + ": header counts do not fit the file size");
    }
}
