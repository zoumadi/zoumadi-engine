// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.leadership;

import com.threeai.zoumadi.engine.part.Decision;
import com.threeai.zoumadi.engine.part.Head;
import com.threeai.zoumadi.engine.part.Versions;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.Settings;
import com.threeai.zoumadi.engine.start.Start;
import com.threeai.zoumadi.engine.time.TimeKeeper;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Leadership on a real NATS server: a server outside a cluster leads every
 * part it holds, so at the start the engine beside it starts a processor for each, whose first write is the part's
 * head. A leader notice and dropped messages are each a reason to read the parts again, and change nothing while the
 * state shows the same leader. A processor that gives its part up has the part read, and since its server still leads
 * it, leadership starts another, which takes the part again.
 */
class LeadershipOnABrokerTest {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);

    private static GenericContainer<?> nats;

    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();

    @BeforeAll
    static void up() {
        nats = new GenericContainer<>(DockerImageName.parse("nats:2.15.4-alpine")).withCommand("-js", "-n", "n1")
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
        nats.start();
    }

    @AfterAll
    static void down() {
        nats.stop();
    }

    @Test
    void theEngineBesideTheLeaderHoldsEveryPartANoticeChangesNothingAndAPartGivenUpIsTakenAgain() throws Exception {
        Signals signals = new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8));
        Settings settings = Settings.from(Map.of("ZOUMADI_SERVER",
                "nats://" + nats.getHost() + ":" + nats.getMappedPort(4222), "ZOUMADI_REPLICAS", "1", "ZOUMADI_PARTS", "2"));
        Start start = new Start(settings, signals);
        try (Connection connection = start.connect(() -> { }, () -> { })) {
            start.brokerObjects(connection);
            Leadership leadership = new Leadership(connection, 2, LIMITS, signals,
                    new TimeKeeper(connection, "n1", settings::workBound, LIMITS.message(), signals, Clock.systemUTC()),
                    new Versions());
            leadership.start();
            await(connection, 1, "n1");
            await(connection, 2, "n1");
            awaitTaken(1, 1);
            awaitTaken(2, 1);

            connection.publish("$JS.EVENT.ADVISORY.STREAM.LEADER_ELECTED.PART_1", new byte[0]);
            leadership.dropped();
            Thread.sleep(2000);
            assertTrue(logged().contains("The client dropped messages"), logged());
            assertEquals(1, taken(1), "taken once: " + logged());
            assertEquals(1, taken(2), "taken once: " + logged());
            assertFalse(logged().contains("Part given up"), logged());

            // Another engine's takeover: the processor's next write finds the head changed, and it gives the part up.
            connection.jetStream().publish("rec.1.head", new Head("n2", null, 0).json());
            connection.jetStream().publish("cmd.1.start.caller-1.orders",
                    "{\"requestId\":\"r-1\"}".getBytes(StandardCharsets.UTF_8));
            awaitTaken(1, 2);
            await(connection, 1, "n1");
            assertTrue(logged().contains("Part given up"), logged());
            assertEquals(1, taken(2), "the other part is left as it was");
        }
    }

    private static void await(Connection connection, int part, String holder) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            Head head = head(connection, part);
            if (head != null && holder.equals(head.holder())) return;
            Thread.sleep(100);
        }
        throw new AssertionError("part " + part + " not held by " + holder + " within " + WAIT + ": "
                + head(connection, part));
    }

    /** How many times a processor of this engine took the part. */
    private long taken(int part) {
        java.util.regex.Pattern named = java.util.regex.Pattern.compile("\"part\":" + part + "[,}]");
        return logged().lines().filter(l -> l.contains("Part taken") && named.matcher(l).find()).count();
    }

    private void awaitTaken(int part, long times) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (taken(part) < times && System.nanoTime() < end) Thread.sleep(100);
        assertEquals(times, taken(part), "part " + part + " taken: " + logged());
    }

    private static Head head(Connection connection, int part) throws IOException {
        try {
            return Head.parse(connection.jetStreamManagement().getLastMessage("PART_" + part, "rec." + part + ".head")
                    .getData());
        } catch (JetStreamApiException none) {
            return null;
        }
    }

    private String logged() {
        return logged.toString(StandardCharsets.UTF_8);
    }
}
