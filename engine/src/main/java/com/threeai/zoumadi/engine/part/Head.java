// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * A part's head: the engine that holds the part, its takeover — the position at which the broker stored the
 * head that took the part — and the position of the last command decided. A takeover's own head has no takeover yet;
 * every later head of that holder names it.
 */
public record Head(String holder, Long takeover, long decided) {

    /** A part never taken. */
    public static final Head NONE = new Head(null, null, 0);

    private static final ObjectMapper JSON = new ObjectMapper();

    public boolean isHeld() {
        return holder != null;
    }

    /** The head with which {@code engine} takes the part; it keeps the last command decided. */
    public Head takenBy(String engine) {
        return new Head(engine, null, decided);
    }

    /** This head, of a takeover the broker stored at {@code position}. */
    public Head at(long position) {
        return new Head(holder, position, decided);
    }

    /** The head written with the decision of the command at {@code position}. */
    public Head decided(long position) {
        return new Head(holder, takeover, position);
    }

    public byte[] json() {
        ObjectNode node = JSON.createObjectNode().put("kind", "head").put("holder", holder).put("decided", decided);
        if (takeover == null) node.putNull("takeover");
        else node.put("takeover", takeover);
        try {
            return JSON.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Head parse(byte[] data) {
        try {
            JsonNode node = JSON.readTree(data);
            JsonNode takeover = node.get("takeover");
            return new Head(node.get("holder").asText(), takeover == null || takeover.isNull() ? null : takeover.asLong(),
                    node.get("decided").asLong());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
