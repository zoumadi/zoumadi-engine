// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;

import java.util.List;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static com.threeai.zoumadi.engine.part.Forms.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One instance of one workflow walked through its steps, each command decided as the part processor decides it. */
final class Walk {

    static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);

    final Store store = new Store(3, new Head("n1", 1L, 9));
    private final Decision.Limits limits;
    private long position = 10;

    Walk(Step... steps) {
        this(LIMITS, steps);
    }

    Walk(Decision.Limits limits, Step... steps) {
        this.limits = limits;
        store.load("orders", 1, steps);
    }

    /** Starts the instance with {@code data}, the items of a data map; every record it writes is in its form. */
    Decision start(String data) throws Exception {
        return carriedOut(decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{" + data + "}}"));
    }

    /** A done of the instance's job with {@code data}. */
    Decision done(String data) throws Exception {
        return carriedOut(refusable(data));
    }

    Decision refusable(String data) throws Exception {
        JsonNode job = job();
        return decide("cmd.3.done.worker-1." + job.get("type").asText(), "{\"instance\":\"3-10-1\",\"step\":\""
                + job.get("step").asText() + "\",\"job\":\"" + job.get("id").asText() + "\",\"try\":" + job.get("try").asInt()
                + ",\"data\":{" + data + "}}");
    }

    /** A business error of the instance's job, with a detail and with data, the items of a data map, when not null. */
    Decision error(String code, String detail, String data) throws Exception {
        return carriedOut(refusableError(code, detail, data));
    }

    Decision refusableError(String code, String detail, String data) throws Exception {
        JsonNode job = job();
        return decide("cmd.3.error.worker-1." + job.get("type").asText(), "{\"instance\":\"3-10-1\",\"step\":\""
                + job.get("step").asText() + "\",\"job\":\"" + job.get("id").asText() + "\",\"try\":" + job.get("try").asInt()
                + ",\"errorCode\":\"" + code + "\"" + (detail == null ? "" : ",\"errorDetail\":\"" + detail + "\"")
                + (data == null ? "" : ",\"data\":{" + data + "}") + "}");
    }

    /** The job {@code id} of the instance, whichever its latest job is. */
    JsonNode job(String id) throws Exception {
        return JSON.readTree(store.last(3, "rec.3.job.3-10-1." + id + ".>").data());
    }

    Decision operator(String kind) throws Exception {
        return carriedOut(decide("cmd.3." + kind + ".operator-1", "{\"instance\":\"3-10-1\"}"));
    }

    Decision decide(String subject, String body) throws Exception {
        return store.decide(position++, subject, body, limits);
    }

    /** The one go on a decision gives, or null when it gives none. */
    static Decision.GoOn goOn(Decision d) {
        assertTrue(d.goOns().size() <= 1, () -> "more than one go on: " + d.goOns());
        return d.goOns().isEmpty() ? null : d.goOns().get(0);
    }

    static Decision carriedOut(Decision d) {
        assertEquals("carried out", d.result(), () -> d.code() + " " + new String(d.records().get(d.records().size() - 2)
                .data(), java.nio.charset.StandardCharsets.UTF_8));
        for (Record record : d.records()) {
            String form = record.subject().contains(".inst.") ? "Instance" : record.subject().contains(".job.") ? "Job"
                    : record.subject().contains(".time.") ? "TimeRecord"
                    : record.subject().contains(".out.") ? "Outcome" : "Head";
            assertEquals(List.of(), WireContract.errors(form, record.data()), record.subject());
        }
        return d;
    }

    JsonNode instance() throws Exception {
        return JSON.readTree(store.get("rec.3.inst.3-10-1.orders"));
    }

    /** The instance's latest job. */
    JsonNode job() throws Exception {
        return JSON.readTree(store.last(3, "rec.3.job.3-10-1.>").data());
    }

    /** Puts an item into the instance's data, as no command can: what a retry would then find. */
    void set(String name, String item) throws Exception {
        ObjectNode instance = (ObjectNode) instance();
        ((ObjectNode) instance.get("data")).set(name, JSON.readTree(item));
        store.put("rec.3.inst.3-10-1.orders", bytes(instance));
    }

    /** Where the instance stands: its step, or its state when it has ended. */
    String at() throws Exception {
        return instance().get("step").asText() + (instance().get("state").asText().equals("COMPLETE") ? " complete" : "");
    }

    /** An instance's or a job's incident without its reason, as text; "none" when it has none. */
    static String incident(JsonNode record) {
        if (!record.has("incident")) return "none";
        ObjectNode incident = record.get("incident").deepCopy();
        incident.remove("reason");
        return incident.toString();
    }

    static Step.Path path(String id, String to, String condition) {
        return new Step.Path(id, to, condition);
    }

    static String number(long value) {
        return "{\"type\":\"Long\",\"value\":" + value + "}";
    }

    static String text(String value) {
        return "{\"type\":\"String\",\"value\":\"" + value + "\"}";
    }

    static String yes(boolean value) {
        return "{\"type\":\"Boolean\",\"value\":" + value + "}";
    }
}
