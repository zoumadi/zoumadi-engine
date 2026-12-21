// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.sun.net.httpserver.HttpServer;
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
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The status of a decision's span as the part processor gives it, on a real NATS server with spans on:
 * a command naming an instance whose record the engine cannot read makes the instance Faulted, and its decision's span
 * reaches the collector in error, with the decision's code.
 */
class DecisionSpanTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String FAULTED = "SYS_FOLD_UNPROCESSABLE";

    private static GenericContainer<?> nats;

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

    @Test
    void aDecisionThatMakesAnInstanceFaultedIsASpanInErrorAtTheCollector() throws Exception {
        List<byte[]> received = new CopyOnWriteArrayList<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        collector.createContext("/v1/traces", exchange -> {
            received.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();
        try (Connection real = connect(); Connection engine = connect()) {
            JetStreamManagement jsm = real.jetStreamManagement();
            // As the start makes them (Start.commandsStream, recordsStream, jobsStream), on one server.
            jsm.addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.*.*", "cmd.1.*.*.>")
                    .storageType(StorageType.Memory).discardPolicy(DiscardPolicy.New).build());
            jsm.addStream(StreamConfiguration.builder().name("PART_1").subjects("rec.1.>")
                    .storageType(StorageType.Memory).allowAtomicPublish(true).discardPolicy(DiscardPolicy.New).build());
            jsm.addStream(StreamConfiguration.builder().name("JOBS").subjects("job.>").storageType(StorageType.Memory)
                    .discardPolicy(DiscardPolicy.New).build());
            real.jetStream().publish("rec.1.inst.1-7-1.orders", "not json".getBytes(StandardCharsets.UTF_8));
            real.jetStream().publish("cmd.1.restrict.operator-1",
                    "{\"instance\":\"1-7-1\"}".getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream logged = new ByteArrayOutputStream();
            try (Signals signals = new Signals(new PrintStream(logged, true, StandardCharsets.UTF_8))) {
                signals.trace("http://127.0.0.1:" + collector.getAddress().getPort());
                PartProcessor processor = new PartProcessor(1, "n1", engine, signals, LIMITS, new Versions(), p -> { });
                processor.start();
                try {
                    await(() -> logged.toString(StandardCharsets.UTF_8).contains("\"Instance Faulted\""),
                            "the instance Faulted");
                } finally {
                    processor.stop();
                }
            }
            // Closing the signals sends what is left to the collector. The span's status, as OTLP writes it: its
            // message, the decision's code, then its code, ERROR.
            byte[] code = FAULTED.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream status = new ByteArrayOutputStream();
            status.write(0x12);
            status.write(code.length);
            status.write(code);
            status.write(0x18);
            status.write(2);
            assertTrue(received.stream().anyMatch(body -> contains(body, status.toByteArray())),
                    "a span in error with " + FAULTED + " among " + received.size() + " sent");
        } finally {
            collector.stop(0);
        }
    }

    private static Connection connect() throws Exception {
        return Nats.connect(new Options.Builder().server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222))
                .build());
    }

    private static boolean contains(byte[] body, byte[] part) {
        outer:
        for (int i = 0; i + part.length <= body.length; i++) {
            for (int k = 0; k < part.length; k++) if (body[i + k] != part[k]) continue outer;
            return true;
        }
        return false;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + WAIT + ": " + what);
            Thread.sleep(100);
        }
    }
}
