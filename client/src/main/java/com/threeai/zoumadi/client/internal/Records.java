// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.threeai.zoumadi.client.Outcome;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The records the libraries read and the keys they are kept under ({@code api/asyncapi.yaml}). Not part of the
 * libraries' API: the client and worker libraries share it, and it may change in any release.
 */
public final class Records {

    /** Reads JSON keeping every number exactly as written, so that data is carried as it was written. */
    public static final ObjectMapper EXACT = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();

    // An identity: no dot, whitespace, control character, '*' or '>', so that an identity is one token of a channel.
    private static final Pattern TOKEN = Pattern.compile(
            "[^.*>\\x{0}-\\x{20}\\x{7F}-\\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}]+");

    private Records() {
    }

    /** Refuses a sender's identity that cannot be one token of a channel. */
    public static void token(String what, String value) {
        if (value == null || !TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(what + " must hold no dot, whitespace, control character, '*' or '>'");
        }
    }

    /** Where a command's outcome is kept: on its part's records, under the sender and its position. */
    public static String outcomeKey(int part, String sender, long position) {
        return "rec." + part + ".out." + sender + "." + position;
    }

    /** Reads the outcome record of the command at {@code position}. */
    public static Outcome outcome(long position, byte[] record) {
        JsonNode outcome;
        try {
            outcome = EXACT.readTree(record);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Outcome.Version> versions = new ArrayList<>();
        for (JsonNode v : outcome.path("versions")) {
            versions.add(new Outcome.Version(v.path("workflow").asText(), v.path("version").asInt()));
        }
        List<Outcome.Refusal> refusals = new ArrayList<>();
        for (JsonNode r : outcome.path("refusals")) {
            refusals.add(new Outcome.Refusal(text(r, "workflow"), text(r, "code"), text(r, "reason")));
        }
        return new Outcome(position, outcome.path("result").asText(), text(outcome, "code"), text(outcome, "reason"),
                text(outcome, "instance"), versions, refusals);
    }

    /** A field's text, or null when it is absent or null. */
    public static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
