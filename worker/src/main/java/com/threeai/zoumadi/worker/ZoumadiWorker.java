// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

import com.threeai.zoumadi.client.NotAccepted;
import com.threeai.zoumadi.client.NotKnown;
import com.threeai.zoumadi.client.Outcome;
import com.threeai.zoumadi.client.ZoumadiClient;
import com.threeai.zoumadi.client.internal.BrokerCodes;
import com.threeai.zoumadi.client.internal.Records;
import com.threeai.zoumadi.client.internal.Send;
import com.threeai.zoumadi.client.internal.Watch;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

/**
 * The worker library: a worker program serves job types, and for each job of its types the library
 * sends a take, learns its outcome, acknowledges the delivery and, when the take is carried out, calls the type's
 * handler, which reports through the job. It talks only to the broker, under the identity the deployment's identity
 * service gave it, and writes only commands; it gives no metrics or spans of its own.
 *
 * <p>The workers of a type read its channels through one shared durable consumer, which the library creates when it
 * does not exist, with the type's work bound as the wait before a delivery is given again, and uses as it is when it
 * exists: it never changes it. A delivery whose take's outcome is not known within the work bound is
 * not acknowledged, and the broker gives it again. Logs name types and codes, never a job's
 * identity or data.
 */
public final class ZoumadiWorker implements AutoCloseable {

    /** The work bound when the deployment sets none for a type. */
    public static final Duration WORK_BOUND = Duration.ofMinutes(5);

    private static final System.Logger LOG = System.getLogger(ZoumadiWorker.class.getName());
    private static final String JOBS = "JOBS";
    /** How long one pull waits for a job before it asks again. */
    private static final Duration ROUND = Duration.ofSeconds(5);
    /** How long a reader, or a consumer's creation the broker could not answer yet, waits before it asks again. */
    private static final Duration AGAIN = Duration.ofMillis(500);

    private final Connection connection;
    private final Send send;
    private final String sender;
    private final List<Thread> slots = new CopyOnWriteArrayList<>();
    private volatile boolean closing;

    private ZoumadiWorker(Connection connection, Send send, String sender) {
        this.connection = connection;
        this.send = send;
        this.sender = sender;
    }

    /** Connects as {@code sender}, the identity the broker accepts this worker under. */
    public static ZoumadiWorker connect(Options.Builder options, String sender) throws Exception {
        Records.token("sender", sender);
        Send send = Send.listening(options);
        return new ZoumadiWorker(Nats.connect(send.on(options).inboxPrefix(ZoumadiClient.inboxPrefix(sender)).build()),
                send, sender);
    }

    /** Serves {@code type} with the product's work bound, one job at a time. */
    public ZoumadiWorker serve(String type, JobHandler handler) throws Exception {
        return serve(type, WORK_BOUND, 1, handler);
    }

    /**
     * Serves {@code type}: takes its jobs, at most {@code atOnce} at a time, and gives each one taken to
     * {@code handler}. A job is taken only when one of the {@code atOnce} is free, so no job taken waits here while its
     * work bound runs. While the broker cannot answer yet for the type's shared consumer, this waits and asks again.
     * A creation the worker's grant does not allow is not answered either and is asked again the same way: this then
     * does not return until the worker is closed, and the connection's error listener is told of the violation each
     * time; the broker client's default listener logs it.
     *
     * @param workBound the type's work bound, as the deployment gives it to the engines
     */
    public ZoumadiWorker serve(String type, Duration workBound, int atOnce, JobHandler handler) throws Exception {
        typeName(type);
        if (workBound == null || workBound.isZero() || workBound.isNegative()) {
            throw new IllegalArgumentException("a work bound is above zero");
        }
        if (atOnce < 1) throw new IllegalArgumentException("a type is served at least one job at a time");
        if (handler == null) throw new IllegalArgumentException("a type is served by a handler");
        if (closing) throw new IllegalStateException("the worker is closed");
        shared(type, workBound);
        for (int k = 0; k < atOnce; k++) {
            slots.add(Thread.ofVirtual().name("zoumadi-worker-" + k).start(() -> run(type, workBound, handler)));
        }
        return this;
    }

    /**
     * Creates {@code type}'s shared consumer, and asks again while the broker cannot answer yet, as one that has just
     * lost a server may not: the request not answered, or refused as {@link BrokerCodes#notYet}. Any other refusal is
     * the program's, but that the consumer exists with other settings, which is used as it is.
     */
    private void shared(String type, Duration workBound) throws IOException, JetStreamApiException, InterruptedException {
        while (true) {
            Exception notYet;
            try {
                connection.jetStreamManagement().createConsumer(JOBS, consumer(type, workBound));
                return;
            } catch (JetStreamApiException e) {
                if (e.getApiErrorCode() == BrokerCodes.CONSUMER_ALREADY_EXISTS) return;
                if (closing || !BrokerCodes.notYet(e.getApiErrorCode())) throw e;
                notYet = e;
            } catch (IOException e) {
                if (closing) throw e;
                notYet = e;
            }
            LOG.log(WARNING, "The broker could not answer yet for the shared consumer of type {0}: {1}", type,
                    notYet.toString());
            Thread.sleep(AGAIN.toMillis());
        }
    }

