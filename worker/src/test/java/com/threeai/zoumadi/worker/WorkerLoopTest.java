// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.client.Outcome;
import io.nats.client.Connection;
import io.nats.client.ErrorListener;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.ConsumerInfo;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The worker library's job loop on a real NATS server. A test thread stands for the part
 * processor: it reads the commands in order and writes each one's outcome, carrying out the first take of a job and
 * refusing every later one.
 */
class WorkerLoopTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TYPE = "check.credit";
    private static final Duration WAIT = Duration.ofSeconds(20);

    private static GenericContainer<?> nats;

    private Connection engine;
    private Thread decider;
    private final AtomicBoolean deciding = new AtomicBoolean(true);
    /** The commands the stand-in decided, as their subject and body. */
    private final List<String[]> decided = new CopyOnWriteArrayList<>();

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
        engine = connect();
        var jsm = engine.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        jsm.addStream(StreamConfiguration.builder().name("JOBS").subjects("job.>").storageType(StorageType.Memory).build());
        jsm.addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.>").storageType(StorageType.Memory).build());
        jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>").storageType(StorageType.Memory).build());
        jsm.addOrUpdateConsumer("COMMANDS_1", ConsumerConfiguration.builder().durable("decider")
                .ackPolicy(AckPolicy.Explicit).build());
        JetStreamSubscription commands = engine.jetStream().subscribe(null,
                PullSubscribeOptions.bind("COMMANDS_1", "decider"));
        decider = Thread.ofVirtual().start(() -> decide(commands));
    }

    @AfterEach
    void stop() throws Exception {
        deciding.set(false);
        decider.join();
        engine.close();
    }

    @Test
    void aTakenJobIsAcknowledgedOnceItsTakeIsDecidedAndItsHandlerReportsThroughIt() throws Exception {
        List<Outcome> outcomes = new CopyOnWriteArrayList<>();
        List<String> ackPendingWhileHandling = new CopyOnWriteArrayList<>();
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> {
                ackPendingWhileHandling.add(String.valueOf(consumer().getNumAckPending()));
                outcomes.add(job.stillWorking());
                outcomes.add(job.done("{\"creditOk\":{\"type\":\"Boolean\",\"value\":true}}"));
            });
            write("1-5-1-5", 5);
            until(() -> outcomes.size() == 2);
        }
        assertEquals(List.of("take", "working", "done"), kinds());
        assertTrue(outcomes.stream().allMatch(Outcome::carriedOut), outcomes.toString());
        assertEquals(List.of("0"), ackPendingWhileHandling, "the delivery is acknowledged before the handler runs");
        assertEquals(1, JSON.readTree(decided.get(2)[1]).get("try").asInt());
    }

    @Test
    void aHandlerThatThrowsReportsAFailureWithItsMessage() throws Exception {
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> {
                throw new IllegalStateException("the credit service did not answer");
            });
            write("1-6-1-6", 6);
            until(() -> kinds().contains("failure"));
        }
        assertEquals(List.of("take", "failure"), kinds());
        assertEquals("the credit service did not answer", JSON.readTree(decided.get(1)[1]).get("failureText").asText());
    }

    @Test
    void aSecondDeliveryOfATakenJobIsRefusedAcknowledgedAndNotHandled() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(30), 2, job -> handled.add(job.id()));
            write("1-7-1-7", 7);
            write("1-7-1-7", 8);
            until(() -> kinds().size() == 2 && consumer().getNumAckPending() == 0 && consumer().getNumPending() == 0);
            Thread.sleep(500);
        }
        assertEquals(List.of("take", "take"), kinds());
        assertEquals(List.of("1-7-1-7"), handled, "only the take carried out runs the handler");
    }

    @Test
    void aHandlerThatDoesNotReportLeavesTheJobToItsWorkBound() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> handled.add(job.id()));
            write("1-9-1-9", 9);
            until(() -> handled.size() == 1);
            Thread.sleep(500);
        }
        assertEquals(List.of("take"), kinds(), "nothing is sent for it: no still working, no report");
    }

    @Test
    void aSharedConsumerThatExistsIsUsedAsItIs() throws Exception {
        engine.jetStreamManagement().addOrUpdateConsumer("JOBS", ZoumadiWorker.consumer(TYPE, Duration.ofMinutes(7)));
        List<String> handled = new CopyOnWriteArrayList<>();
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> handled.add(job.id()));
            write("1-10-1-10", 10);
            until(() -> handled.size() == 1);
        }
        assertEquals(Duration.ofMinutes(7), consumer().getConsumerConfiguration().getAckWait(),
                "the library never changes a type's shared consumer");
    }

    /**
     * A broker that does not answer the creation of a type's shared consumer within the connection's wait, as one that
     * has just lost a server may not: the library asks again, the type is served once the
     * broker answers, and the program is given no missing answer. The server is held for three waits, then let go.
     */
    @Test
    void aTypeIsServedOnceTheBrokerAnswersTheCreationOfItsSharedConsumer() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        Duration wait = Duration.ofSeconds(1);
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options().connectionTimeout(wait), "worker-1")) {
            nats.getDockerClient().pauseContainerCmd(nats.getContainerId()).exec();
            Thread answering = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(wait.toMillis() * 3);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    nats.getDockerClient().unpauseContainerCmd(nats.getContainerId()).exec();
                }
            });
            try {
                worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> handled.add(job.id()));
            } finally {
                answering.join();
            }
            write("1-11-1-11", 11);
            until(() -> handled.size() == 1);
        }
        assertEquals(List.of("1-11-1-11"), handled);
    }

    /**
     * A broker that cannot answer yet, in the forms the client gives it: nothing answers the creation of a type's shared
     * consumer, then the answer is that JetStream is temporarily unavailable (10008), then a status without the broker's
     * code, then the consumer is created. A NATS server without JetStream stands for the broker, and a test connection
     * answers in JetStream's place, a while after the worker began to serve. The library asks again each time, and the
     * program is given none of them.
     */
    @Test
    void aTypeIsServedOnceABrokerThatCouldNotAnswerYetCreatesItsSharedConsumer() throws Exception {
        List<String> answered = new CopyOnWriteArrayList<>();
        try (GenericContainer<?> plain = new GenericContainer<>(DockerImageName.parse("nats:2.15.4-alpine"))
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1))) {
            plain.start();
            String url = "nats://" + plain.getHost() + ":" + plain.getMappedPort(4222);
            try (Connection jetStream = Nats.connect(url);
                    ZoumadiWorker worker = ZoumadiWorker.connect(new Options.Builder().server(url)
                            .connectionTimeout(Duration.ofSeconds(1)), "worker-1")) {
                String created = "{\"type\":\"io.nats.jetstream.api.v1.consumer_create_response\",\"stream_name\":\"JOBS\","
                        + "\"name\":\"" + ZoumadiWorker.consumerName(TYPE) + "\",\"created\":\"2026-12-20T00:00:00Z\","
                        + "\"config\":{\"durable_name\":\"" + ZoumadiWorker.consumerName(TYPE) + "\","
                        + "\"ack_policy\":\"explicit\",\"deliver_policy\":\"all\"},"
                        + "\"delivered\":{\"consumer_seq\":0,\"stream_seq\":0},"
                        + "\"ack_floor\":{\"consumer_seq\":0,\"stream_seq\":0},"
                        + "\"num_ack_pending\":0,\"num_redelivered\":0,\"num_waiting\":0,\"num_pending\":0}";
                String notYet = "{\"type\":\"io.nats.jetstream.api.v1.consumer_create_response\",\"error\":{\"code\":503,"
                        + "\"err_code\":10008,\"description\":\"JetStream system temporarily unavailable\"}}";
                String noCode = "{\"type\":\"io.nats.jetstream.api.v1.consumer_create_response\",\"error\":{\"code\":503,"
                        + "\"description\":\"no code\"}}";
                Thread answering = Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    jetStream.createDispatcher(m -> {
                        String answer = answered.isEmpty() ? notYet : answered.size() == 1 ? noCode : created;
                        answered.add(answer == notYet ? "10008" : answer == noCode ? "no code" : "created");
                        jetStream.publish(m.getReplyTo(), answer.getBytes(StandardCharsets.UTF_8));
                    }).subscribe("$JS.API.CONSUMER.CREATE.JOBS.>");
                });
                try {
                    worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> { });
                } finally {
                    answering.join();
                }
            }
        }
        assertEquals(List.of("10008", "no code", "created"), answered);
    }

    /**
     * A worker whose grant does not allow the creation of a type's shared consumer: the broker does not answer the
     * creation and tells the connection of the violation. The library asks again each wait and logs it each time, the
     * program's listener hears the violation, and {@code serve} does not return until the worker is closed.
     */
    @Test
    void aCreationTheWorkersGrantDoesNotAllowIsAskedAgainUntilTheWorkerIsClosed() throws Exception {
        String grant = "jetstream {}\nauthorization { users = [ { user: w, password: p, permissions: { publish: { deny: "
                + "[\"$JS.API.CONSUMER.CREATE.>\", \"$JS.API.CONSUMER.DURABLE.CREATE.>\"] } } } ] }\n";
        List<String> lines = new CopyOnWriteArrayList<>();
        List<String> heard = new CopyOnWriteArrayList<>();
        AtomicReference<Object> end = new AtomicReference<>("still asking");
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(ZoumadiWorker.class.getName());
        java.util.logging.Handler capture = capturing(lines);
        log.addHandler(capture);
        try (GenericContainer<?> granted = new GenericContainer<>(DockerImageName.parse("nats:2.15.4-alpine"))
                .withCopyToContainer(Transferable.of(grant), "/tmp/grant.conf").withCommand("-c", "/tmp/grant.conf")
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1))) {
            granted.start();
            ZoumadiWorker worker = ZoumadiWorker.connect(new Options.Builder()
                    .server("nats://" + granted.getHost() + ":" + granted.getMappedPort(4222)).userInfo("w", "p")
                    .connectionTimeout(Duration.ofSeconds(1)).errorListener(new ErrorListener() {
                        @Override
                        public void errorOccurred(Connection conn, String error) {
                            heard.add(error);
                        }
                    }), "worker-1");
            Thread serving = Thread.ofVirtual().start(() -> {
                try {
                    worker.serve(TYPE, Duration.ofSeconds(30), 1, job -> { });
                    end.set("served");
                } catch (Exception e) {
                    end.set(e);
                }
            });
            try {
                until(() -> {
                    if (!serving.isAlive()) throw new AssertionError("serve ended while the worker was open: " + end.get());
                    return lines.stream().filter(l -> l.contains("could not answer yet")).count() >= 3;
                });
            } finally {
                worker.close();
            }
            assertTrue(serving.join(WAIT), "serve ends once the worker is closed");
        } finally {
            log.removeHandler(capture);
        }
        assertTrue(end.get() instanceof Exception, "serve gives its program the closing, not a type served: " + end.get());
        assertTrue(lines.stream().allMatch(l -> l.contains(TYPE)), lines.toString());
        assertTrue(heard.stream().anyMatch(h -> h.contains("Permissions Violation")
                && h.contains("$JS.API.CONSUMER.CREATE.JOBS." + ZoumadiWorker.consumerName(TYPE))), heard.toString());
    }

    /**
     * The library's log lines name types and codes, never a job's or an instance's identity or data: a message that is
     * not a job, a handler that fails after it reported, a failure and a take
     * the broker does not accept, and a take not decided within its work bound, each for a job whose identity and data
     * are marked, the handler's own error naming them.
     */
    @Test
    void theLibrarysLogLinesNameTypesAndCodesAndNoJobsIdentityOrData() throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(ZoumadiWorker.class.getName());
        java.util.logging.Handler capture = capturing(lines);
        log.addHandler(capture);
        String mark = "Qz7Mark";
        String data = "{\"orderId\":{\"type\":\"String\",\"value\":\"" + mark + "\"}}";
        try (ZoumadiWorker worker = ZoumadiWorker.connect(options(), "worker-1")) {
            worker.serve(TYPE, Duration.ofSeconds(3), 1, job -> {
                if (job.id().equals("1-434343-1-434343")) {
                    // The broker no longer takes the commands: the failure the handler's error sends is not accepted.
                    deciding.set(false);
                    engine.jetStreamManagement().deleteStream("COMMANDS_1");
                } else {
                    job.done();
                }
                throw new IllegalStateException("could not ship " + job.data() + " of " + job.id() + " in "
                        + job.instance());
            });
            engine.jetStream().publish("job.1." + TYPE + ".x", ("{\"kind\":\"other\",\"note\":\"" + mark + "\"}")
                    .getBytes(StandardCharsets.UTF_8));
            engine.jetStream().publish("job.1." + TYPE + ".y", (mark + " is not JSON").getBytes(StandardCharsets.UTF_8));
            until(() -> lines.stream().filter(l -> l.contains("is not a job")).count() >= 2);
            write("1-424242-1-424242", 1, data);
            until(() -> lines.stream().anyMatch(l -> l.contains("failed after it reported")));
            write("1-434343-1-434343", 2, data);
            until(() -> lines.stream().anyMatch(l -> l.contains("A failure of type")));
            write("1-444444-1-444444", 3, data);
            until(() -> lines.stream().anyMatch(l -> l.contains("A take of type") && l.contains("not accepted")));
            // Commands taken again, and no one deciding them: the take is not decided within its work bound. The part's
            // records go with its commands, which start again at one, as a part's never do while its records stand.
            engine.jetStreamManagement().addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.>")
                    .storageType(StorageType.Memory).build());
            engine.jetStreamManagement().purgeStream("PART_1");
            engine.jetStreamManagement().purgeStream("JOBS");
            write("1-454545-1-454545", 4, data);
            until(() -> lines.stream().anyMatch(l -> l.contains("not decided within its work bound")));
        } finally {
            log.removeHandler(capture);
        }
        for (String line : lines) {
            for (String value : List.of(mark, "424242", "434343", "444444", "454545")) {
                assertTrue(!line.contains(value), "a log line holds " + value + ": " + line);
            }
        }
        assertTrue(lines.stream().filter(l -> !l.contains("is not a job")).allMatch(l -> l.contains(TYPE)), lines.toString());
    }

    /** A handler that adds each log line, as it is written out, to {@code lines}. */
    private static java.util.logging.Handler capturing(List<String> lines) {
        return new java.util.logging.Handler() {
            private final java.util.logging.Formatter formatter = new java.util.logging.SimpleFormatter();

            @Override
            public void publish(java.util.logging.LogRecord r) {
                lines.add(formatter.formatMessage(r));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    /** The stand-in for the part processor: each command's outcome under its sender and position. */
    private void decide(JetStreamSubscription commands) {
        Set<String> taken = new HashSet<>();
        while (deciding.get()) {
            try {
                for (Message m : commands.fetch(10, Duration.ofMillis(200))) {
                    String[] tokens = m.getSubject().split("\\.");
                    String kind = tokens[2];
                    String sender = tokens[3];
                    String body = new String(m.getData(), StandardCharsets.UTF_8);
                    decided.add(new String[] {kind, body});
                    ObjectNode outcome = JSON.createObjectNode().put("kind", "outcome")
                            .put("command", m.metaData().streamSequence());
                    String job = JSON.readTree(body).path("job").asText();
                    if (kind.equals("take") && !taken.add(job)) {
                        outcome.put("result", "REFUSED").put("code", "BUS_INVALID_STATE").put("reason", "The job is not Waiting");
                    } else {
                        outcome.put("result", "CARRIED_OUT");
                    }
                    engine.jetStream().publish("rec.1.out." + sender + "." + m.metaData().streamSequence(),
                            JSON.writeValueAsBytes(outcome));
                    m.ack();
                }
            } catch (Exception e) {
                if (deciding.get()) e.printStackTrace();
            }
        }
    }

    /** A job made Waiting by the decision at {@code revision}, written to its type's channel. */
    private void write(String job, long revision) throws Exception {
        write(job, revision, "{\"orderId\":{\"type\":\"String\",\"value\":\"ORD-1\"}}");
    }

    /** As {@link #write(String, long)}, the job carrying {@code data}. */
    private void write(String job, long revision, String data) throws Exception {
        ObjectNode record = JSON.createObjectNode().put("kind", "job").put("id", job)
                .put("instance", job.substring(0, job.lastIndexOf('-'))).put("workflow", "orders").put("version", 1)
                .put("step", "CheckCredit").put("type", TYPE)
                .put("try", 1).put("triesLeft", 3).put("state", "WAITING").put("revision", revision);
        record.set("data", JSON.readTree(data));
        engine.jetStream().publish(NatsMessage.builder().subject("job.1." + TYPE + "." + job)
                .headers(new Headers().put("Nats-Msg-Id", job + ":" + revision))
                .data(JSON.writeValueAsBytes(record)).build());
    }

    private List<String> kinds() {
        return decided.stream().map(d -> d[0]).toList();
    }

    private ConsumerInfo consumer() throws Exception {
        return engine.jetStreamManagement().getConsumerInfo("JOBS", ZoumadiWorker.consumerName(TYPE));
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    private static void until(Check check) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!check.holds()) {
            if (System.nanoTime() > end) throw new AssertionError("not reached within " + WAIT);
            Thread.sleep(50);
        }
    }

    private static Options.Builder options() {
        return new Options.Builder().server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222));
    }

    private static Connection connect() throws Exception {
        return Nats.connect(options().build());
    }
}
