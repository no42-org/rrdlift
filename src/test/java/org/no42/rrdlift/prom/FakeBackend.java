/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.xerial.snappy.Snappy;

/** In-process stand-in for a Prometheus-compatible backend; supports what rrdlift sends. */
public final class FakeBackend implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern MATCHER = Pattern.compile("(\\w+)(=~|=)\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern RANGE = Pattern.compile("^(\\{.*\\})\\[(\\d+)s\\]$");

    private final HttpServer server;
    private final Map<Map<String, String>, TreeMap<Long, Double>> data = new ConcurrentHashMap<>();
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger writes = new AtomicInteger();
    private final AtomicLong samplesReceived = new AtomicLong();
    private volatile long rejectOlderThanMs = Long.MIN_VALUE;
    private volatile long dropOlderThanMs = Long.MIN_VALUE;
    private volatile int failWrites;
    private volatile int failStatus;
    private final Map<String, String> requiredHeaders = new ConcurrentHashMap<>();
    private volatile int unauthorizedStatus = 401;

    private FakeBackend(HttpServer server) {
        this.server = server;
    }

    public static FakeBackend start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        FakeBackend backend = new FakeBackend(server);
        server.createContext("/api/v1/write", backend::write);
        server.createContext("/api/v1/series", backend::series);
        server.createContext("/api/v1/query", backend::query);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
        server.start();
        return backend;
    }

    public URI writeUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/write");
    }

    public URI readUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public Map<Map<String, String>, TreeMap<Long, Double>> data() {
        Map<Map<String, String>, TreeMap<Long, Double>> snapshot = new HashMap<>();
        for (Map.Entry<Map<String, String>, TreeMap<Long, Double>> e : data.entrySet()) {
            synchronized (e.getValue()) {
                snapshot.put(Map.copyOf(e.getKey()), new TreeMap<>(e.getValue()));
            }
        }
        return Collections.unmodifiableMap(snapshot);
    }

    public void clearData() {
        data.clear();
    }

    public void putSeries(Map<String, String> labels, Map<Long, Double> points) {
        data.put(new TreeMap<>(labels), new TreeMap<>(points));
    }

    public void retainSeries(Map<String, String> labels) {
        data.keySet().removeIf(k -> !k.equals(labels));
    }

    public void putSample(Map<String, String> labels, long timestampMs, double value) {
        TreeMap<Long, Double> points = data.get(labels);
        if (points != null) {
            synchronized (points) {
                points.put(timestampMs, value);
            }
        }
    }

    public void removeSample(Map<String, String> labels, long timestampMs) {
        TreeMap<Long, Double> points = data.get(labels);
        if (points != null) {
            synchronized (points) {
                points.remove(timestampMs);
            }
        }
    }

    public List<String> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    public void clearRequests() {
        requests.clear();
    }

    public int writeCount() {
        return writes.get();
    }

    public long samplesReceived() {
        return samplesReceived.get();
    }

    public void rejectOlderThanMs(long ms) {
        rejectOlderThanMs = ms;
    }

    public void dropOlderThanMs(long ms) {
        dropOlderThanMs = ms;
    }

    /** Answers 401 to every request whose Authorization header is not exactly {@code headerValue}. */
    public void requireAuthorization(String headerValue) {
        requireHeader("Authorization", headerValue, 401);
    }

    /**
     * Answers {@code status} to every request without header {@code name} set to {@code value}. Like a careless proxy,
     * the error body echoes the header values the request carried.
     */
    public void requireHeader(String name, String value, int status) {
        requiredHeaders.put(name, value);
        unauthorizedStatus = status;
    }

    public synchronized void failNextWrites(int count, int status) {
        failWrites = count;
        failStatus = status;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void write(HttpExchange ex) throws IOException {
        requests.add("POST " + ex.getRequestURI() + " X-Scope-OrgID=" + ex.getRequestHeaders().getFirst("X-Scope-OrgID"));
        byte[] body = Snappy.uncompress(ex.getRequestBody().readAllBytes());
        writes.incrementAndGet();
        if (rejectUnauthorized(ex)) {
            return;
        }
        synchronized (this) {
            if (failWrites > 0) {
                failWrites--;
                respond(ex, failStatus, "injected failure");
                return;
            }
        }
        List<TimeSeries> series = RemoteWriteEncoder.decode(body);
        Long rejected = null;
        for (TimeSeries ts : series) {
            TreeMap<Long, Double> points = data.computeIfAbsent(new TreeMap<>(ts.labels()), k -> new TreeMap<>());
            synchronized (points) {
                for (int i = 0; i < ts.timesMs().length; i++) {
                    long t = ts.timesMs()[i];
                    if (t < rejectOlderThanMs) {
                        if (rejected == null) {
                            rejected = t;
                        }
                    } else if (t >= dropOlderThanMs) {
                        points.put(t, ts.values()[i]);
                        samplesReceived.incrementAndGet();
                    }
                }
            }
        }
        if (rejected != null) {
            respond(ex, 400, "out of bounds: sample at " + rejected);
            return;
        }
        respond(ex, 204, "");
    }

    private void series(HttpExchange ex) throws IOException {
        if (rejectUnauthorized(ex)) {
            return;
        }
        Map<String, String> q = params(ex);
        requests.add("GET series " + q.get("match[]"));
        long startMs;
        long endMs;
        try {
            startMs = q.containsKey("start") ? Math.round(Double.parseDouble(q.get("start")) * 1000) : Long.MIN_VALUE;
            endMs = q.containsKey("end") ? Math.round(Double.parseDouble(q.get("end")) * 1000) : Long.MAX_VALUE;
        } catch (NumberFormatException bad) {
            respond(ex, 400, bad.getMessage());
            return;
        }
        List<Map<String, String>> out = new ArrayList<>();
        try {
            matches(q.get("match[]"), Map.of());
            for (Map.Entry<Map<String, String>, TreeMap<Long, Double>> e : data.entrySet()) {
                boolean inWindow;
                synchronized (e.getValue()) {
                    inWindow = !e.getValue().subMap(startMs, true, endMs, true).isEmpty();
                }
                if (inWindow && matches(q.get("match[]"), e.getKey())) {
                    out.add(e.getKey());
                }
            }
        } catch (IllegalArgumentException unsupported) {
            respond(ex, 400, unsupported.getMessage());
            return;
        }
        respondJson(ex, out);
    }

    private void query(HttpExchange ex) throws IOException {
        if (rejectUnauthorized(ex)) {
            return;
        }
        Map<String, String> q = params(ex);
        String promql = q.get("query");
        long timeMs;
        Matcher range = RANGE.matcher(promql);
        String selector = range.matches() ? range.group(1) : promql;
        long fromMs;
        try {
            timeMs = Math.round(Double.parseDouble(q.get("time")) * 1000);
            fromMs = range.matches() ? timeMs - Long.parseLong(range.group(2)) * 1000 : timeMs - 300_000;
        } catch (NumberFormatException bad) {
            respond(ex, 400, bad.getMessage());
            return;
        }
        requests.add("GET query " + promql + " @" + timeMs);
        List<Map<String, Object>> result = new ArrayList<>();
        try {
            matches(selector, Map.of());
        } catch (IllegalArgumentException unsupported) {
            respond(ex, 400, unsupported.getMessage());
            return;
        }
        for (Map.Entry<Map<String, String>, TreeMap<Long, Double>> e : data.entrySet()) {
            if (!matches(selector, e.getKey())) {
                continue;
            }
            List<List<Object>> values = new ArrayList<>();
            synchronized (e.getValue()) {
                e.getValue().subMap(fromMs, false, timeMs, true).forEach((t, v) ->
                        values.add(List.of(t / 1000.0, Double.toString(v))));
            }
            if (values.isEmpty()) {
                continue;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("metric", e.getKey());
            if (range.matches()) {
                r.put("values", values);
            } else {
                r.put("value", List.of(timeMs / 1000.0, values.get(values.size() - 1).get(1)));
            }
            result.add(r);
        }
        respondJson(ex, Map.of("resultType", range.matches() ? "matrix" : "vector", "result", result));
    }

    private boolean rejectUnauthorized(HttpExchange ex) throws IOException {
        StringBuilder echo = new StringBuilder();
        boolean ok = true;
        for (Map.Entry<String, String> h : requiredHeaders.entrySet()) {
            String actual = ex.getRequestHeaders().getFirst(h.getKey());
            echo.append(' ').append(h.getKey()).append('=').append(actual);
            ok &= h.getValue().equals(actual);
        }
        if (ok) {
            return false;
        }
        respond(ex, unauthorizedStatus, "unauthorized, got" + echo);
        return true;
    }

    static boolean matches(String selector, Map<String, String> labels) {
        int open = selector.indexOf('{');
        int close = selector.lastIndexOf('}');
        String body = open >= 0 && close > open ? selector.substring(open + 1, close) : "";
        if (!MATCHER.matcher(body).replaceAll("").replaceAll("[\\s,]", "").isEmpty()) {
            throw new IllegalArgumentException("unsupported matcher in " + selector);
        }
        Matcher m = MATCHER.matcher(selector);
        boolean any = false;
        while (m.find()) {
            any = true;
            String value = m.group(3).replace("\\\"", "\"").replace("\\\\", "\\");
            String actual = labels.get(m.group(1));
            if (actual == null) {
                return false;
            }
            boolean ok = m.group(2).equals("=") ? actual.equals(value) : Pattern.matches(value, actual);
            if (!ok) {
                return false;
            }
        }
        return any;
    }

    private static Map<String, String> params(HttpExchange ex) {
        Map<String, String> out = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String kv : raw.split("&")) {
                int i = kv.indexOf('=');
                out.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                        URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static void respondJson(HttpExchange ex, Object data) throws IOException {
        respond(ex, 200, JSON.writeValueAsString(Map.of("status", "success", "data", data)));
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (status != 204) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }
        ex.close();
    }
}
