// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.JetStreamManagement;
import io.nats.client.Message;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfoOptions;
import io.nats.client.api.Subject;
import io.nats.client.impl.Headers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.threeai.zoumadi.engine.part.Faults.PASS;
import static com.threeai.zoumadi.engine.part.Faults.proxy;
import static com.threeai.zoumadi.engine.part.Forms.JSON;

/**
 * A part on a real NATS server whose engine loses the answer of its first batch, or is followed by another engine: the
 * server, the streams as the start makes them, the engines, and what the part's stream holds.
 */
abstract class TakenOver {

    static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    static final Duration WAIT = Duration.ofSeconds(30);

    private static GenericContainer<?> nats;

    Connection real;
    final List<PartProcessor> processors = new CopyOnWriteArrayList<>();
    private final List<Connection> opened = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();

    @BeforeAll
    static void up() {
        nats = new GenericContainer<>(DockerImageName.parse("nats:2.15.4-alpine")).withCommand("-js")
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
        nats.start();
    }

    @AfterAll
    static void down() {
        nats.stop();
    }

    @AfterEach
    void stop() throws Exception {
        for (PartProcessor processor : processors) processor.stop();
        for (Connection c : opened) c.close();
    }

    // ---- the processors and their connections ------------------------------------------------------------------------

    /**
     * A connection that loses the answer of the first batch it commits: the batch is stored when {@code stored}, and
     * never reaches the broker otherwise. {@code then} runs before the engine learns the answer is lost.
     */
    final class Losing {

        private final boolean stored;
        private final Then then;
        final AtomicInteger lost = new AtomicInteger();
        private final AtomicReference<String> dropped = new AtomicReference<>();
        private final Connection to;

        Losing(boolean stored, Then then) throws Exception {
            this.stored = stored;
            this.then = then;
            this.to = connect();
        }

        Connection connection() {
            return proxy(Connection.class, to, (method, args) -> {
                if (method.getName().equals("publish") && args != null && args.length == 1 && args[0] instanceof Message m
                        && !stored && firstBatch(m)) {
                    return null;
                }
                if (method.getName().equals("request") && args != null && args.length == 2 && args[0] instanceof Message m
                        && m.getHeaders() != null && m.getHeaders().getFirst("Nats-Batch-Commit") != null
                        && lost.get() == 0) {
                    lost.incrementAndGet();
                    if (stored) to.request(m, Duration.ofSeconds(10));
                    if (then != null) then.run();
                    return null;
                }
                return PASS;
            });
        }

        /** Whether {@code m} belongs to the first batch, which this connection drops. */
        private boolean firstBatch(Message m) {
            Headers headers = m.getHeaders();
            String batch = headers == null ? null : headers.getFirst("Nats-Batch-Id");
            if (batch == null) return false;
            if (lost.get() == 0) dropped.compareAndSet(null, batch);
            return batch.equals(dropped.get());
        }
    }

    interface Then {
        void run() throws Exception;
    }

    Connection connect() throws Exception {
        Connection c = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":"
                + nats.getMappedPort(4222)).build());
        opened.add(c);
        return c;
    }

    void start(String engine, Connection connection, CountDownLatch gaveUp) throws Exception {
        PartProcessor processor = new PartProcessor(1, engine, connection, new Signals(new PrintStream(logged, true,
                StandardCharsets.UTF_8)), LIMITS, new Versions(), p -> gaveUp.countDown());
        processors.add(processor);
        processor.start();
    }

    /** The streams, as the start makes them, with nothing in them. */
    void streams() throws Exception {
        real = connect();
        JetStreamManagement jsm = real.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        jsm.addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.*.*", "cmd.1.*.*.>")
                .storageType(StorageType.Memory).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>").storageType(StorageType.Memory)
                .allowAtomicPublish(true).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("JOBS").subjects("job.>").storageType(StorageType.Memory)
                .discardPolicy(DiscardPolicy.New).build());
    }

    void put(String subject, byte[] record) throws Exception {
        real.jetStream().publish(subject, record);
    }

    static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    JsonNode last(String subject) {
        try {
            return JSON.readTree(real.jetStreamManagement().getLastMessage("PART_1", subject).getData());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where the instance under {@code subject} stands, and its state. */
    String at(String subject) {
        JsonNode instance = last(subject);
        return instance.get("step").asText() + " " + instance.get("state").asText();
    }

    Head head() {
        try {
            return Head.parse(real.jetStreamManagement().getLastMessage("PART_1", "rec.1.head").getData());
        } catch (Exception e) {
            return new Head(null, null, 0);
        }
    }

    /** How many messages {@code stream} holds under {@code subjects}. */
    long count(String stream, String subjects) throws Exception {
        var state = real.jetStreamManagement().getStreamInfo(stream, StreamInfoOptions.filterSubjects(subjects))
                .getStreamState();
        long n = 0;
        if (state.getSubjects() != null) for (Subject s : state.getSubjects()) n += s.getCount();
        return n;
    }

    static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + WAIT + ": " + what);
            Thread.sleep(100);
        }
    }
}