    /** The name of {@code type}'s shared consumer: {@code jobs-} and 24 hexadecimal digits of its digest. */
    static String consumerName(String type) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(type.getBytes(StandardCharsets.UTF_8));
            return "jobs-" + HexFormat.of().formatHex(digest).substring(0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code type}'s shared consumer. */
    static ConsumerConfiguration consumer(String type, Duration workBound) {
        return ConsumerConfiguration.builder().durable(consumerName(type)).filterSubject("job.*." + type + ".*")
                .ackPolicy(AckPolicy.Explicit).ackWait(workBound).deliverPolicy(DeliverPolicy.All).build();
    }

    private void run(String type, Duration workBound, JobHandler handler) {
        JetStreamSubscription jobs = null;
        while (!closing) {
            try {
                if (jobs == null) {
                    jobs = connection.jetStream().subscribe(null, PullSubscribeOptions.fastBind(JOBS, consumerName(type)));
                }
                for (Message m : jobs.fetch(1, ROUND)) handle(type, m, workBound, handler);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                LOG.log(WARNING, "Reading the jobs of type {0} failed: {1}", type, e.toString());
                jobs = null;
                try {
                    Thread.sleep(AGAIN.toMillis());
                } catch (InterruptedException i) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (jobs != null) {
            try {
                jobs.unsubscribe();
            } catch (IllegalStateException e) {
                // The connection closed first.
            }
        }
    }

    private void handle(String type, Message m, Duration workBound, JobHandler handler) throws InterruptedException {
        Job job;
        try {
            job = Job.read(m.getData(), m.getHeaders(), sender, this::report);
        } catch (IllegalArgumentException e) {
            LOG.log(WARNING, "A message on the channel of type {0} is not a job, and is acknowledged: {1}", type,
                    e.getMessage());
            m.ack();
            return;
        }
        Optional<byte[]> outcome;
        long position;
        try {
            position = send.publish(connection, NatsMessage.builder().subject(job.subject("take")).data(job.take())
                    .build()).getSeqno();
            outcome = Watch.last(connection, job.part(), Records.outcomeKey(job.part(), sender, position), workBound);
        } catch (NotAccepted e) {
            LOG.log(WARNING, "A take of type {0} was not accepted, {1}; the job is given again after its work bound",
                    type, e.code());
            return;
        } catch (NotKnown | IOException e) {
            LOG.log(WARNING, "A take of type {0} has no known outcome; the job is given again after its work bound: {1}",
                    type, e.toString());
            return;
        }
        if (outcome.isEmpty()) {
            LOG.log(INFO, "A take of type {0} was not decided within its work bound; the job is given again", type);
            return;
        }
        m.ack();
        if (!Records.outcome(position, outcome.get()).carriedOut()) return;
        try {
            handler.handle(job);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            if (job.reported()) {
                // The error's class alone: its message is the program's, and may name the job or carry its data.
                LOG.log(WARNING, "The handler of type {0} failed after it reported: {1}", type, e.getClass().getName());
                return;
            }
            try {
                job.failure(e.getMessage() == null ? e.getClass().getName() : e.getMessage());
            } catch (NotAccepted f) {
                LOG.log(WARNING, "A failure of type {0} was not accepted, {1}; the job is Waiting again after its work "
                        + "bound", type, f.code());
            } catch (NotKnown f) {
                LOG.log(WARNING, "A failure of type {0} has no known outcome: {1}", type, f.toString());
            }
        }
    }

    /** Sends a worker's command and waits for its outcome, by watching its key, until it comes. */
    private Outcome report(int part, String subject, byte[] body, Headers headers)
            throws NotAccepted, NotKnown, InterruptedException {
        PublishAck ack = send.publish(connection, NatsMessage.builder().subject(subject).headers(headers).data(body)
                .build());
        String key = Records.outcomeKey(part, sender, ack.getSeqno());
        while (connection.getStatus() != Connection.Status.CLOSED) {
            try {
                Optional<byte[]> outcome = Watch.last(connection, part, key, Duration.ofMinutes(1));
                if (outcome.isPresent()) return Records.outcome(ack.getSeqno(), outcome.get());
            } catch (IOException e) {
                // No watch was answered: the broker cannot be reached yet, and the watch is made again.
            }
        }
        throw new IllegalStateException("the worker's connection closed before the outcome came");
    }

    /** Refuses a job type outside its form (the spec's JobType). */
    static void typeName(String type) {
        if (type == null || type.isEmpty() || type.length() > 256 || type.startsWith("_")) {
            throw new IllegalArgumentException("a job type is 1 to 256 characters and does not begin with '_'");
        }
        for (String segment : type.split("\\.", -1)) {
            if (segment.isEmpty()) throw new IllegalArgumentException("a job type's segments are joined by single dots");
            Records.token("a job type's segment", segment);
            for (int k = 0; k < segment.length(); k++) {
                if (Character.isSurrogate(segment.charAt(k))) {
                    throw new IllegalArgumentException("a job type holds no character outside the Basic Multilingual Plane");
                }
            }
        }
    }

    /**
     * Stops taking jobs, waits for the jobs in hand to be handled and their reports' outcomes to come, and closes the
     * connection. A program that ends without closing leaves its jobs to their work bounds.
     */
    @Override
    public void close() throws InterruptedException {
        closing = true;
        for (Thread slot : slots) slot.join();
        connection.close();
    }
}
