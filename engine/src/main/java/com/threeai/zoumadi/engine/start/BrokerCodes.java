// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import io.nats.client.support.NatsJetStreamConstants;

/**
 * The broker's codes the engine acts on, each named as NATS names it in its JetStream error list; the client library's
 * own name is used where it has one. What the engine does on each is said where it acts.
 */
public final class BrokerCodes {

    /** A status the client gives without the broker's code, as when no server answers yet. */
    public static final int NONE = io.nats.client.api.Error.NOT_SET;
    /** {@code JSClusterNotAvailErr}: JetStream system temporarily unavailable. */
    public static final int CLUSTER_NOT_AVAILABLE = 10008;
    /** {@code JSInsufficientResourcesErr}: insufficient resources. */
    public static final int INSUFFICIENT_RESOURCES = 10023;
    /** {@code JSNoMessageFoundErr}: no message found. */
    public static final int NO_MESSAGE_FOUND = NatsJetStreamConstants.JS_NO_MESSAGE_FOUND_ERR;
    /** {@code JSStorageResourcesExceededErr}: insufficient storage resources available. */
    public static final int STORAGE_RESOURCES_EXCEEDED = 10047;
    /** {@code JSStreamNameExistErr}: stream name already in use with a different configuration. */
    public static final int STREAM_NAME_EXISTS = 10058;
    /** {@code JSStreamNotFoundErr}: stream not found. */
    public static final int STREAM_NOT_FOUND = 10059;
    /** {@code JSStreamWrongLastSequenceErrF}: wrong last sequence, the condition of a write. */
    public static final int WRONG_LAST_SEQUENCE = NatsJetStreamConstants.JS_WRONG_LAST_SEQUENCE;
    /** {@code JSStreamStoreFailedF}: a store failed, for the reason its text gives. */
    public static final int STREAM_STORE_FAILED = 10077;
    /** {@code JSStreamHeaderExceedsMaximumErr}: header size exceeds maximum allowed of 64k. */
    public static final int STREAM_HEADER_EXCEEDS_MAXIMUM = 10097;

    private BrokerCodes() {
    }

    /**
     * Whether a refused read is JetStream that cannot answer yet, which is waited for and not logged as a refusal:
     * {@link #CLUSTER_NOT_AVAILABLE} or {@link #NONE}.
     */
    public static boolean notYet(int code) {
        return code == CLUSTER_NOT_AVAILABLE || code == NONE;
    }
}
