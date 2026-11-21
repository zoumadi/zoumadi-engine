// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import io.nats.client.impl.Headers;

/**
 * A start: the workflow and the request identity, and optionally starting data and a correlation
 * key. Its part comes from the sender, the request identity and the number of parts; its message identity from the
 * sender, the request identity and a digest of its content.
 */
public final class StartRequest extends Request {

    private final String sender;
    private final String workflow;
    private final String requestId;
    private final int parts;
    private String data = "{}";
    private String correlationKey;

    StartRequest(ZoumadiClient client, String sender, String workflow, String requestId, int parts) {
        super(client, 0, null, null);
        this.sender = sender;
        this.workflow = workflow;
        this.requestId = requestId;
        this.parts = parts;
        command();
    }

    /** The starting data: a JSON object of data items, each a typed value as {@code api/asyncapi.yaml} gives it. */
    public StartRequest data(String data) {
        String before = this.data;
        this.data = data;
        try {
            command().body();
        } catch (IllegalArgumentException e) {
            this.data = before;
            throw e;
        }
        return this;
    }

    /** The caller's own reference for the instance; null for none. The engine checks its limit. */
    public StartRequest correlationKey(String correlationKey) {
        this.correlationKey = correlationKey;
        return this;
    }

    @Override
    public StartRequest trace(String traceparent, String tracestate) {
        super.trace(traceparent, tracestate);
        return this;
    }

    StartCommand command() {
        return new StartCommand(sender, requestId, data, correlationKey, workflow, parts);
    }

    @Override
    int part() {
        return command().part();
    }

    @Override
    String subject() {
        return command().subject();
    }

    @Override
    byte[] body() {
        return command().body();
    }

    @Override
    Headers headers() {
        Headers headers = super.headers();
        headers.put("Nats-Msg-Id", command().messageId());
        return headers;
    }
}
