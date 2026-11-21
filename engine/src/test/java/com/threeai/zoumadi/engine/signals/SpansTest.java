// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.signals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.ReadableSpan;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spans: none unless the deployment gives a collector's address, and then one for each
 * command decided, in the command's trace, which its jobs and go on carry on; with spans off they carry the command's
 * traceparent as it came. With spans on, a line logged while a decision is made names its trace and span. A decision
 * that ends in a {@code SYS_} code or makes an instance Faulted is a span in error; a command refused for its sender is
 * not, as a server's span is not for a client's error.
 */
class SpansTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";
    private static final String TRACEPARENT = "00-" + TRACE + "-b7ad6b7169203331-01";

    @Test
    void withNoAddressThereIsNoSpanAndTheCommandsTraceGoesOnAsItCame() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Signals signals = new Signals(new PrintStream(out, true, StandardCharsets.UTF_8))) {
            try (Signals.Decided decided = signals.deciding(1, "done", TRACEPARENT, "vendor=a")) {
                assertEquals(Map.of("traceparent", TRACEPARENT, "tracestate", "vendor=a"), decided.carried());
                signals.incident(1, "done", "BUS_RETRIES_EXHAUSTED", "check.credit", "orders", "1-7-1");
            }
            try (Signals.Decided decided = signals.deciding(1, "start", null, null)) {
                assertEquals(Map.of(), decided.carried(), "a command with no trace gives none");
            }
        }
        assertFalse(JSON.readTree(out.toString(StandardCharsets.UTF_8).lines().findFirst().orElseThrow()).has("trace"));
    }

    @Test
    void withAnAddressEachDecisionIsASpanInTheCommandsTraceSentToTheCollector() throws Exception {
        List<byte[]> received = new CopyOnWriteArrayList<>();
        List<String> types = new CopyOnWriteArrayList<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        collector.createContext("/v1/traces", exchange -> {
            received.add(exchange.getRequestBody().readAllBytes());
            types.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            String carried;
            try (Signals signals = new Signals(new PrintStream(out, true, StandardCharsets.UTF_8))) {
                signals.trace("http://127.0.0.1:" + collector.getAddress().getPort());
                try (Signals.Decided decided = signals.deciding(2, "done", TRACEPARENT, null)) {
                    carried = decided.carried().get("traceparent");
                    signals.incident(2, "done", "BUS_RETRIES_EXHAUSTED", "check.credit", "orders", "2-7-1");
                    decided.result("BUS_INVALID_STATE");
                }
            }
            // The decision's span is a child in the command's trace: the same trace, a span of its own.
            String[] parts = carried.split("-");
            assertEquals(TRACE, parts[1]);
            assertNotEquals("b7ad6b7169203331", parts[2]);
            JsonNode line = JSON.readTree(out.toString(StandardCharsets.UTF_8).lines().findFirst().orElseThrow());
            assertEquals(TRACE, line.get("trace").asText());
            assertEquals(parts[2], line.get("span").asText());
            // Closing the signals sends what is left to the collector, over OTLP.
            assertFalse(received.isEmpty(), "the collector received the span");
            assertTrue(types.get(0).startsWith("application/x-protobuf"), types.get(0));
            byte[] trace = HexFormat.of().parseHex(TRACE);
            assertTrue(received.stream().anyMatch(body -> contains(body, trace)), "the span names the command's trace");
        } finally {
            collector.stop(0);
        }
    }

    @Test
    void aDecisionTheEngineFailedIsASpanInErrorAndARefusalForItsSenderIsNot() {
        try (Signals signals = new Signals(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8))) {
            // A collector that does not answer: no decision waits on it.
            signals.trace("http://127.0.0.1:1");
            assertEquals(StatusCode.ERROR, status(signals, "SYS_PART_RECORDS_BROKER_REFUSAL_10097"));
            assertEquals(StatusCode.ERROR, status(signals, "SYS_FOLD_UNPROCESSABLE"),
                    "a decision that makes an instance Faulted");
            for (String code : new String[] {null, "VAL_REQUIRED_FIELD", "BUS_INVALID_STATE", "RES_NOT_FOUND"}) {
                assertEquals(StatusCode.UNSET, status(signals, code), String.valueOf(code));
            }
        }
    }

    /** The status of a decision's span that ended with {@code code}. */
    private static StatusCode status(Signals signals, String code) {
        try (Signals.Decided decided = signals.deciding(1, "done", null, null)) {
            decided.result(code);
            return ((ReadableSpan) decided.span()).toSpanData().getStatus().getStatusCode();
        }
    }

    private static boolean contains(byte[] body, byte[] part) {
        outer:
        for (int i = 0; i + part.length <= body.length; i++) {
            for (int k = 0; k < part.length; k++) if (body[i + k] != part[k]) continue outer;
            return true;
        }
        return false;
    }
}
