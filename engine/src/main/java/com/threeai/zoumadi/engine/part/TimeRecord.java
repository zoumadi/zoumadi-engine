// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

import static com.threeai.zoumadi.engine.part.Forms.JSON;

/**
 * One start of a step with a time, in its form of {@code api/asyncapi.yaml}, under
 * {@code rec.<p>.time.<instance>.<start>}: written once as running and once as ended, with the event and the due moment
 * its instance carries. The time keeper reads it, and no decision does.
 *
 * @param instance the instance whose step has the time
 * @param start    the start of the step: the position of the decision that started it
 * @param due      when the time comes
 * @param runs     whether the time still runs
 */
public record TimeRecord(String instance, long start, Instant due, boolean runs) {

    static String subject(int part, String instance, long start) {
        return "rec." + part + ".time." + instance + "." + start;
    }

    /** The record of {@code time}, an instance's, as running or as ended. */
    static Record of(int part, String instance, JsonNode time, boolean running) {
        long start = time.get("start").asLong();
        return new Record(subject(part, instance, start), Forms.bytes(JSON.createObjectNode().put("kind", "time")
                .put("instance", instance).put("start", start).put("event", time.get("event").asText())
                .put("due", time.get("due").asText()).put("state", running ? "RUNNING" : "ENDED")));
    }

    /** The time record under {@code subject}, or null when the record is not in its form. */
    public static TimeRecord read(String subject, byte[] data) {
        String[] tokens = subject.split("\\.");
        JsonNode node = Forms.read(data);
        if (node == null || !node.isObject() || tokens.length != 5) return null;
        String state = node.path("state").asText();
        boolean inForm = "time".equals(node.path("kind").asText())
                && node.path("instance").asText().equals(tokens[3])
                && node.path("start").isIntegralNumber() && node.path("start").asText().equals(tokens[4])
                && node.path("event").isTextual()
                && node.path("due").isTextual() && Forms.moment(node.get("due").asText())
                && (state.equals("RUNNING") || state.equals("ENDED"));
        return inForm ? new TimeRecord(tokens[3], node.get("start").asLong(), Instant.parse(node.get("due").asText()),
                state.equals("RUNNING")) : null;
    }
}
