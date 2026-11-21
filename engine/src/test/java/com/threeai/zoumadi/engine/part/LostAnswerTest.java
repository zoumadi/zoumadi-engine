// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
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
import io.nats.client.impl.NatsMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write whose answer is lost (the fence model's {@code ReadAfterLoss} and
 * {@code GiveUpLostTakeover}), on a real NATS server, the part processor's connection losing the answer the test
 * chooses. A decision's lost answer makes the processor read the head: the head the write would have made means it was
 * stored, and the part goes on; the head it was conditional on means it was not, and it is written again; any other
 * means another processor took the part, and this one writes nothing more. A processor whose takeover's answer is lost
 * gives the part up.
 */
class LostAnswerTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String HEAD = "rec.1.head";

    private static GenericContainer<?> nats;

    private Connection real;
    private PartProcessor processor;
    private final CountDownLatch gaveUp = new CountDownLatch(1);
    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();
    private final java.util.List<Connection> opened = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeAll
    static void up() {
        nats = new GenericContainer<>(DockerImageName.parse("nats:2.15.3-alpine")).withCommand("-js")
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
        nats.start();
    }

    @AfterAll
    static void down() {
        nats.stop();
    }

    @BeforeEach
    void streams() throws Exception {
        if (real != null) real.close();
        real = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222))
                .build());
        JetStreamManagement jsm = real.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        // As the start makes them (Start.commandsStream, recordsStream, jobsStream), on one server.
        jsm.addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.*.*", "cmd.1.*.*.>")
                .storageType(StorageType.Memory).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>").storageType(StorageType.Memory)
                .allowAtomicPublish(true).discardPolicy(DiscardPolicy.New).build());
        jsm.addStream(StreamConfiguration.builder().name("JOBS").subjects("job.>").storageType(StorageType.Memory)
                .discardPolicy(DiscardPolicy.New).build());
    }

    @AfterEach
    void stop() throws Exception {
        if (processor != null) processor.stop();
        for (Connection c : opened) c.close();
        real.close();
    }

    @Test
    void aDecisionStoredWhoseAnswerIsLostIsKnownStoredFromTheHeadAndThePartGoesOn() throws Exception {
        Losing losing = new Losing(Loss.STORED);
        start(losing);
        send(1);
        await(() -> stored("rec.1.out.caller-1.1"), "the decision of command 1");
        send(2);
        await(() -> stored("rec.1.out.caller-1.2"), "the part goes on");
        assertEquals(1, losing.lost.get(), "one answer lost");
        assertEquals(1, count("rec.1.out.caller-1.1"), "the decision stored once, not written again");
        assertEquals(2, head().decided());
    }

    @Test
    void aDecisionNotStoredWhoseAnswerIsLostIsWrittenAgainAndThePartGoesOn() throws Exception {
        Losing losing = new Losing(Loss.NOT_STORED);
        start(losing);
        send(1);
        await(() -> stored("rec.1.out.caller-1.1"), "the decision of command 1, written again");
        send(2);
        await(() -> stored("rec.1.out.caller-1.2"), "the part goes on");
        assertEquals(1, losing.lost.get());
        assertEquals(1, count("rec.1.out.caller-1.1"));
        assertEquals(2, head().decided());
    }

    @Test
    void aDecisionWhoseAnswerIsLostWhileAnotherProcessorTookThePartGivesItUpAndWritesNothingMore() throws Exception {
        Losing losing = new Losing(Loss.TAKEN);
        start(losing);
        send(1);
        assertTrue(gaveUp.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the part is given up");
        processor = null;
        send(2);
        Thread.sleep(2000);
        assertEquals(0, count("rec.1.out.caller-1.1"), "its decision not stored");
        assertEquals(0, count("rec.1.out.caller-1.2"), "nothing more written");
        assertEquals("n2", Head.parse(real.jetStreamManagement().getLastMessage("PART_1", HEAD).getData()).holder());
        assertTrue(logged.toString(StandardCharsets.UTF_8).contains("Part given up"), logged.toString());
    }

    @Test
    void aTakeoverWhoseAnswerIsLostGivesThePartUpWhetherOrNotItWasStored() throws Exception {
        for (Loss loss : new Loss[] {Loss.TAKEOVER_STORED, Loss.TAKEOVER_NOT_STORED}) {
            if (loss != Loss.TAKEOVER_STORED) streams();
            CountDownLatch given = new CountDownLatch(1);
            send(1);
            PartProcessor taking = new PartProcessor(1, "n1", new Losing(loss).connection(), new Signals(log()), LIMITS,
                    new Versions(), p -> given.countDown());
            taking.start();
            assertTrue(given.await(WAIT.toSeconds(), TimeUnit.SECONDS), loss + ": the part is given up");
            Thread.sleep(1000);
            assertEquals(0, count("rec.1.out.caller-1.1"), loss + ": no command decided");
            if (loss == Loss.TAKEOVER_STORED) {
                assertEquals("n1", head().holder(), "the head it wrote is there, and it writes nothing after it");
                assertEquals(1, count(HEAD));
            } else {
                assertEquals(0, count(HEAD));
            }
        }
    }

    // ---- the processor and its connection ----------------------------------------------------------------------------

    private enum Loss {
        /** The first decision's batch is stored, and its answer lost. */
        STORED,
        /** The first decision's batch never reaches the broker, and its answer is lost. */
        NOT_STORED,
        /** The first decision's batch never reaches the broker; meanwhile another processor writes the head. */
        TAKEN,
        /** The takeover's head is stored, and its answer lost. */
        TAKEOVER_STORED,
        /** The takeover's head never reaches the broker, and its answer is lost. */
        TAKEOVER_NOT_STORED
    }

    /** A connection to the server that loses one answer as {@link Loss} says, and passes everything else on. */
    private final class Losing {

        private final Loss loss;
        private final AtomicInteger lost = new AtomicInteger();
        private final AtomicReference<String> droppedBatch = new AtomicReference<>();
        private final Connection to;

        Losing(Loss loss) throws Exception {
            this.loss = loss;
            this.to = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":"
                    + nats.getMappedPort(4222)).build());
            opened.add(to);
        }

        Connection connection() {
            return proxy(Connection.class, to, (method, args) -> {
                switch (method.getName()) {
                    case "jetStream" -> {
                        if (args == null || args.length == 0) return jetStream(to.jetStream());
                    }
                    case "publish" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Message m && dropped(m)) return null;
                    }
                    case "request" -> {
                        if (args != null && args.length == 2 && args[0] instanceof Message m && m.getHeaders() != null
                                && m.getHeaders().getFirst("Nats-Batch-Commit") != null && lost.get() == 0
                                && (loss == Loss.STORED || loss == Loss.NOT_STORED || loss == Loss.TAKEN)) {
                            lost.incrementAndGet();
                            if (loss == Loss.STORED) to.request(m, Duration.ofSeconds(10));
                            if (loss == Loss.TAKEN) anotherTakesThePart();
                            return null;
                        }
                    }
                    default -> {
                    }
                }
                return PASS;
            });
        }

        /** Whether {@code m} belongs to the first decision's batch, which this connection drops. */
        private boolean dropped(Message m) {
            if (loss != Loss.NOT_STORED && loss != Loss.TAKEN) return false;
            Headers headers = m.getHeaders();
            String batch = headers == null ? null : headers.getFirst("Nats-Batch-Id");
            if (batch == null) return false;
            if (lost.get() == 0) droppedBatch.compareAndSet(null, batch);
            return batch.equals(droppedBatch.get());
        }

        private JetStream jetStream(JetStream js) {
            return proxy(JetStream.class, js, (method, args) -> {
                if (method.getName().equals("publish") && args != null && args.length == 1
                        && args[0] instanceof Message m && m.getSubject().equals(HEAD) && lost.get() == 0
                        && (loss == Loss.TAKEOVER_STORED || loss == Loss.TAKEOVER_NOT_STORED)) {
                    lost.incrementAndGet();
                    if (loss == Loss.TAKEOVER_STORED) js.publish(m);
                    throw new IOException("the answer was lost");
                }
                return PASS;
            });
        }
    }

    /** Another processor's takeover: the head written naming n2, conditional on the head now there. */
    private void anotherTakesThePart() throws Exception {
        long at = real.jetStreamManagement().getLastMessage("PART_1", HEAD).getSeq();
        real.jetStream().publish(NatsMessage.builder().subject(HEAD).data(new Head("n2", null, 0).json())
                .headers(new Headers().put("Nats-Expected-Last-Subject-Sequence", Long.toString(at))).build());
    }

    private static final Object PASS = new Object();

    private interface Handler {
        Object handle(Method method, Object[] args) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, Handler handler) {
        InvocationHandler invocation = (p, method, args) -> {
            Object handled = handler.handle(method, args);
            if (handled != PASS) return handled;
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, invocation);
    }

    private void start(Losing losing) throws Exception {
        processor = new PartProcessor(1, "n1", losing.connection(), new Signals(log()), LIMITS, new Versions(),
                p -> gaveUp.countDown());
        processor.start();
        await(() -> head() != null && "n1".equals(head().holder()), "the part taken");
    }

    private PrintStream log() {
        return new PrintStream(logged, true, StandardCharsets.UTF_8);
    }

    // ---- commands and records ----------------------------------------------------------------------------------------

    /** A start of a workflow never loaded: its decision writes its refusal and the head. */
    private void send(int k) throws Exception {
        real.jetStream().publish("cmd.1.start.caller-1.orders", ("{\"requestId\":\"r-" + k + "\"}")
                .getBytes(StandardCharsets.UTF_8));
    }

    private Head head() {
        try {
            return Head.parse(real.jetStreamManagement().getLastMessage("PART_1", HEAD).getData());
        } catch (JetStreamApiException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean stored(String subject) {
        try {
            return count(subject) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** How many records the part holds under {@code subject}. */
    private long count(String subject) throws Exception {
        var state = real.jetStreamManagement().getStreamInfo("PART_1", StreamInfoOptions.filterSubjects(subject))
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
