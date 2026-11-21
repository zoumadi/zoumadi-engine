// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The libraries' watch of one key on a part's records (a sender waits by watching the key, not by reading it
 * again and again). Not part of the libraries' API: the client and worker libraries share it, and it may change in any
 * release.
 *
 * <p>The watch is a reader the library names, created with its filter in the request's subject, read through a pull
 * bound to it by name, and removed: it reads no stream's state, so a client is granted the creation of readers filtered
 * on its own keys, the next message and a reader's removal, and nothing that lists the part's subjects
 * ({@code WatchGrantProbeTest}). A reader whose removal is lost is removed by the broker after {@link #LINGER}.
 */
public final class Watch {

    /** How long a watch waits for its record before it is made again. */
    static final Duration ROUND = Duration.ofSeconds(5);
    /** How long a watch the broker did not answer waits before it is made again. */
    static final Duration AGAIN = Duration.ofMillis(500);
    /** How long the broker keeps a reader nobody reads. */
    static final Duration LINGER = Duration.ofMinutes(1);

    private static final SecureRandom RANDOM = new SecureRandom();

    private Watch() {
    }

    /** The stream that holds part {@code part}'s records. */
    public static String stream(int part) {
        return "PART_" + part;
    }

    /**
     * The last record under {@code key} on part {@code part}'s records, as soon as there is one, or nothing when none
     * comes within {@code wait}. A watch that brings nothing for {@link #ROUND} is made again, and so is one the broker
     * does not answer: a watch made while the part's records elect a new leader may never bring what is written, and a
     * new watch brings a record already written at once.
     *
     * @throws IOException when the broker answered no watch at all within {@code wait}
     */
    public static Optional<byte[]> last(Connection connection, int part, String key, Duration wait)
            throws IOException, InterruptedException {
        JetStreamManagement jsm = connection.jetStreamManagement();
        JetStream js = connection.jetStream();
        String stream = stream(part);
        long end = System.nanoTime() + wait.toNanos();
        Exception unanswered = null;
        boolean watched = false;
        while (System.nanoTime() < end) {
            String name = "w" + HexFormat.of().formatHex(bytes());
            try {
                jsm.createConsumer(stream, ConsumerConfiguration.builder().name(name).filterSubject(key)
                        .deliverPolicy(DeliverPolicy.LastPerSubject).ackPolicy(AckPolicy.None)
                        .memStorage(true).numReplicas(1).inactiveThreshold(LINGER).build());
                try {
                    JetStreamSubscription sub = js.subscribe(null, PullSubscribeOptions.fastBind(stream, name));
                    try {
                        long left = end - System.nanoTime();
                        List<Message> got = sub.fetch(1, Duration.ofNanos(
                                Math.max(Duration.ofMillis(10).toNanos(), Math.min(left, ROUND.toNanos()))));
                        watched = true;
                        if (!got.isEmpty()) return Optional.of(got.get(0).getData());
                    } finally {
                        sub.unsubscribe();
                    }
                } finally {
                    remove(jsm, stream, name);
                }
            } catch (IOException | JetStreamApiException | IllegalStateException e) {
                unanswered = e;
                Thread.sleep(AGAIN.toMillis());
            }
        }
        if (!watched && unanswered != null) throw new IOException("no watch of " + key + " was answered", unanswered);
        return Optional.empty();
    }

    private static byte[] bytes() {
        byte[] name = new byte[16];
        RANDOM.nextBytes(name);
        return name;
    }

    private static void remove(JetStreamManagement jsm, String stream, String name) {
        try {
            jsm.deleteConsumer(stream, name);
        } catch (IOException | JetStreamApiException e) {
            // The broker removes a reader nobody reads after LINGER.
        }
    }
}
