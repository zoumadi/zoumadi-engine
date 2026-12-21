// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.ConsumerContext;
import io.nats.client.JetStream;
import io.nats.client.JetStreamManagement;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.ConsumerConfiguration;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.threeai.zoumadi.engine.part.Faults.PASS;
import static com.threeai.zoumadi.engine.part.Faults.proxy;
import static com.threeai.zoumadi.engine.part.Faults.refusal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A takeover writes the part's Waiting jobs again before its first command, on a real NATS
 * server. Its reader gives the latest value of each job and of the head, the head last, and the read ends with the
 * head: the processor goes on to its first command at once, with no job Waiting and with more Waiting jobs than one
 * read brings, and not when the wait of its last read runs out.
 */
class TakeoverTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Duration WAIT = Duration.ofSeconds(30);
    // How long one of the takeover's reads waits for more than it has brought.
    private static final Duration A_READ_WAITS = Duration.ofSeconds(5);
    private static final Pattern TIME = Pattern.compile("\"time\":\"([^\"]+)\"");
    private static final int BAD_REQUEST = 10003;
    private static final int NOT_FOUND = 10014;

    private static GenericContainer<?> nats;

    private Connection real;
    private PartProcessor processor;
    private Signals signals;
    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();
    private final List<Connection> opened = new CopyOnWriteArrayList<>();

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
        if (signals != null) signals.close();
        for (Connection c : opened) c.close();
        real.close();
    }

    @Test
    void withNoJobWaitingTheFirstCommandIsReadOnceTheHeadIsBrought() throws Exception {
        send(1);
        start();
        await(() -> stored(outcome(1)), "the decision of command 1");
        assertWrittenAgainWithinAReadsWait(0);
    }

    @Test
    void everyWaitingJobIsWrittenAgainOverSeveralReadsAndTheFirstCommandFollowsAtOnce() throws Exception {
        // More records than one read brings: 150 Waiting jobs and 100 Done, then the head the takeover writes.
        for (int k = 1; k <= 250; k++) job(k, k <= 150 ? "WAITING" : "DONE");
        send(1);
        start();
        await(() -> stored(outcome(1)), "the decision of command 1");
        assertEquals(150, real.jetStreamManagement().getStreamInfo("JOBS").getStreamState().getMsgCount(),
                "every Waiting job on its channel, and no other");
        assertWrittenAgainWithinAReadsWait(150);
        String scraped = scrape();
        assertTrue(scraped.lines().anyMatch(l -> l.equals("zoumadi_part_takeovers_total 1.0")), "one takeover:\n" + scraped);
        assertFalse(scraped.contains("zoumadi_jobs_issued_total{"), "a job written again is not issued again");
    }

    @Test
    void aRefusalOfTheTakeoversReaderIsLoggedOnceUntilItReadsFurtherAndTheTakeoverGoesOn() throws Exception {
        for (int k = 1; k <= 250; k++) job(k, k <= 150 ? "WAITING" : "DONE");
        send(1);
        AtomicInteger made = new AtomicInteger();
        AtomicInteger fetched = new AtomicInteger();
        // The broker refuses to make the first two readers, then refuses the second read of the third, after its first
        // has brought some of the jobs, and of the fourth, whose first brings the same jobs again; the fifth reads on.
        Connection to = connect();
        start(proxy(Connection.class, to, (method, args) -> {
            if (args != null && args.length > 0) return PASS;
            if (method.getName().equals("jetStreamManagement")) {
                return proxy(JetStreamManagement.class, to.jetStreamManagement(), (m, a) -> {
                    if (m.getName().equals("addOrUpdateConsumer") && "PART_1".equals(a[0])
                            && ((ConsumerConfiguration) a[1]).getName().startsWith("jobs")
                            && made.incrementAndGet() <= 2) {
                        throw refusal(BAD_REQUEST);
                    }
                    return PASS;
                });
            }
            if (method.getName().equals("jetStream")) {
                JetStream js = to.jetStream();
                return proxy(JetStream.class, js, (m, a) -> {
                    if (!m.getName().equals("getConsumerContext") || !"PART_1".equals(a[0])) return PASS;
                    ConsumerContext reader = js.getConsumerContext((String) a[0], (String) a[1]);
                    return proxy(ConsumerContext.class, reader, (r, ra) -> {
                        if (!r.getName().equals("fetch")) return PASS;
                        int k = fetched.incrementAndGet();
                        if (k == 2 || k == 4) throw refusal(NOT_FOUND);
                        return PASS;
                    });
                });
            }
            return PASS;
        }));
        await(() -> stored(outcome(1)), "the decision of command 1");
        String log = logged.toString(StandardCharsets.UTF_8);
        assertTrue(line(log, "\"Waiting jobs written again\"").contains("\"jobs\":150"), log);
        assertEquals(5, made.get(), "five readers");
        List<String> refused = log.lines().filter(l -> l.contains("A read the broker refused")).toList();
        assertEquals(2, refused.size(), "the readers refused one after another logged once, and again after a read "
                + "that brought jobs no read before it brought, not after one that brought the same again:\n" + log);
        assertTrue(refused.get(0).contains("\"code\":\"SYS_BROKER_READ_REFUSAL_" + BAD_REQUEST + "\"")
                && refused.get(1).contains("\"code\":\"SYS_BROKER_READ_REFUSAL_" + NOT_FOUND + "\""), log);
    }

    /** The Waiting jobs written again, {@code jobs} of them, well before one read's wait would have run out. */
    private void assertWrittenAgainWithinAReadsWait(int jobs) {
        String log = logged.toString(StandardCharsets.UTF_8);
        String taken = line(log, "\"Part taken\"");
        String written = line(log, "\"Waiting jobs written again\"");
        assertTrue(written.contains("\"jobs\":" + jobs), log);
        Duration between = Duration.between(time(taken), time(written));
        assertTrue(between.compareTo(A_READ_WAITS.dividedBy(2)) < 0,
                "Waiting jobs written again " + between + " after the part was taken: " + log);
    }

    private static String line(String log, String message) {
        return log.lines().filter(l -> l.contains(message)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + message + " in " + log));
    }

    private static Instant time(String line) {
        Matcher m = TIME.matcher(line);
        assertTrue(m.find(), line);
        return Instant.parse(m.group(1));
    }

    // ---- the processor and its connection
    // ----------------------------------------------------------------------------

    private Connection connect() throws IOException, InterruptedException {
        Connection c = Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":"
                + nats.getMappedPort(4222)).build());
        opened.add(c);
        return c;
    }

    private void start() throws Exception {
        start(connect());
    }

    private void start(Connection connection) throws Exception {
        signals = new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8));
        signals.serve(0);
        processor = new PartProcessor(1, "n1", connection, signals, LIMITS, new Versions(), p -> { });
        processor.start();
    }

    /** The engine's metrics as its endpoint offers them. */
    private String scrape() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + signals.port() + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    // ---- commands and records
    // ----------------------------------------------------------------------------------------

    /** A start of a workflow never loaded: its decision writes its refusal and the head. */
    private void send(int k) throws Exception {
        real.jetStream().publish("cmd.1.start.caller-1.orders", ("{\"requestId\":\"r-" + k + "\"}")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** A job record of the part, as a decision writes it, in {@code state}. */
    private void job(int k, String state) throws Exception {
        String instance = "1-" + k + "-1";
        String id = instance + "-1";
        byte[] record = ("{\"kind\":\"job\",\"id\":\"" + id + "\",\"instance\":\"" + instance
                + "\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Ship\""
                + ",\"type\":\"ship\",\"try\":1,\"triesLeft\":3,\"state\":\"" + state + "\",\"revision\":" + k
                + ",\"data\":{}}").getBytes(StandardCharsets.UTF_8);
        real.jetStream().publish("rec.1.job." + instance + "." + id + ".ship", record);
    }

    private static String outcome(int position) {
        return "rec.1.out.caller-1." + position;
    }

    private boolean stored(String subject) {
        try {
            var state = real.jetStreamManagement().getStreamInfo("PART_1", StreamInfoOptions.filterSubjects(subject))
                    .getStreamState();
            long n = 0;
            if (state.getSubjects() != null) for (Subject s : state.getSubjects()) n += s.getCount();
            return n > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + WAIT + ": " + what);
            Thread.sleep(100);
        }
    }
}
