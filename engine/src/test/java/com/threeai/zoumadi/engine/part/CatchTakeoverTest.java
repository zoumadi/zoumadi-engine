// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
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
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.threeai.zoumadi.engine.part.Faults.PASS;
import static com.threeai.zoumadi.engine.part.Faults.proxy;
import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A catch on a call step and its go on, on a real NATS server, when the answer of the catch's batch is lost and when
 * another engine takes the part between the two. The catch is one batch, stored whole or not at all, and its go on is
 * in the part's commands before it: whichever engine goes on finds the catching instance at its error event and moves
 * it along the event's path once.
 */
class CatchTakeoverTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String ROOT = "rec.1.inst.1-900-1.orders";
    private static final String CALLED = "rec.1.inst.1-900-2.billing";
    private static final String JOB = "rec.1.job.1-900-2.1-900-2-900.charge";

    private static GenericContainer<?> nats;

    private Connection real;
    private final List<PartProcessor> processors = new CopyOnWriteArrayList<>();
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

    @Test
    void aCatchWhoseAnswerIsLostIsFoundStoredWholeOrWrittenAgainAndItsGoOnMovesTheInstanceOnOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records();
            Losing losing = new Losing(stored, null);
            start("n1", losing.connection(), new CountDownLatch(1));
            error();
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the catching instance moved on by its go on");
            assertEquals(1, losing.lost.get(), stored + ": one answer lost");
            assertTheCatchOnceAndTheInstanceMovedOnOnce(stored + "");
            assertEquals("n1", head().holder());
            stop();
            processors.clear();
        }
    }

    @Test
    void aPartTakenOverBetweenACatchAndItsGoOnMovesTheInstanceOnAlongTheEventsPathOnce() throws Exception {
        for (boolean stored : List.of(true, false)) {
            records();
            // The first engine writes the go on, then its catch's batch, stored or not; it learns nothing of it, and
            // the second engine has taken the part by then.
            CountDownLatch gaveUp = new CountDownLatch(1);
            Losing losing = new Losing(stored, () -> {
                start("n2", connect(), new CountDownLatch(1));
                await(() -> "n2".equals(head().holder()), "the part taken by the second engine");
            });
            start("n1", losing.connection(), gaveUp);
            error();
            await(() -> at(ROOT).equals("Recover ACTIVE"), stored + ": the catching instance moved on by its go on");
            assertTrue(gaveUp.await(WAIT.toSeconds(), TimeUnit.SECONDS), stored + ": the first engine gives the part up");
            assertTheCatchOnceAndTheInstanceMovedOnOnce(stored + "");
            assertEquals("n2", head().holder());
            stop();
            processors.clear();
        }
    }

    /** The catch's records, each written once, one go on in the commands, and the instance moved on once, with one job. */
    private void assertTheCatchOnceAndTheInstanceMovedOnOnce(String which) throws Exception {
        assertEquals("Charge TERMINATED", at(CALLED), which);
        assertEquals("ERROR_CAUGHT", last(JOB).get("state").asText(), which);
        assertEquals("{\"code\":{\"type\":\"String\",\"value\":\"E\"}}", last(ROOT).get("data").toString(), which);
        assertEquals(1, count("PART_1", "rec.1.out.worker-1.1"), which + ": the catch's outcome stored once");
        assertEquals(2, count("PART_1", CALLED), which + ": the instance below, as it was and Terminated");
        assertEquals(3, count("PART_1", ROOT), which + ": the catching instance, as it was, at its event and moved on");
        assertEquals(1, count("COMMANDS_1", "cmd.1.go-on.*"), which + ": one go on in the part's commands");
        assertEquals(1, count("PART_1", "rec.1.job.1-900-1.>"), which + ": one job of the step the event's path leads to");
        Thread.sleep(500);
        assertEquals(3, count("PART_1", ROOT), which + ": and no more after it");
    }

    // ---- the processors and their connections ------------------------------------------------------------------------

    /**
     * A connection that loses the answer of the first batch it commits: the batch is stored when {@code stored}, and
     * never reaches the broker otherwise. {@code then} runs before the engine learns the answer is lost.
     */
    private final class Losing {

        private final boolean stored;
        private final Then then;
        private final AtomicInteger lost = new AtomicInteger();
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

    private interface Then {
        void run() throws Exception;
    }

    private Connection connect() throws Exception {
        Connection c = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":"
                + nats.getMappedPort(4222)).build());
        opened.add(c);
        return c;
    }

    private void start(String engine, Connection connection, CountDownLatch gaveUp) throws Exception {
        PartProcessor processor = new PartProcessor(1, engine, connection, new Signals(new PrintStream(logged, true,
                StandardCharsets.UTF_8)), LIMITS, new Versions(), p -> gaveUp.countDown());
        processors.add(processor);
        processor.start();
    }

    // ---- commands and records ----------------------------------------------------------------------------------------

    /**
     * The streams, as the start makes them, and the part's records before the error: an instance of orders at its call
     * Pay, whose error event catches every code and leads to the task Recover, and the instance of billing it called
     * at its task Charge, with its job Waiting.
     */
    private void records() throws Exception {
        real = connect();
        JetStreamManagement jsm = real.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        jsm.addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.*.*", "cmd.1.*.*.>")
                .storageType(StorageType.Memory).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>").storageType(StorageType.Memory)
                .allowAtomicPublish(true).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("JOBS").subjects("job.>").storageType(StorageType.Memory)
                .discardPolicy(DiscardPolicy.New).build());
        Duration wait = Duration.ofSeconds(10);
        Step pay = Step.call("Pay", "billing", Step.Binding.LATEST, null)
                .catching(List.of(new Step.Catch("Any", null, "Recover", "code", null))).to("End");
        put(Version.subject("orders", 1), Version.record(new Workflow("orders", Loaded.line(pay,
                Step.task("Recover", "recover", 3, wait), Step.end("End"))), 1, 1, "<file/>"));
        put(Version.subject("billing", 1), Version.record(new Workflow("billing", Loaded.line(
                Step.task("Charge", "charge", 3, wait), Step.end("End"))), 1, 1, "<file/>"));
        put(ROOT, text("{\"kind\":\"instance\",\"id\":\"1-900-1\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Pay\","
                + "\"state\":\"ACTIVE\",\"revision\":900,\"data\":{},\"calledInstance\":\"1-900-2\"}"));
        put(CALLED, text("{\"kind\":\"instance\",\"id\":\"1-900-2\",\"workflow\":\"billing\",\"version\":1,"
                + "\"step\":\"Charge\",\"state\":\"ACTIVE\",\"revision\":900,\"data\":{},\"callingInstance\":\"1-900-1\"}"));
        put(JOB, text("{\"kind\":\"job\",\"id\":\"1-900-2-900\",\"instance\":\"1-900-2\",\"workflow\":\"billing\","
                + "\"version\":1,\"step\":\"Charge\",\"type\":\"charge\",\"try\":1,\"triesLeft\":3,\"state\":\"WAITING\","
                + "\"revision\":900,\"data\":{}}"));
    }

    /** The worker's business error of the job, the part's first command. */
    private void error() throws Exception {
        real.jetStream().publish("cmd.1.error.worker-1.charge", text("{\"instance\":\"1-900-2\",\"step\":\"Charge\","
                + "\"job\":\"1-900-2-900\",\"try\":1,\"errorCode\":\"E\"}"));
    }

    private void put(String subject, byte[] record) throws Exception {
        real.jetStream().publish(subject, record);
    }

    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode last(String subject) {
        try {
            return JSON.readTree(real.jetStreamManagement().getLastMessage("PART_1", subject).getData());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where the instance under {@code subject} stands, and its state. */
    private String at(String subject) {
        JsonNode instance = last(subject);
        return instance.get("step").asText() + " " + instance.get("state").asText();
    }

    private Head head() {
        try {
            return Head.parse(real.jetStreamManagement().getLastMessage("PART_1", "rec.1.head").getData());
        } catch (Exception e) {
            return new Head(null, null, 0);
        }
    }

    /** How many messages {@code stream} holds under {@code subjects}. */
    private long count(String stream, String subjects) throws Exception {
        var state = real.jetStreamManagement().getStreamInfo(stream, StreamInfoOptions.filterSubjects(subjects))
                .getStreamState();
        long n = 0;
        if (state.getSubjects() != null) for (Subject s : state.getSubjects()) n += s.getCount();
        return n;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + WAIT + ": " + what);
            Thread.sleep(100);
        }
    }
}
