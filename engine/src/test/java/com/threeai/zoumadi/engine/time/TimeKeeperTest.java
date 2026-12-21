// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.time;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfoOptions;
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
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The time keeper on a real NATS server: for a part it follows, it
 * reads each job's latest value and asks the part, with a command naming the job and the revision it read, once a
 * wait time or a work bound has passed; once for each revision, and again only while the broker does not take it, the
 * refusal logged once. A part whose records cannot be read yet is read again, and a part forgotten is owed nothing.
 */
class TimeKeeperTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static GenericContainer<?> nats;

    private Connection connection;
    private Thread keeping;
    private TimeKeeper keeper;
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

    @BeforeEach
    void keeper() throws Exception {
        connection = Nats.connect(new Options.Builder()
                .server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222)).build());
        JetStreamManagement jsm = connection.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        part(1, -1);
        keeper = new TimeKeeper(connection, "n1", type -> Duration.ofSeconds(1), 1024 * 1024,
                new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8)), Clock.systemUTC());
        // The program's thread, here one the test can end.
        keeping = new Thread(keeper, "time-keeper-test");
        keeping.setDaemon(true);
        keeping.start();
    }

    @AfterEach
    void stop() throws Exception {
        keeping.interrupt();
        keeping.join(WAIT.toMillis());
        connection.close();
    }

    @Test
    void aPassedWaitAndAPassedWorkBoundAreAskedOfThePartOnceForTheRevisionRead() throws Exception {
        keeper.follow(1);
        write(1, "1-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT0.5S\"");
        await(() -> commands(1, "wait-passed").size() == 1, "the wait passed");
        assertEquals(List.of("1-7-1-20:30"), commands(1, "wait-passed"));

        // Taken again: the work bound, one second, runs from this record.
        write(1, "1-7-1-20", "check.credit", "IN_PROCESSING", 31, "");
        await(() -> commands(1, "bound-passed").size() == 1, "the work bound passed");
        Thread.sleep(2500);
        assertEquals(List.of("1-7-1-20:30"), commands(1, "wait-passed"), "once for its revision");
        assertEquals(List.of("1-7-1-20:31"), commands(1, "bound-passed"), "once for its revision");

        // A job in no state that runs a time owes nothing.
        write(1, "1-7-1-21", "ship", "WAITING", 32, "");
        Thread.sleep(2500);
        assertEquals(2, count("COMMANDS_1"));
    }

    @Test
    void aCommandTheBrokerDoesNotTakeIsWrittenAgainUntilItIsTakenItsRefusalLoggedOnce() throws Exception {
        // The commands' room holds one command, and holds one already.
        connection.jetStreamManagement().deleteStream("COMMANDS_1");
        part(1, 1);
        connection.jetStream().publish("cmd.1.start.caller-1", "{}".getBytes(StandardCharsets.UTF_8));
        keeper.follow(1);
        write(1, "1-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT0.1S\"");
        await(() -> logged().contains("A write the broker refused"), "the refusal logged");
        Thread.sleep(2500);
        assertEquals(1, lines("A write the broker refused"), "logged once, while it is written again: " + logged());
        assertTrue(logged().contains("SYS_COMMAND_LOG_CAPACITY_EXHAUSTED"), logged());

        connection.jetStreamManagement().purgeStream("COMMANDS_1");
        await(() -> commands(1, "wait-passed").size() == 1, "taken once there is room");
        Thread.sleep(2500);
        assertEquals(List.of("1-7-1-20:30"), commands(1, "wait-passed"));
    }

    @Test
    void aWaitThatDoesNotPassInTheTimeTheEngineCanCountLeavesTheOtherJobsWaitsPassing() throws Exception {
        keeper.follow(1);
        // 500 million years, then the longest wait a duration holds: neither passes.
        write(1, "1-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT4383000000000H\"");
        write(1, "1-7-1-21", "check.credit", "RETRY_WAITING", 31, ",\"wait\":\"PT9223372036854775807S\"");
        Thread.sleep(500);
        write(1, "1-7-1-22", "check.credit", "RETRY_WAITING", 32, ",\"wait\":\"PT0.1S\"");
        await(() -> commands(1, "wait-passed").size() == 1, "the other job's wait passed");
        assertEquals(List.of("1-7-1-22:32"), commands(1, "wait-passed"));
    }

    @Test
    void aPartWhoseRecordsCannotBeReadYetIsReadAgainAndAPartForgottenIsOwedNothing() throws Exception {
        keeper.follow(2);
        await(() -> logged().contains("A read the broker refused"), "the refused read logged");
        part(2, -1);
        write(2, "2-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT0.1S\"");
        await(() -> commands(2, "wait-passed").size() == 1, "read again once its records are there");
        assertEquals(1, lines("A read the broker refused"), "logged once: " + logged());

        keeper.forget(2);
        Thread.sleep(500);
        write(2, "2-7-1-21", "check.credit", "RETRY_WAITING", 31, ",\"wait\":\"PT0.1S\"");
        Thread.sleep(2500);
        assertEquals(List.of("2-7-1-20:30"), commands(2, "wait-passed"), "a part forgotten is owed nothing");
    }

    /** A part's records and commands, as the start makes them on one server; {@code room} commands, or any number. */
    private void part(int part, long room) throws IOException, JetStreamApiException {
        JetStreamManagement jsm = connection.jetStreamManagement();
        if (!jsm.getStreamNames().contains("PART_" + part)) {
            jsm.addStream(StreamConfiguration.builder().name("PART_" + part).subjects("rec." + part + ".>")
                    .storageType(StorageType.Memory).allowAtomicPublish(true).discardPolicy(DiscardPolicy.New).build());
        }
        jsm.addStream(StreamConfiguration.builder().name("COMMANDS_" + part)
                .subjects("cmd." + part + ".*.*", "cmd." + part + ".*.*.>").storageType(StorageType.Memory)
                .discardPolicy(DiscardPolicy.New).maxMessages(room).build());
    }

    /** A job record, as the part processor writes it. */
    private void write(int part, String id, String type, String state, long revision, String more) throws Exception {
        String instance = id.substring(0, id.lastIndexOf('-'));
        byte[] record = ("{\"kind\":\"job\",\"id\":\"" + id + "\",\"instance\":\"" + instance
                + "\",\"workflow\":\"orders\",\"version\":1,\"step\":\"Check\""
                + ",\"type\":\"" + type + "\",\"try\":1,\"triesLeft\":3,\"state\":\"" + state + "\",\"revision\":"
                + revision + ",\"data\":{}" + more + "}").getBytes(StandardCharsets.UTF_8);
        connection.jetStream().publish("rec." + part + ".job." + instance + "." + id + "." + type, record);
    }

    /** The time keeper's commands of {@code kind} on the part's commands, each as its job and revision. */
    private List<String> commands(int part, String kind) throws Exception {
        JetStreamManagement jsm = connection.jetStreamManagement();
        long last = jsm.getStreamInfo("COMMANDS_" + part, StreamInfoOptions.allSubjects()).getStreamState()
                .getLastSequence();
        List<String> found = new ArrayList<>();
        for (long seq = 1; seq <= last; seq++) {
            try {
                var message = jsm.getMessage("COMMANDS_" + part, seq);
                if (!message.getSubject().equals("cmd." + part + "." + kind + ".n1")) continue;
                JsonNode body = JSON.readTree(message.getData());
                found.add(body.get("job").asText() + ":" + body.get("revision").asLong());
            } catch (JetStreamApiException removed) {
                // Purged.
            }
        }
        return found;
    }

    private long count(String stream) throws Exception {
        return connection.jetStreamManagement().getStreamInfo(stream).getStreamState().getMsgCount();
    }

    private String logged() {
        return logged.toString(StandardCharsets.UTF_8);
    }

    private long lines(String event) {
        return logged().lines().filter(l -> l.contains(event)).count();
    }

    private static void await(Check check, String what) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            if (check.holds()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("not within " + WAIT + ": " + what);
    }

    private interface Check {
        boolean holds() throws Exception;
    }
}
