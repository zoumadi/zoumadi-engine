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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The time keeper on a real NATS server: for a part it follows, it
 * reads each job's latest value and asks the part, with a command naming the job and the revision it read, once a
 * wait time or a work bound has passed, and once a step's time has come, naming the instance and the start; once for each
 * revision and each start, and again only while the broker does not take it, the refusal logged once. A part whose records cannot be read yet is read again, and a part forgotten is owed nothing.
 */
class TimeKeeperTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static GenericContainer<?> nats;

    private Connection connection;
    private Thread keeping;
    private TimeKeeper keeper;
    /** How far the clock given to the keeper has been set forward. */
    private volatile Duration ahead = Duration.ZERO;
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
                new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8)), new Clock() {
                    @Override
                    public Instant instant() {
                        return Instant.now().plus(ahead);
                    }

                    @Override
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(ZoneId zone) {
                        return this;
                    }
                });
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

    @Test
    void aTimeThatComesIsAskedOfThePartOnceForItsStartAndOneThatHasPassedAtOnce() throws Exception {
        // It passed before the keeper reads the part, as after a takeover; one that has ended owes nothing.
        time("1-7-1", 20, Instant.now().minusSeconds(3600), "RUNNING");
        time("1-7-2", 20, Instant.now().minusSeconds(3600), "ENDED");
        write(1, "1-7-3-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT0.5S\"");
        keeper.follow(1);
        await(() -> commands(1, "time-passed").size() == 1, "the time that had passed");
        assertEquals(List.of("1-7-1@20"), commands(1, "time-passed"));
        Instant due = Instant.now().plusSeconds(2);
        time("1-9-1", 40, due, "RUNNING");
        time("1-9-2", 40, Instant.now().plusSeconds(1), "RUNNING");
        time("1-9-2", 40, Instant.now().plusSeconds(1), "ENDED");
        await(() -> commands(1, "time-passed").size() == 2, "the time that came");
        assertTrue(!Instant.now().isBefore(due), "never before its moment");
        Thread.sleep(2500);
        assertEquals(List.of("1-7-1@20", "1-9-1@40"), commands(1, "time-passed"), "once for its start");
        assertEquals(List.of("1-7-3-20:30"), commands(1, "wait-passed"), "the jobs' commands as before");
    }

    @Test
    void manyTimesThatPassedBeforeItReadsThePartAreEachAskedOnce() throws Exception {
        int count = 5_000;
        Instant due = Instant.now().minusSeconds(3600);
        for (int k = 1; k <= count; k++) time("1-" + k + "-1", 20, due, "RUNNING");
        keeper.follow(1);
        await(Duration.ofSeconds(60), () -> count("COMMANDS_1") >= count, "every time that had passed");
        Thread.sleep(2500);
        assertEquals(count, count("COMMANDS_1"), "once for each start");
        assertEquals(count, connection.jetStreamManagement().getStreamInfo("COMMANDS_1", StreamInfoOptions.allSubjects())
                .getStreamState().getSubjectMap().get("cmd.1.time-passed.n1"));
    }

    @Test
    void aPartWhoseCommandsHaveNoRoomForManyTimesLeavesAnotherPartsTimesComing() throws Exception {
        // Part 1 takes no command, and owes more of them than are written in the second after which each is written again.
        connection.jetStreamManagement().deleteStream("COMMANDS_1");
        part(1, 1);
        connection.jetStream().publish("cmd.1.start.caller-1", "{}".getBytes(StandardCharsets.UTF_8));
        Instant due = Instant.now().minusSeconds(3600);
        for (int k = 1; k <= 20_000; k++) time("1-" + k + "-1", 20, due, "RUNNING");
        keeper.follow(1);
        await(() -> logged().contains("A write the broker refused"), "part 1's refusal logged");
        Thread.sleep(5000);
        part(2, -1);
        write(2, "2-7-1-20", "check.credit", "RETRY_WAITING", 30, ",\"wait\":\"PT0.1S\"");
        keeper.follow(2);
        await(() -> commands(2, "wait-passed").size() == 1, "part 2's wait passed");
        // Part 1 is forgotten too: once it has room, nothing is written to it.
        keeper.forget(1);
        Thread.sleep(2000);
        connection.jetStreamManagement().purgeStream("COMMANDS_1");
        Thread.sleep(2500);
        assertEquals(0, count("COMMANDS_1"), "a part forgotten is owed nothing");
    }

    @Test
    void aClockSetForwardWhileItWaitsMakesATimeComeWithinTheMinute() throws Exception {
        keeper.follow(1);
        time("1-7-1", 20, Instant.now().plus(Duration.ofHours(2)), "RUNNING");
        Thread.sleep(2000);
        assertEquals(0, count("COMMANDS_1"));
        // Nothing else reaches the keeper: it finds the clock changed by its own look.
        ahead = Duration.ofHours(3);
        await(Duration.ofSeconds(75), () -> commands(1, "time-passed").size() == 1, "the time read by the clock set forward");
        assertEquals(List.of("1-7-1@20"), commands(1, "time-passed"));
    }

    /** A time record, as the part processor writes it. */
    private void time(String instance, long start, Instant due, String state) throws Exception {
        connection.jetStream().publish("rec.1.time." + instance + "." + start, ("{\"kind\":\"time\",\"instance\":\"" + instance
                + "\",\"start\":" + start + ",\"event\":\"TooLate\",\"due\":\"" + due + "\",\"state\":\"" + state + "\"}")
                .getBytes(StandardCharsets.UTF_8));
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

    /** The time keeper's commands of {@code kind} on the part's commands, each as its job and revision, or its instance and start. */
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
                found.add(body.has("job") ? body.get("job").asText() + ":" + body.get("revision").asLong()
                        : body.get("instance").asText() + "@" + body.get("start").asLong());
                assertEquals(2, body.size(), body.toString());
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
        await(WAIT, check, what);
    }

    private static void await(Duration most, Check check, String what) throws Exception {
        long end = System.nanoTime() + most.toNanos();
        while (System.nanoTime() < end) {
            if (check.holds()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("not within " + most + ": " + what);
    }

    private interface Check {
        boolean holds() throws Exception;
    }
}
