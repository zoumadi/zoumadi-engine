// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.signals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine's signals: the metrics with their labels on the metrics endpoint, the process and
 * JVM metrics beside them, and the log lines an operator acts on, whose context names an instance only by a one-way
 * digest (H-1).
 */
class SignalsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theMetricsOfTheHldAreOfferedWithTheirLabels() throws Exception {
        try (Signals signals = new Signals(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))) {
            signals.serve(0);
            signals.parts(2);
            signals.decided(1, "start", null, Duration.ofMillis(3));
            signals.decided(2, "done", "BUS_INVALID_STATE", Duration.ofMillis(2));
            signals.jobIssued("check.credit");
            signals.jobTaken("check.credit");
            signals.jobReport("check.credit", "business error");
            signals.boundPassed("check.credit", "work bound");
            signals.incident(1, "failure", "BUS_RETRIES_EXHAUSTED", "check.credit", "orders", "1-7-1");
            signals.faulted(1, "done", "orders", "1-8-1");
            signals.refused("SYS_PART_RECORDS_CAPACITY_EXHAUSTED");
            String scraped = scrape(signals.port());
            sample(scraped, "zoumadi_commands_decided_total", Map.of("part", "1", "kind", "start", "result", "carried out"));
            sample(scraped, "zoumadi_commands_decided_total", Map.of("part", "2", "kind", "done", "result", "BUS"));
            sample(scraped, "zoumadi_command_decision_seconds_count", Map.of("kind", "start"));
            sample(scraped, "zoumadi_jobs_issued_total", Map.of("job_type", "check.credit"));
            sample(scraped, "zoumadi_jobs_taken_total", Map.of("job_type", "check.credit"));
            sample(scraped, "zoumadi_job_reports_total", Map.of("job_type", "check.credit", "report", "business error"));
            sample(scraped, "zoumadi_job_bounds_passed_total", Map.of("job_type", "check.credit", "bound", "work bound"));
            sample(scraped, "zoumadi_incidents_total", Map.of("code", "BUS_RETRIES_EXHAUSTED"));
            sample(scraped, "zoumadi_instances_faulted_total", Map.of());
            sample(scraped, "zoumadi_broker_write_refusals_total", Map.of("code", "SYS_PART_RECORDS_CAPACITY_EXHAUSTED"));
            sample(scraped, "zoumadi_parts", Map.of());
            sample(scraped, "zoumadi_part_claimed", Map.of("part", "2"));
            // The release and the commit the build was given; a build that names none says so.
            String commit = built().getProperty("commit");
            assertEquals(System.getProperty("zoumadi.commit"), commit, "the commit the build was given");
            assertTrue(scraped.lines().anyMatch(l -> l.startsWith("zoumadi_build_info{") && l.endsWith(" 1.0")
                    && l.contains("version=\"development\"") && l.contains("commit=\"" + commit + "\"")), scraped);
            // The usual process and JVM metrics.
            sample(scraped, "process_cpu_seconds_total", Map.of());
            sample(scraped, "jvm_memory_used_bytes", Map.of("area", "heap"));
            assertFalse(scraped.contains("1-7-1"), "no metric carries an instance");
        }
    }

    @Test
    void theLinesAnOperatorActsOnNameAnInstanceOnlyByItsDigest() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Signals signals = new Signals(new PrintStream(out, true, StandardCharsets.UTF_8))) {
            signals.incident(3, "failure", "BUS_RETRIES_EXHAUSTED", "check.credit", "orders", "3-17-1");
            signals.faulted(3, "done", "orders", "3-18-1");
            signals.loadDecided(1, null);
            signals.loadDecided(1, "VAL_BPMN_PARSE_FAILED");
        }
        String lines = out.toString(StandardCharsets.UTF_8);
        JsonNode incident = line(lines, "Incident raised", 0);
        assertEquals("BUS_RETRIES_EXHAUSTED", incident.get("code").asText());
        assertEquals(Map.of("part", 3, "kind", "failure", "jobType", "check.credit", "workflow", "orders",
                "instance", digest("3-17-1")), JSON.convertValue(incident.get("context"), Map.class));
        JsonNode faulted = line(lines, "Instance Faulted", 0);
        assertEquals("SYS_FOLD_UNPROCESSABLE", faulted.get("code").asText());
        assertEquals(digest("3-18-1"), faulted.get("context").get("instance").asText());
        assertFalse(lines.contains("3-17-1") || lines.contains("3-18-1"), "no line carries an instance's identity");
        assertFalse(line(lines, "Load decided", 0).has("code"), "a load carried out");
        assertEquals("VAL_BPMN_PARSE_FAILED", line(lines, "Load decided", 1).get("code").asText());
    }

    @Test
    void whatTheBrokerClientReportsIsLoggedWithoutTheSubjectItQuotes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Signals signals = new Signals(new PrintStream(out, true, StandardCharsets.UTF_8))) {
            // NATS' text of a publish its permissions refused names the subject, and a subject names an instance.
            signals.reported("error", "Permissions Violation for Publish to \"rec.3.inst.3-17-1.orders\"");
        }
        String lines = out.toString(StandardCharsets.UTF_8);
        JsonNode reported = line(lines, "Broker client reported", 0);
        assertEquals("WARN", reported.get("level").asText());
        assertEquals(Map.of("report", "error", "detail", "Permissions Violation for Publish to \"...\""),
                JSON.convertValue(reported.get("context"), Map.class));
        assertFalse(lines.contains("3-17-1"), "no line carries an instance's identity");
    }

    @Test
    void aReasonIsGivenWithoutTheTextItQuotes() {
        assertEquals("java.lang.IllegalStateException: no record at \"...\"",
                Signals.unquoted("java.lang.IllegalStateException: no record at \"rec.3.inst.3-17-1.orders\" after \"x\""));
        assertEquals("nothing quoted", Signals.unquoted("nothing quoted"));
        assertEquals(null, Signals.unquoted(null));
    }

    @Test
    void aReasonKeepsNothingFromItsFirstQuoteToItsLast() {
        // Jackson quotes an offending token in single quotes.
        assertEquals("com.fasterxml.jackson.core.JsonParseException: Unrecognized token \"...\": was expecting a value",
                Signals.unquoted("com.fasterxml.jackson.core.JsonParseException: Unrecognized token 'SecretOrderValue': "
                        + "was expecting a value"));
        // An apostrophe before a quoted value does not let the value through.
        assertEquals("can\"...\" end", Signals.unquoted("can't read 'SecretOrderValue' end"));
        // Nor does text quoted inside other quoted text.
        assertEquals("bad: \"...\" end", Signals.unquoted("bad: \"{\"instance\":\"3-17-1\"}\" end"));
        assertEquals("a \"...\" b", Signals.unquoted("a 'x \"3-17-1\" y' b"));
    }

    @Test
    void anUnknownFormatIsRefusedInOneLineWithoutATrace() throws Exception {
        try (Signals signals = new Signals(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))) {
            signals.serve(0);
            // The requests of the security scan: an unknown value of the exporter's debug parameter.
            for (String value : List.of("text:", "openmetrics:", "prometheus-protobuf:")) {
                HttpResponse<String> refused = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + signals.port() + "/metrics?debug=" + value)).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(500, refused.statusCode());
                assertEquals(1, refused.body().strip().lines().count(), refused.body());
                assertFalse(refused.body().contains("Exception"), refused.body());
            }
        }
    }

    /** What the build wrote of itself beside the classes. */
    private static java.util.Properties built() throws Exception {
        java.util.Properties built = new java.util.Properties();
        try (var in = Signals.class.getResourceAsStream("build.properties")) {
            assertTrue(in != null, "build.properties beside the classes");
            built.load(in);
        }
        return built;
    }

    private static String scrape(int port) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    /** A sample of {@code name} with at least {@code labels}. */
    private static void sample(String scraped, String name, Map<String, String> labels) {
        boolean found = scraped.lines().filter(l -> l.startsWith(name + "{") || l.startsWith(name + " "))
                .anyMatch(l -> labels.entrySet().stream().allMatch(e -> l.contains(e.getKey() + "=\"" + e.getValue() + "\"")));
        assertTrue(found, name + " " + labels + " in:\n" + String.join("\n",
                scraped.lines().filter(l -> l.startsWith(name.replaceAll("_(count|total)$", ""))).toList()));
    }

    private static JsonNode line(String lines, String message, int index) throws Exception {
        List<JsonNode> found = new java.util.ArrayList<>();
        for (String line : lines.split("\n")) {
            JsonNode node = JSON.readTree(line);
            if (message.equals(node.path("message").asText())) found.add(node);
        }
        assertTrue(found.size() > index, message + " in:\n" + lines);
        return found.get(index);
    }

    private static String digest(String identity) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getBytes(StandardCharsets.UTF_8)));
    }
}
