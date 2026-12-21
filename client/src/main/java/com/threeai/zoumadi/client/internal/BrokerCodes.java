// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

/**
 * The broker's codes the libraries act on, each named as NATS names it in its JetStream error list. Not part of the
 * libraries' API: the client and worker libraries share it, and it may change in any release.
 */
public final class BrokerCodes {

    /** A status the client gives without the broker's code, as when no server answers yet. */
    public static final int NONE = io.nats.client.api.Error.NOT_SET;
    /** {@code JSClusterNotAvailErr}: JetStream system temporarily unavailable. */
    public static final int CLUSTER_NOT_AVAILABLE = 10008;
    /** {@code JSInsufficientResourcesErr}: insufficient resources. */
    public static final int INSUFFICIENT_RESOURCES = 10023;
    /** {@code JSStorageResourcesExceededErr}: insufficient storage resources available. */
    public static final int STORAGE_RESOURCES_EXCEEDED = 10047;
    /** {@code JSStreamStoreFailedF}: a store failed, for the reason its text gives. */
    public static final int STREAM_STORE_FAILED = 10077;
    /** {@code JSConsumerAlreadyExists}: a consumer of the name exists with other settings. */
    public static final int CONSUMER_ALREADY_EXISTS = 10148;

    private BrokerCodes() {
    }

    /**
     * Whether a refusal is JetStream that cannot answer yet, which is waited for: {@link #CLUSTER_NOT_AVAILABLE} or
     * {@link #NONE}.
     */
    public static boolean notYet(int code) {
        return code == CLUSTER_NOT_AVAILABLE || code == NONE;
    }
}
