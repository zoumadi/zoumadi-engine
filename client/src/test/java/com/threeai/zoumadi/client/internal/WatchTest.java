// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

import io.nats.client.Connection;
import io.nats.client.JetStreamManagement;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The libraries' watch of one key on a part's records, on a real NATS server: a record already written comes at once,
 * and one written while it watches comes when it is written,
 * even after a round that brought nothing; with none within the wait it brings nothing, and it leaves no reader behind.
 * A part whose records the broker does not hold answers no watch.
 */
class WatchTest {

    private static GenericContainer<?> nats;

    private Connection connection;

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
    void records() throws Exception {
        connection = Nats.connect(new Options.Builder()
                .server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222)).build());
        JetStreamManagement jsm = connection.jetStreamManagement();
        for (String name : jsm.getStreamNames()) jsm.deleteStream(name);
        jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>").storageType(StorageType.Memory)
                .build());
    }

    @AfterEach
    void close() throws Exception {
        connection.close();
    }

    @Test
    void aRecordAlreadyWrittenComesAtOnceAndTheLastOneUnderItsKey() throws Exception {
        write("rec.1.out.caller-1.1", "first");
        write("rec.1.out.caller-1.1", "second");
        Optional<byte[]> got = Watch.last(connection, 1, "rec.1.out.caller-1.1", Duration.ofSeconds(5));
        assertArrayEquals("second".getBytes(StandardCharsets.UTF_8), got.orElseThrow());
        assertEquals(0, readers(), "the watch leaves no reader behind");
    }

    @Test
    void aRecordWrittenWhileItWatchesComesWhenItIsWrittenEvenAfterARoundThatBroughtNothing() throws Exception {
        CompletableFuture<Optional<byte[]>> watching = CompletableFuture.supplyAsync(() -> {
            try {
                return Watch.last(connection, 1, "rec.1.out.caller-1.2", Watch.ROUND.multipliedBy(3));
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(Watch.ROUND.plusSeconds(1).toMillis());
        write("rec.1.out.caller-1.2", "decided");
        assertArrayEquals("decided".getBytes(StandardCharsets.UTF_8),
                watching.get(Watch.ROUND.multipliedBy(3).toSeconds(), TimeUnit.SECONDS).orElseThrow());
    }

    @Test
    void withNoRecordWithinTheWaitItBringsNothingAndLeavesNoReader() throws Exception {
        assertTrue(Watch.last(connection, 1, "rec.1.out.caller-1.3", Duration.ofSeconds(1)).isEmpty());
        assertEquals(0, readers());
    }

    @Test
    void aPartWhoseRecordsTheBrokerDoesNotHoldAnswersNoWatch() {
        IOException none = assertThrows(IOException.class,
                () -> Watch.last(connection, 2, "rec.2.out.caller-1.1", Duration.ofSeconds(2)));
        assertEquals("no watch of rec.2.out.caller-1.1 was answered", none.getMessage());
    }

    private void write(String key, String body) throws Exception {
        connection.jetStream().publish(key, body.getBytes(StandardCharsets.UTF_8));
    }

    private long readers() throws Exception {
        return connection.jetStreamManagement().getConsumerNames("PART_1").size();
    }
}
