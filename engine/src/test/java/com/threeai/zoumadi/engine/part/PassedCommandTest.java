// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.ConsumerContext;
import io.nats.client.IterableConsumer;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.threeai.zoumadi.engine.part.Faults.PASS;
import static com.threeai.zoumadi.engine.part.Faults.proxy;
import static com.threeai.zoumadi.engine.part.Faults.refusal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reader of the commands on its one subscription, on a real NATS server. The reader
 * asks for no acknowledgement, so a command lost on its way is not given again: when the subscription drops one and
 * gives the next, the processor finds it among the commands, says so, makes a new reader from the head, and decides it
 * in its order. A command an outside service removed before its decision is not there to find: the processor decides
 * the next, and makes no new reader for it. The end of one of the subscription's asks gives nothing for a moment while
 * commands are there; it is not five seconds of waiting, and makes no new reader either. A read of the commands the
 * broker refuses is logged once until the reader brings a command to decide or the check after the head finds none,
 * and the reader is made again, after a pause when it was the reader's own.
 */
class PassedCommandTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String HEAD = "rec.1.head";
    private static final String PASSED_BY = "A command the reader passed by";
    private static final String READ_REFUSED = "A read the broker refused";
    /** NATS' codes of a consumer not found and of a bad request: refusals the processor does not wait out. */
    private static final int CONSUMER_NOT_FOUND = 10014;
    private static final int BAD_REQUEST = 10003;

    private static GenericContainer<?> nats;

    private Connection real;
    private PartProcessor processor;
    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();
    private final List<Connection> opened = new CopyOnWriteArrayList<>();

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
        real = connect();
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
    void aCommandTheReaderPassedByIsDecidedInItsOrderOnceANewReaderIsMade() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        AtomicInteger dropped = new AtomicInteger();
        // The subscription drops command 2 the first time it brings it, and gives the next.
        start(reading((commands, wait) -> {
            Message m = commands.nextMessage(wait);
            if (m != null && m.metaData().streamSequence() == 2 && dropped.compareAndSet(0, 1)) {
                m = commands.nextMessage(wait);
            }
            return m;
        }));
        await(() -> stored(outcome(3)), "the decision of command 3");
        assertEquals(1, dropped.get(), "command 2 lost on its way once");
        await(() -> stored(outcome(2)), "the decision of command 2");
        for (int k = 1; k <= 3; k++) assertEquals(1, count(outcome(k)), "command " + k + " decided once");
        assertTrue(at(outcome(1)) < at(outcome(2)) && at(outcome(2)) < at(outcome(3)), "decided in order");
        assertEquals(3, head().decided());
        String log = logged.toString(StandardCharsets.UTF_8);
        String line = log.lines().filter(l -> l.contains(PASSED_BY)).findFirst().orElse("");
        assertTrue(line.contains("\"level\":\"WARN\"") && line.contains("\"part\":1") && line.contains("\"position\":2")
                && line.contains("\"brought\":3"), log);
        assertEquals(2, log.lines().filter(l -> l.contains("Reading commands")).count(), "a new reader made once");
    }

    @Test
    void aCommandAnOutsideServiceRemovedBeforeItsDecisionIsPassedAndTheNextDecided() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        real.jetStreamManagement().deleteMessage("COMMANDS_1", 2);
        start(connect());
        await(() -> stored(outcome(3)), "the decision of command 3");
        Thread.sleep(1000);
        assertEquals(0, count(outcome(2)), "a removed command has no decision");
        assertEquals(3, head().decided());
        String log = logged.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains(PASSED_BY), log);
        assertEquals(1, log.lines().filter(l -> l.contains("Reading commands")).count(), "no new reader for it");
    }

    @Test
    void theEndOfAnAskWhileCommandsAreThereMakesNoNewReader() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        AtomicInteger brought = new AtomicInteger();
        AtomicInteger ended = new AtomicInteger();
        // Once command 1 is brought, the subscription gives nothing once, as when one of its asks ends.
        start(reading((commands, wait) -> {
            if (brought.get() == 1 && ended.compareAndSet(0, 1)) return null;
            Message m = commands.nextMessage(wait);
            if (m != null) brought.incrementAndGet();
            return m;
        }));
        await(() -> stored(outcome(3)), "the decision of command 3");
        assertEquals(1, ended.get(), "an ask ended once, with commands 2 and 3 there");
        for (int k = 1; k <= 3; k++) assertEquals(1, count(outcome(k)), "command " + k + " decided once");
        assertTrue(at(outcome(1)) < at(outcome(2)) && at(outcome(2)) < at(outcome(3)), "decided in order");
        String log = logged.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains(PASSED_BY), log);
        assertEquals(1, log.lines().filter(l -> l.contains("Reading commands")).count(), "no new reader for it");
    }

    @Test
    void aReaderTheBrokerRefusesAgainAndAgainIsLoggedOnceAndMadeAgainAfterAPause() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        List<Long> made = new CopyOnWriteArrayList<>();
        // The broker refuses the subscription of the first three readers, as of a reader removed before it is read.
        start(subscribing(() -> {
            made.add(System.nanoTime());
            if (made.size() <= 3) throw refusal(CONSUMER_NOT_FOUND);
        }));
        await(() -> stored(outcome(3)), "the decision of command 3");
        for (int k = 1; k <= 3; k++) assertEquals(1, count(outcome(k)), "command " + k + " decided once");
        String log = logged.toString(StandardCharsets.UTF_8);
        List<String> refused = log.lines().filter(l -> l.contains(READ_REFUSED)).toList();
        assertEquals(1, refused.size(), "logged once:\n" + log);
        assertTrue(refused.get(0).contains("\"code\":\"SYS_BROKER_READ_REFUSAL_" + CONSUMER_NOT_FOUND + "\"")
                && refused.get(0).contains("\"part\":1"), log);
        assertEquals(4, made.size(), "a reader made again after each refusal");
        for (int k = 1; k < made.size(); k++) {
            assertTrue(made.get(k) - made.get(k - 1) >= PartProcessor.AGAIN.toNanos(), "a pause before reader " + (k + 1));
        }
    }

    @Test
    void aRefusalAfterTheReaderHasReadIsLoggedAgain() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        AtomicInteger made = new AtomicInteger();
        AtomicInteger dropped = new AtomicInteger();
        // The broker refuses the first reader's subscription. The second brings command 1 and loses command 2 on its
        // way, so the processor makes a third, which the broker refuses too; the fourth reads on.
        Connection to = connect();
        Connection refusing = proxy(Connection.class, to, (method, args) -> {
            if (!method.getName().equals("jetStream") || (args != null && args.length > 0)) return PASS;
            JetStream js = to.jetStream();
            return proxy(JetStream.class, js, (m, a) -> {
                if (!m.getName().equals("getConsumerContext") || a == null || a.length != 2 || !"COMMANDS_1".equals(a[0])) {
                    return PASS;
                }
                ConsumerContext reader = js.getConsumerContext((String) a[0], (String) a[1]);
                return proxy(ConsumerContext.class, reader, (r, ra) -> {
                    if (!r.getName().equals("iterate") || ra == null || ra.length != 1) return PASS;
                    int k = made.incrementAndGet();
                    if (k == 1 || k == 3) throw refusal(CONSUMER_NOT_FOUND);
                    return subscription((IterableConsumer) r.invoke(reader, ra), (commands, wait) -> {
                        Message c = commands.nextMessage(wait);
                        if (c != null && c.metaData().streamSequence() == 2 && dropped.compareAndSet(0, 1)) {
                            c = commands.nextMessage(wait);
                        }
                        return c;
                    });
                });
            });
        });
        start(refusing);
        await(() -> stored(outcome(3)), "the decision of command 3");
        await(() -> stored(outcome(2)), "the decision of command 2");
        for (int k = 1; k <= 3; k++) assertEquals(1, count(outcome(k)), "command " + k + " decided once");
        assertEquals(4, made.get(), "four readers");
        String log = logged.toString(StandardCharsets.UTF_8);
        List<String> refused = log.lines().filter(l -> l.contains(READ_REFUSED)).toList();
        assertEquals(2, refused.size(), "logged before the reader read, and again after:\n" + log);
    }

    @Test
    void aRefusalOfTheReadOfAPassedCommandThatLastsIsLoggedOnce() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        real.jetStreamManagement().deleteMessage("COMMANDS_1", 2);
        AtomicInteger checks = new AtomicInteger();
        // An outside service removed command 2. The broker refuses the first four reads of the commands after the head
        // that command 3, brought past the gap, makes; each reader made again brings command 3 again.
        Connection to = connect();
        start(proxy(Connection.class, to, (method, args) -> {
            if (!method.getName().equals("jetStreamManagement") || (args != null && args.length > 0)) return PASS;
            return proxy(JetStreamManagement.class, to.jetStreamManagement(), (m, a) -> {
                if (m.getName().equals("getNextMessage") && a != null && a.length == 3 && "COMMANDS_1".equals(a[0])
                        && checks.incrementAndGet() <= 4) {
                    throw refusal(BAD_REQUEST);
                }
                return PASS;
            });
        }));
        await(() -> stored(outcome(3)), "the decision of command 3");
        assertEquals(5, checks.get(), "four refused reads, then one answered");
        String log = logged.toString(StandardCharsets.UTF_8);
        List<String> refused = log.lines().filter(l -> l.contains(READ_REFUSED)).toList();
        assertEquals(1, refused.size(), "logged once, while each new reader brings the same command:\n" + log);
        assertEquals(5, log.lines().filter(l -> l.contains("Reading commands")).count(), "a reader made after each");
    }

    @Test
    void aRefusalAfterACheckThatFindsNoCommandIsLoggedAgain() throws Exception {
        AtomicInteger made = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        // No command is there. The broker refuses to make the first reader; the second brings nothing, and the check
        // its
        // quiet five seconds make finds none; the next check is refused, and a third reader is made.
        Connection to = connect();
        start(proxy(Connection.class, to, (method, args) -> {
            if (!method.getName().equals("jetStreamManagement") || (args != null && args.length > 0)) return PASS;
            return proxy(JetStreamManagement.class, to.jetStreamManagement(), (m, a) -> {
                if (a == null || a.length == 0 || !"COMMANDS_1".equals(a[0])) return PASS;
                if (m.getName().equals("addOrUpdateConsumer") && made.incrementAndGet() == 1) throw refusal(BAD_REQUEST);
                if (m.getName().equals("getNextMessage") && a.length == 3 && checks.incrementAndGet() == 2) {
                    throw refusal(BAD_REQUEST);
                }
                return PASS;
            });
        }));
        await(() -> made.get() == 3, "a third reader");
        send(1);
        await(() -> stored(outcome(1)), "the decision of command 1");
        String log = logged.toString(StandardCharsets.UTF_8);
        List<String> refused = log.lines().filter(l -> l.contains(READ_REFUSED)).toList();
        assertEquals(2, refused.size(), "the refused making logged, and the refused check after the empty one:\n" + log);
        assertEquals(2, log.lines().filter(l -> l.contains("Reading commands")).count(), "two readers made");
    }

    @Test
    void aCheckOfTheCommandsTheBrokerRefusesIsLoggedOnceAndMakesANewReader() throws Exception {
        for (int k = 1; k <= 3; k++) send(k);
        AtomicInteger checks = new AtomicInteger();
        // The first reader brings nothing, and the broker refuses the check of the commands its quiet five seconds
        // make.
        Connection to = connect();
        Connection refusing = proxy(Connection.class, to, (method, args) -> {
            if (method.getName().equals("jetStream") && (args == null || args.length == 0)) {
                return jetStream(to.jetStream(), (commands, wait) -> {
                    if (checks.get() > 0) return commands.nextMessage(wait);
                    Thread.sleep(wait.toMillis());
                    return null;
                });
            }
            if (method.getName().equals("jetStreamManagement") && (args == null || args.length == 0)) {
                JetStreamManagement jsm = to.jetStreamManagement();
                return proxy(JetStreamManagement.class, jsm, (m, a) -> {
                    if (m.getName().equals("getNextMessage") && a != null && a.length == 3
                            && "COMMANDS_1".equals(a[0]) && checks.incrementAndGet() == 1) {
                        throw refusal(BAD_REQUEST);
                    }
                    return PASS;
                });
            }
            return PASS;
        });
        start(refusing);
        await(() -> stored(outcome(3)), "the decision of command 3");
        for (int k = 1; k <= 3; k++) assertEquals(1, count(outcome(k)), "command " + k + " decided once");
        String log = logged.toString(StandardCharsets.UTF_8);
        List<String> refused = log.lines().filter(l -> l.contains(READ_REFUSED)).toList();
        assertEquals(1, refused.size(), "logged once:\n" + log);
        assertTrue(refused.get(0).contains("\"code\":\"SYS_BROKER_READ_REFUSAL_" + BAD_REQUEST + "\""), log);
        assertEquals(2, log.lines().filter(l -> l.contains("Reading commands")).count(), "a new reader made once");
    }

    // ---- the processor and its connection
    // ----------------------------------------------------------------------------

    /** What the subscription of a reader of the commands gives the processor when it waits {@code wait}. */
    private interface Next {
        Message next(IterableConsumer commands, Duration wait) throws Exception;
    }

    /** A connection to the server whose readers of the commands give, at each wait, what {@code next} gives. */
    private Connection reading(Next next) throws IOException, InterruptedException {
        Connection to = connect();
        return proxy(Connection.class, to, (method, args) -> {
            if (method.getName().equals("jetStream") && (args == null || args.length == 0)) {
                return jetStream(to.jetStream(), next);
            }
            return PASS;
        });
    }

    private static JetStream jetStream(JetStream js, Next next) {
        return proxy(JetStream.class, js, (method, args) -> {
            if (method.getName().equals("getConsumerContext") && args != null && args.length == 2
                    && "COMMANDS_1".equals(args[0])) {
                return reader(js.getConsumerContext((String) args[0], (String) args[1]), next);
            }
            return PASS;
        });
    }

    private static ConsumerContext reader(ConsumerContext reader, Next next) {
        return proxy(ConsumerContext.class, reader, (method, args) -> {
            if (method.getName().equals("iterate") && args != null && args.length == 1) {
                return subscription((IterableConsumer) method.invoke(reader, args), next);
            }
            return PASS;
        });
    }

    private static IterableConsumer subscription(IterableConsumer commands, Next next) {
        return proxy(IterableConsumer.class, commands, (method, args) -> {
            if (method.getName().equals("nextMessage") && args != null && args.length == 1
                    && args[0] instanceof Duration wait) {
                return next.next(commands, wait);
            }
            return PASS;
        });
    }

    /** What a reader of the commands does as its subscription is made. */
    private interface Subscribing {
        void subscribe() throws Exception;
    }

    /** A connection to the server whose readers of the commands do {@code subscribing} before each subscription. */
    private Connection subscribing(Subscribing subscribing) throws IOException, InterruptedException {
        Connection to = connect();
        return proxy(Connection.class, to, (method, args) -> {
            if (method.getName().equals("jetStream") && (args == null || args.length == 0)) {
                JetStream js = to.jetStream();
                return proxy(JetStream.class, js, (m, a) -> {
                    if (m.getName().equals("getConsumerContext") && a != null && a.length == 2
                            && "COMMANDS_1".equals(a[0])) {
                        ConsumerContext reader = js.getConsumerContext((String) a[0], (String) a[1]);
                        return proxy(ConsumerContext.class, reader, (r, ra) -> {
                            if (r.getName().equals("iterate")) subscribing.subscribe();
                            return PASS;
                        });
                    }
                    return PASS;
                });
            }
            return PASS;
        });
    }

    private Connection connect() throws IOException, InterruptedException {
        Connection c = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":"
                + nats.getMappedPort(4222)).build());
        opened.add(c);
        return c;
    }

    private void start(Connection connection) throws Exception {
        processor = new PartProcessor(1, "n1", connection, new Signals(new PrintStream(logged, true,
                StandardCharsets.UTF_8)), LIMITS, new Versions(), p -> { });
        processor.start();
    }

    // ---- commands and records
    // ----------------------------------------------------------------------------------------

    /** A start of a workflow never loaded: its decision writes its refusal and the head. */
    private void send(int k) throws Exception {
        real.jetStream().publish("cmd.1.start.caller-1.orders", ("{\"requestId\":\"r-" + k + "\"}")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String outcome(int position) {
        return "rec.1.out.caller-1." + position;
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

    /** Where the part holds the last record under {@code subject}. */
    private long at(String subject) throws Exception {
        return real.jetStreamManagement().getLastMessage("PART_1", subject).getSeq();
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
