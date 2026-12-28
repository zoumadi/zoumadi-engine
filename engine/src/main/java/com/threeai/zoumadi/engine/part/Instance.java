// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.Set;

import static com.threeai.zoumadi.engine.part.Forms.JSON;

/**
 * An instance's latest value, read in its form of {@code api/asyncapi.yaml} from its record under
 * {@code rec.<p>.inst.<instance>.<workflow>}. A decision writes a copy of it, so a field this engine does not know is
 * kept as it was read.
 */
final class Instance {

    static final Set<String> STATES = Set.of("ACTIVE", "RESTRICTED", "FAULTED", "COMPLETE", "TERMINATED");

    final String subject;
    private final ObjectNode node;

    private Instance(String subject, ObjectNode node) {
        this.subject = subject;
        this.node = node;
    }

    /** The instance whose record is under {@code subject}, or null when the record is not in its form. */
    static Instance read(String subject, byte[] data) {
        JsonNode node = Forms.read(data);
        if (node == null || !node.isObject()) return null;
        boolean inForm = "instance".equals(node.path("kind").asText())
                && node.path("id").asText().equals(id(subject))
                && node.path("workflow").asText().equals(workflow(subject))
                && STATES.contains(node.path("state").asText())
                && node.path("revision").isIntegralNumber()
                && Forms.dataMap(node.path("data"))
                && (!node.has("step") || node.get("step").isTextual())
                && (!node.has("version") || node.get("version").isIntegralNumber())
                && (!node.has("incident") || node.get("incident").isObject())
                && time(node.get("time"))
                && link(node.get("callingInstance"))
                && link(node.get("calledInstance"));
        return inForm ? new Instance(subject, (ObjectNode) node) : null;
    }

    /**
     * Whether a link to another instance, when the record holds one, is an instance identity. The link goes into the
     * subject the other instance's record is read by, so a text of another form is no link.
     */
    private static boolean link(JsonNode identity) {
        return identity == null || identity.isTextual() && Forms.INSTANCE.matcher(identity.asText()).matches();
    }

    /** Whether the time of its step, when the record holds one, is in its form: its event, its due moment and its start. */
    private static boolean time(JsonNode time) {
        if (time == null) return true;
        JsonNode start = time.path("start");
        return time.path("event").isTextual() && !time.get("event").asText().isEmpty()
                && time.path("due").isTextual() && Forms.moment(time.get("due").asText())
                && start.isIntegralNumber() && start.canConvertToLong() && start.asLong() >= 1
                && (!time.has("come") || time.get("come").isBoolean() && time.get("come").asBoolean());
    }

    /**
     * What a decision knows of an instance whose record is not in its form: its identity and workflow, which its
     * subject names, and empty data.
     */
    static ObjectNode unreadable(String subject) {
        ObjectNode node = JSON.createObjectNode().put("kind", "instance").put("id", id(subject))
                .put("workflow", workflow(subject));
        node.putObject("data");
        return node;
    }

    String state() {
        return node.get("state").asText();
    }

    /** The step it stands at, or null before it stands at one. */
    String step() {
        return node.has("step") ? node.get("step").asText() : null;
    }

    String workflow() {
        return node.get("workflow").asText();
    }

    long version() {
        return node.path("version").asLong();
    }

    long revision() {
        return node.get("revision").asLong();
    }

    boolean hasIncident() {
        return node.has("incident");
    }

    /** Whether its step's incident is of one of the task's inputs, worked out when its job was issued or retried. */
    boolean hasInputIncident() {
        return hasIncident() && node.get("incident").has("input");
    }

    /** Whether its step's incident is of a time that is not usable, worked out when the step was to start. */
    boolean hasTimerIncident() {
        return hasIncident() && node.get("incident").has("timer");
    }

    /** The time of its step, or null when its step has none or has not started. */
    JsonNode time() {
        return node.get("time");
    }

    /** Whether the time of its step has come while it was Restricted, which its lift then decides by. */
    boolean timeHasCome() {
        return time() != null && time().has("come");
    }

    /** Whether another instance called it, so that it is not a root. */
    boolean called() {
        return node.has("callingInstance");
    }

    /** The instance it called, or null when it calls none. */
    String calledInstance() {
        return node.has("calledInstance") ? node.get("calledInstance").asText() : null;
    }

    /** The instance that called it, or null for a root. */
    String callingInstance() {
        return node.has("callingInstance") ? node.get("callingInstance").asText() : null;
    }

    boolean ended() {
        return state().equals("COMPLETE") || state().equals("TERMINATED");
    }

    /** A copy for the decision at {@code position} to change and write. */
    ObjectNode next(long position) {
        return node.deepCopy().put("revision", position);
    }

    static String id(String subject) {
        return subject.split("\\.")[3];
    }

    static String workflow(String subject) {
        String[] tokens = subject.split("\\.");
        return String.join(".", Arrays.copyOfRange(tokens, 4, tokens.length));
    }
}
