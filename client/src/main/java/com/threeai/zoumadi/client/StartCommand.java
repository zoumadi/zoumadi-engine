// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.client.internal.Records;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * A start as it goes on the wire ({@code api/asyncapi.yaml}): its part, derived from the sender
 * and the request identity and the number of parts; its channel, which names the part, the kind, the sender and the
 * workflow; its body; and its message identity, the sender, the request identity and a digest of its content, by which
 * the broker's duplicate window answers a start sent again with the first one's position.
 *
 * @param data           the starting data, a JSON object of data items as the caller wrote it
 * @param correlationKey the caller's own reference for the instance; null when the start carries none
 */
record StartCommand(String sender, String requestId, String data, String correlationKey, String workflow,
                    int parts) {

    /** Reads JSON keeping every number exactly as written, so the data is carried as the caller wrote it. */
    static final ObjectMapper EXACT = Records.EXACT;

    // A workflow's name: segments of letters, digits and "- _ / =" joined by single dots, at most 256 characters.
    private static final Pattern WORKFLOW = Pattern.compile("[A-Za-z0-9_/=-]+(\\.[A-Za-z0-9_/=-]+)*");
    // A request identity: 1 to 256 letters, digits and "/ _ = . -". It holds no ':', so a message identity reads back one way only.
    private static final Pattern REQUEST = Pattern.compile("[A-Za-z0-9/_=.-]{1,256}");

    public StartCommand {
        token("sender", sender);
        workflowName(workflow);
        if (requestId == null || !REQUEST.matcher(requestId).matches()) {
            throw new IllegalArgumentException(
                    "a start needs a request identity of 1 to 256 letters, digits, '/', '_', '=', '.' or '-'");
        }
        if (parts < 1) throw new IllegalArgumentException("the number of parts is at least 1");
    }

    /** A start that carries no correlation key. */
    public StartCommand(String sender, String requestId, String data, String workflow, int parts) {
        this(sender, requestId, data, null, workflow, parts);
    }

    /** The part, from 1 to the number of parts; the same sender and request identity always reach the same one. */
    public int part() {
        byte[] digest = sha256(sender + "\n" + requestId);
        long value = ((digest[0] & 0xffL) << 24) | ((digest[1] & 0xffL) << 16) | ((digest[2] & 0xffL) << 8) | (digest[3] & 0xffL);
        return (int) (value % parts) + 1;
    }

    public String subject() {
        return "cmd." + part() + ".start." + sender + "." + workflow;
    }

    /** The body: the request identity, the data and the correlation key; the channel names the rest. */
    public byte[] body() {
        ObjectNode body = EXACT.createObjectNode().put("requestId", requestId);
        body.set("data", items());
        if (correlationKey != null) body.put("correlationKey", correlationKey);
        try {
            return EXACT.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SHA-256 of the canonical form of the workflow, the data and the correlation key, in lowercase hexadecimal. */
    public String digest() {
        ObjectNode content = EXACT.createObjectNode().put("workflow", workflow);
        content.set("data", items());
        if (correlationKey != null) content.put("correlationKey", correlationKey);
        return HexFormat.of().formatHex(sha256(Canonical.of(content)));
    }

    public String messageId() {
        return sender + ":" + requestId + ":" + digest();
    }

    private JsonNode items() {
        JsonNode items;
        try {
            items = data == null ? EXACT.createObjectNode() : EXACT.readTree(data);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the data is not JSON", e);
        }
        if (items == null || !items.isObject()) throw new IllegalArgumentException("the data is a JSON object of data items");
        return items;
    }

    static void workflowName(String workflow) {
        if (workflow == null || workflow.length() > 256 || !WORKFLOW.matcher(workflow).matches()) {
            throw new IllegalArgumentException(
                    "workflow must be 1 to 256 letters, digits, '-', '_', '/' or '=', in segments joined by single dots");
        }
    }

    static void token(String what, String value) {
        Records.token(what, value);
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
