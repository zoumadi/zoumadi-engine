// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import io.nats.client.impl.Headers;

import java.util.regex.Pattern;

/**
 * A command the client library will send: a load, retry, restrict, lift or cancel, or a start ({@link StartRequest}).
 * The client makes it; {@link #trace} adds the trace its program gives; {@link #send} sends it.
 */
public class Request {

    // The spec's TraceParent: a W3C trace context traceparent.
    private static final Pattern TRACEPARENT = Pattern.compile("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");

    final ZoumadiClient client;
    private final int part;
    private final String subject;
    private final byte[] body;
    private String traceparent;
    private String tracestate;

    Request(ZoumadiClient client, int part, String subject, byte[] body) {
        this.client = client;
        this.part = part;
        this.subject = subject;
        this.body = body;
    }

    /**
     * Puts the W3C trace context its program gives on the command; the engine continues that trace.
     *
     * @param traceparent a W3C {@code traceparent}
     * @param tracestate  a W3C {@code tracestate}, or null for none
     */
    public Request trace(String traceparent, String tracestate) {
        if (traceparent == null || !TRACEPARENT.matcher(traceparent).matches()) {
            throw new IllegalArgumentException("a trace needs a W3C traceparent");
        }
        this.traceparent = traceparent;
        this.tracestate = tracestate;
        return this;
    }

    /**
     * Sends the command and returns where its outcome will be: its part and the position the broker's answer names
     * (accepted).
     *
     * @throws NotAccepted when the broker did not store it, with the code that names why
     * @throws NotKnown    when its answer was lost; the program may send it again, and a start sent again within the
     *                     repeat window takes effect once, while any other command is decided by the state it finds
     */
    public Sent send() throws NotAccepted, NotKnown {
        return client.publish(this);
    }

    int part() {
        return part;
    }

    String subject() {
        return subject;
    }

    byte[] body() {
        return body;
    }

    Headers headers() {
        Headers headers = new Headers();
        if (traceparent != null) headers.put("traceparent", traceparent);
        if (tracestate != null) headers.put("tracestate", tracestate);
        return headers;
    }
}
