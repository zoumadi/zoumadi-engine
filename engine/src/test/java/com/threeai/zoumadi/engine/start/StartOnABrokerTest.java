// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.Connection;
import io.nats.client.JetStreamManagement;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The start on a real NATS server: it connects to the server
 * beside it, waiting while that server does not accept connections yet, and is told when the connection is lost; it
 * creates every broker object, or checks the one that exists and stops at one it cannot run with, naming it; and it
 * writes its release record once, refusing a release that does not follow the recorded one. A credential or an
 * authority it cannot read stops it, naming the setting.
 */
class StartOnABrokerTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    private static GenericContainer<?> nats;

    private final ByteArrayOutputStream logged = new ByteArrayOutputStream();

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
    void empty() throws Exception {
        try (Connection connection = Nats.connect(new Options.Builder().server(server()).build())) {
            JetStreamManagement jsm = connection.jetStreamManagement();
            for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        }
    }

    @Test
    void theStartMakesEveryBrokerObjectAndWritesItsReleaseAndAnotherStartChecksThemAndWritesNothing() throws Exception {
        Settings settings = settings(Map.of());
        try (Connection connection = start(settings).connect(() -> { }, () -> { })) {
            start(settings).brokerObjects(connection);
            JetStreamManagement jsm = connection.jetStreamManagement();
            assertEquals(Set.of("COMMANDS_1", "COMMANDS_2", "PART_1", "PART_2", "JOBS", "ENGINE"),
                    Set.copyOf(jsm.getStreamNames()));
            for (String name : jsm.getStreamNames()) {
                StreamConfiguration made = jsm.getStreamInfo(name).getConfiguration();
                assertEquals(1, made.getReplicas(), name);
                assertEquals(DiscardPolicy.New, made.getDiscardPolicy(), name);
                assertEquals(StorageType.File, made.getStorageType(), name);
            }

            start(settings).release(connection, new Release(0, 1, 0));
            // Another engine's start: the objects stand as it needs them, and its release is the one recorded.
            start(settings).brokerObjects(connection);
            start(settings).release(connection, new Release(0, 1, 0));
            assertEquals(1, records(jsm), "its release written once");

            start(settings).release(connection, new Release(0, 1, 1));
            assertEquals(2, records(jsm), "a newer patch writes its own");
            Start.Refused back = assertThrows(Start.Refused.class,
                    () -> start(settings).release(connection, new Release(0, 1, 0)));
            assertTrue(back.getMessage().startsWith("eng.release: the broker's records were last written by release 0.1.1"),
                    back.getMessage());
            assertEquals(2, records(jsm));
        }
    }

    @Test
    void aBrokerObjectTheEngineCannotRunWithStopsTheStartNamingIt() throws Exception {
        Settings settings = settings(Map.of());
        try (Connection connection = start(settings).connect(() -> { }, () -> { })) {
            connection.jetStreamManagement().addStream(StreamConfiguration.builder().name("COMMANDS_1")
                    .subjects("cmd.1.*.*", "cmd.1.*.*.>").storageType(StorageType.File).replicas(1)
                    .discardPolicy(DiscardPolicy.New).duplicateWindow(Duration.ofMinutes(5)).build());
            Start.Refused refused = assertThrows(Start.Refused.class, () -> start(settings).brokerObjects(connection));
            assertEquals("COMMANDS_1 has the duplicate window PT5M, the repeat window is PT2M", refused.getMessage());
        }
    }

    @Test
    void aCredentialOrAnAuthorityTheStartCannotReadStopsItNamingTheSetting() {
        Start.Refused credential = assertThrows(Start.Refused.class,
                () -> start(settings(Map.of("ZOUMADI_CREDENTIALS", "/no/such/engine.creds"))).connect(() -> { }, () -> { }));
        assertEquals("ZOUMADI_CREDENTIALS: /no/such/engine.creds cannot be read", credential.getMessage());
        Start.Refused authority = assertThrows(Start.Refused.class,
                () -> start(settings(Map.of("ZOUMADI_TLS_CA", "/no/such/ca.pem"))).connect(() -> { }, () -> { }));
        assertTrue(authority.getMessage().startsWith("ZOUMADI_TLS_CA: "), authority.getMessage());
    }

    @Test
    void theStartWaitsForAServerThatDoesNotAcceptConnectionsYetAndALostConnectionIsTold() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        Settings nobody = settings(Map.of("ZOUMADI_SERVER", "nats://127.0.0.1:" + closed));
        AtomicReference<Throwable> ended = new AtomicReference<>();
        Thread waiting = Thread.ofVirtual().start(() -> {
            try {
                start(nobody).connect(() -> { }, () -> { });
            } catch (Throwable e) {
                ended.set(e);
            }
        });
        long end = System.nanoTime() + WAIT.toNanos();
        while (!logged().contains("Waiting for the server to accept connections") && System.nanoTime() < end) {
            Thread.sleep(100);
        }
        assertTrue(logged().contains("Waiting for the server to accept connections"), logged());
        assertTrue(waiting.isAlive(), "it waits, and is not refused");
        waiting.interrupt();
        waiting.join(WAIT.toMillis());
        assertTrue(ended.get() instanceof InterruptedException, String.valueOf(ended.get()));

        CountDownLatch lost = new CountDownLatch(1);
        Connection connection = start(settings(Map.of())).connect(lost::countDown, () -> { });
        connection.close();
        assertTrue(lost.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the lost connection told");
    }

    private Start start(Settings settings) {
        return new Start(settings, new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8)));
    }

    private static Settings settings(Map<String, String> more) {
        Map<String, String> environment = new java.util.HashMap<>(Map.of("ZOUMADI_SERVER", server(),
                "ZOUMADI_REPLICAS", "1", "ZOUMADI_PARTS", "2"));
        environment.putAll(more);
        return Settings.from(environment);
    }

    private static String server() {
        return "nats://" + nats.getHost() + ":" + nats.getMappedPort(4222);
    }

    private static long records(JetStreamManagement jsm) throws Exception {
        return jsm.getStreamInfo("ENGINE").getStreamState().getMsgCount();
    }

    private String logged() {
        return logged.toString(StandardCharsets.UTF_8);
    }
}
