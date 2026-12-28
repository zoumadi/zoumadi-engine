// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Arrays;
import java.util.Set;

/**
 * A job's latest value, read in its form of {@code api/asyncapi.yaml} from its record under
 * {@code rec.<p>.job.<instance>.<job>.<type>}. A decision writes a copy of it, so a field this engine does not know is
 * kept as it was read. The time keeper reads it too, and only through what is public here.
 */
public final class Job {

    static final Set<String> STATES = Set.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "INCIDENT", "DONE",
            "ERROR_CAUGHT", "CANCELLED");

    final String subject;
    private final ObjectNode node;

    private Job(String subject, ObjectNode node) {
        this.subject = subject;
        this.node = node;
    }

    /** The job whose record is under {@code subject}, or null when the record is not in its form. */
    public static Job read(String subject, byte[] data) {
        String[] tokens = subject.split("\\.");
        JsonNode node = Forms.read(data);
        if (node == null || !node.isObject() || tokens.length < 6) return null;
        boolean inForm = "job".equals(node.path("kind").asText())
                && node.path("id").asText().equals(tokens[4])
                && node.path("instance").asText().equals(tokens[3])
                && node.path("type").asText().equals(String.join(".", Arrays.copyOfRange(tokens, 5, tokens.length)))
                && node.path("workflow").isTextual()
                && node.path("version").isIntegralNumber()
                && node.path("step").isTextual()
                && node.path("try").isIntegralNumber() && node.path("try").asLong() >= 1
                && node.path("triesLeft").isIntegralNumber() && node.path("triesLeft").asLong() >= 0
                && STATES.contains(node.path("state").asText())
                && node.path("revision").isIntegralNumber()
                && Forms.dataMap(node.path("data"))
                && (!node.has("incident") || node.get("incident").isObject())
                && (!node.has("error") || node.get("error").isObject())
                && (!node.has("wait") || node.get("wait").isTextual()
                        && Forms.DURATION.matcher(node.get("wait").asText()).matches());
        return inForm ? new Job(subject, (ObjectNode) node) : null;
    }

    public String id() {
        return node.get("id").asText();
    }

    public String state() {
        return node.get("state").asText();
    }

    String step() {
        return node.get("step").asText();
    }

    String instance() {
        return node.get("instance").asText();
    }

    public String type() {
        return node.get("type").asText();
    }

    /** The data the job was issued with: its instance's, with its task's inputs over it. */
    JsonNode data() {
        return node.get("data");
    }

    int tryNumber() {
        return node.get("try").asInt();
    }

    int triesLeft() {
        return node.get("triesLeft").asInt();
    }

    public long revision() {
        return node.get("revision").asLong();
    }

    /** The wait before its next try, which a Retry waiting job carries; null in any other state. */
    public Duration waitTime() {
        return node.has("wait") ? Duration.parse(node.get("wait").asText()) : null;
    }

    /** Neither Done, Error caught nor Cancelled: a finished job is never written again. */
    boolean open() {
        return !state().equals("DONE") && !state().equals("ERROR_CAUGHT") && !state().equals("CANCELLED");
    }

    /**
     * A copy for the decision at {@code position} to change and write. It carries no wait: a job keeps one only while
     * it
     * is Retry waiting, and the decision that makes it so writes its wait.
     */
    ObjectNode next(long position) {
        ObjectNode next = node.deepCopy().put("revision", position);
        next.remove("wait");
        return next;
    }

    /** The job as the decision at {@code position} writes it Cancelled: given to no worker, its incident ended. */
    ObjectNode cancelled(long position) {
        ObjectNode next = next(position).put("state", "CANCELLED");
        next.remove("incident");
        return next;
    }
}
