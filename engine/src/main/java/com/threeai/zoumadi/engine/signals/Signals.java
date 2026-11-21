// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.signals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Gauge;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.exporter.httpserver.HTTPServer;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The signals module: JSON log lines on standard output, the Prometheus metrics endpoint and, when the
 * deployment gives a collector's address, spans. The other modules report what they do as they do it; nothing here
 * reads the broker, and nothing here holds up work.
 */
public final class Signals implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UNKNOWN = "unknown";
    /**
     * Text a report quotes, as NATS quotes the subject a publish was refused for and Jackson the token it could not
     * read: from the first quote, single or double, to the last. A single quote may be an apostrophe, and quoted text
     * may hold quotes, so no pairing of quotes is trusted.
     */
    private static final Pattern QUOTED = Pattern.compile("(?s)[\"'].*[\"']");

    private final PrintStream out;
    private final String host;
    private final String version;
    private volatile String engine = "";
    private volatile Tracing tracing;
    /** The trace and span of the decision the thread makes, which its log lines name while spans are on. */
    private final ThreadLocal<String[]> deciding = new ThreadLocal<>();
    private final PrometheusRegistry registry = new PrometheusRegistry();
    private final Counter decided = Counter.builder().name("zoumadi_commands_decided_total")
            .help("Commands decided, by part, kind and result").labelNames("part", "kind", "result").register(registry);
    private final Gauge parts = Gauge.builder().name("zoumadi_parts").help("The number of parts the deployment set")
            .register(registry);
    private final Gauge claimed = Gauge.builder().name("zoumadi_part_claimed")
            .help("1 for each part for which this engine runs a part processor").labelNames("part").register(registry);
    private final Counter takeovers = Counter.builder().name("zoumadi_part_takeovers_total")
            .help("Parts this engine took").register(registry);
    private final Histogram decisionSeconds = Histogram.builder().name("zoumadi_command_decision_seconds")
            .help("The time from reading a command to its decision stored, by kind").labelNames("kind")
            .register(registry);
    private final Counter jobsIssued = Counter.builder().name("zoumadi_jobs_issued_total")
            .help("Jobs issued, by job type").labelNames("job_type").register(registry);
    private final Counter jobsTaken = Counter.builder().name("zoumadi_jobs_taken_total")
            .help("Jobs taken, by job type").labelNames("job_type").register(registry);
    private final Counter jobReports = Counter.builder().name("zoumadi_job_reports_total")
            .help("Reports on jobs carried out, by job type and report").labelNames("job_type", "report")
            .register(registry);
    private final Counter boundsPassed = Counter.builder().name("zoumadi_job_bounds_passed_total")
            .help("Wait times and work bounds that passed and changed a job, by job type and bound")
            .labelNames("job_type", "bound").register(registry);
    private final Counter incidents = Counter.builder().name("zoumadi_incidents_total")
            .help("Incidents raised, by code").labelNames("code").register(registry);
    private final Counter faulted = Counter.builder().name("zoumadi_instances_faulted_total")
            .help("Instances made Faulted: an error the engine did not foresee").register(registry);
    private final Counter refusals = Counter.builder().name("zoumadi_broker_write_refusals_total")
            .help("Writes the broker refused, by code, but by a part's head, which another engine's takeover counts")
            .labelNames("code").register(registry);
    private final Gauge built = Gauge.builder().name("zoumadi_build_info")
            .help("1, with the release and the commit the program was built from").labelNames("version", "commit")
            .register(registry);
    private HTTPServer server;

    public Signals(PrintStream out) {
        this.out = out;
        String name;
        try {
            name = InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            name = UNKNOWN;
        }
        this.host = name;
        String v = Signals.class.getPackage().getImplementationVersion();
        this.version = v == null ? "development" : v;
        built.labelValues(version, commit()).set(1);
        JvmMetrics.builder().register(registry);
    }

    /** The commit the build wrote beside the classes, or {@code unknown} when it wrote none. */
    static String commit() {
        java.util.Properties written = new java.util.Properties();
        try (InputStream in = Signals.class.getResourceAsStream("build.properties")) {
            if (in != null) written.load(in);
        } catch (IOException e) {
            return UNKNOWN;
        }
        String commit = written.getProperty("commit", UNKNOWN);
        return commit.isBlank() || commit.startsWith("${") ? UNKNOWN : commit;
    }

    /** Offers the metrics on {@code port}. */
    public void serve(int port) throws IOException {
        server = HTTPServer.builder().port(port).registry(registry).buildAndStart();
    }

    /** The engine's name, its server's, once the engine knows it. */
    public void engine(String name) {
        this.engine = name;
    }

    public void parts(int number) {
        parts.set(number);
        for (int part = 1; part <= number; part++) claimed.labelValues(Integer.toString(part)).set(0);
    }

    public void claimed(int part, boolean running) {
        claimed.labelValues(Integer.toString(part)).set(running ? 1 : 0);
    }

    public void tookOver() {
        takeovers.inc();
    }

    /** Turns spans on, sent to the OpenTelemetry collector at {@code address}. */
    public void trace(String address) {
        tracing = new Tracing(address, version);
    }

    /**
     * The decision of a command, of kind {@code kind} on {@code part}, that carried the W3C {@code traceparent} and
     * {@code tracestate} headers, or none. With spans on, it is a span in the command's trace, or in a new one.
     */
    public Decided deciding(int part, String kind, String traceparent, String tracestate) {
        Map<String, String> incoming = new LinkedHashMap<>();
        if (traceparent != null) incoming.put("traceparent", traceparent);
        if (tracestate != null) incoming.put("tracestate", tracestate);
        Tracing on = tracing;
        if (on == null) return new Decided(Map.copyOf(incoming), null);
        Span span = on.start(part, kind, incoming);
        deciding.set(new String[] {span.getSpanContext().getTraceId(), span.getSpanContext().getSpanId()});
        return new Decided(Map.copyOf(Tracing.carried(span)), span);
    }

    /** A command's decision as it is made: the trace its jobs and go on carry on, and its span while spans are on. */
    public final class Decided implements AutoCloseable {

        private final Map<String, String> carried;
        private final Span span;

        private Decided(Map<String, String> carried, Span span) {
            this.carried = carried;
            this.span = span;
        }

        /**
         * The W3C headers a job and a go on the decision gives carry: its span's, with spans on; the command's own, as
         * they came, with spans off; none for a command with no trace while spans are off.
         */
        public Map<String, String> carried() {
            return carried;
        }

        /**
         * The decision's result, carried out when {@code code} is null, on its span. A decision that ends in a
         * {@code SYS_} code is a span in error, and so is one that makes an instance Faulted, which ends in
         * {@code SYS_FOLD_UNPROCESSABLE}; a command refused for its sender is not.
         */
        public void result(String code) {
            if (span == null) return;
            span.setAttribute("zoumadi.result", code == null ? "carried out" : code);
            if (code != null && codeClass(code).equals("SYS")) span.setStatus(StatusCode.ERROR, code);
        }

        /** The span, while spans are on. */
        Span span() {
            return span;
        }

        /** Ends the span. */
        @Override
        public void close() {
            if (span == null) return;
            span.end();
            deciding.remove();
        }
    }

    /** The port the metrics are offered on. */
    public int port() {
        return server.getPort();
    }

    /**
     * A command decided and its decision stored: carried out when {@code code} is null, refused with it otherwise; the
     * result label is the code's class.
     */
    public void decided(int part, String kind, String code, Duration took) {
        String result = code == null ? "carried out" : codeClass(code);
        decided.labelValues(Integer.toString(part), kind, result).inc();
        decisionSeconds.labelValues(kind).observe(took.toNanos() / 1e9);
    }

    /** The class of {@code code}: what comes before its first underscore, as {@code VAL}. */
    private static String codeClass(String code) {
        return code.substring(0, Math.max(0, code.indexOf('_')));
    }

    /** A job a decision issued, of {@code type}. */
    public void jobIssued(String type) {
        jobsIssued.labelValues(type).inc();
    }

    public void jobTaken(String type) {
        jobsTaken.labelValues(type).inc();
    }

    /** A report carried out: still working, done, failure or business error. */
    public void jobReport(String type, String report) {
        jobReports.labelValues(type, report).inc();
    }

    /** A wait time or a work bound that passed and changed the job. */
    public void boundPassed(String type, String bound) {
        boundsPassed.labelValues(type, bound).inc();
    }

    /** An incident a decision raised, at a job of {@code type} or, with none, at a call step. */
    public void incident(int part, String kind, String code, String type, String workflow, String instance) {
        incidents.labelValues(code).inc();
        log("WARN", "Incident raised", code, context(part, kind, type, workflow, instance));
    }

    /** An instance a decision made Faulted: an error the engine did not foresee. */
    public void faulted(int part, String kind, String workflow, String instance) {
        faulted.inc();
        log("ERROR", "Instance Faulted", "SYS_FOLD_UNPROCESSABLE", context(part, kind, null, workflow, instance));
    }

    /** A load decided on part one: carried out when {@code code} is null, refused with it otherwise. */
    public void loadDecided(int part, String code) {
        log("INFO", "Load decided", code, context(part, "load", null, null, null));
    }

    /**
     * A decision's context: its part, the command's kind, the job's type, the workflow and a one-way digest of
     * the instance's identity, which an operator who knows the identity can compute (H-1).
     */
    private static Map<String, Object> context(int part, String kind, String type, String workflow, String instance) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("part", part);
        context.put("kind", kind);
        if (type != null) context.put("jobType", type);
        if (workflow != null) context.put("workflow", workflow);
        if (instance != null) context.put("instance", digest(instance));
        return context;
    }

    /** The SHA-256 of {@code identity}'s UTF-8, in lower-case hexadecimal. */
    static String digest(String identity) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void refused(String code) {
        refusals.labelValues(code).inc();
    }

    /**
     * What the broker's Java client reports about the connection and its consumers, without the text it quotes
     * (H-1).
     */
    public void reported(String what, String detail) {
        log("WARN", "Broker client reported", null, Map.of("report", what, "detail", String.valueOf(unquoted(detail))));
    }

    /**
     * {@code text} with what it quotes left out, as a subject that may name an instance: everything from its first
     * quote to its last becomes {@code "..."}. A subject the text gives without quotes stays.
     */
    public static String unquoted(String text) {
        return text == null ? null : QUOTED.matcher(text).replaceAll("\"...\"");
    }

    /** One JSON line: the time, the level, the engine, the host, the version, the event and its context. */
    public synchronized void log(String level, String event, String code, Map<String, ?> context) {
        ObjectNode line = JSON.createObjectNode().put("time", Instant.now().toString()).put("level", level)
                .put("engine", engine).put("host", host).put("version", version).put("message", event);
        if (code != null) line.put("code", code);
        if (!context.isEmpty()) line.set("context", JSON.valueToTree(context));
        String[] trace = deciding.get();
        if (trace != null) line.put("trace", trace[0]).put("span", trace[1]);
        out.println(line);
        out.flush();
    }

    public void info(String event, Map<String, ?> context) {
        log("INFO", event, null, context);
    }

    public void error(String event, String code, Map<String, ?> context) {
        log("ERROR", event, code, context);
    }

    @Override
    public void close() {
        if (server != null) server.close();
        Tracing on = tracing;
        if (on != null) on.close();
    }
}
