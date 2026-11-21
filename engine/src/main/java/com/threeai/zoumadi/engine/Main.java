// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine;

import com.threeai.zoumadi.engine.leadership.Leadership;
import com.threeai.zoumadi.engine.part.Decision;
import com.threeai.zoumadi.engine.part.Versions;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.Release;
import com.threeai.zoumadi.engine.start.Settings;
import com.threeai.zoumadi.engine.start.Start;
import com.threeai.zoumadi.engine.time.TimeKeeper;
import io.nats.client.Connection;

import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The engine program. It runs beside one NATS server and stops when its connection to that server is lost, so that
 * the image stops with it and the deployment's runtime starts both again.
 *
 * <p>Exit codes: 2 when the start is refused, 3 when the connection is lost.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Signals signals = new Signals(System.out);
        Settings settings;
        try {
            settings = Settings.from(System.getenv());
        } catch (Settings.Refused e) {
            signals.error("Start refused", null, Map.of("reason", e.getMessage()));
            System.exit(2);
            return;
        }
        try {
            signals.serve(settings.metricsPort());
        } catch (IOException e) {
            signals.error("Start refused", null, Map.of("reason", Settings.METRICS_PORT + ": the metrics endpoint "
                    + "cannot take port " + settings.metricsPort() + ": " + e.getMessage()));
            System.exit(2);
            return;
        }
        // Spans only when the deployment gives a collector's address.
        if (settings.spansAddress() != null) signals.trace(settings.spansAddress());
        signals.parts(settings.parts());

        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean stopping = new AtomicBoolean();
        AtomicReference<Leadership> leadership = new AtomicReference<>();
        Start start = new Start(settings, signals);
        Connection connection;
        Decision.Limits limits;
        try {
            connection = start.connect(() -> {
                if (started.get() && !stopping.get()) {
                    signals.error("Connection to its server lost, engine stopping", null, Map.of());
                    Runtime.getRuntime().halt(3);
                }
            }, () -> {
                Leadership l = leadership.get();
                if (l != null) l.dropped();
            });
            started.set(true);
            limits = Decision.Limits.of(settings.commandLimit(), settings.instanceLimit(), settings.failureTextLimit(),
                    settings.correlationKeyLimit(), connection.getServerInfo().getMaxPayload());
            Start.checkLimits(limits);
            start.brokerObjects(connection);
            start.release(connection, Release.own());
        } catch (Start.Refused e) {
            signals.error("Start refused", null, Map.of("reason", e.getMessage()));
            System.exit(2);
            return;
        }
        signals.engine(connection.getServerInfo().getServerName());
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopping.set(true);
            signals.info("Engine stopping", Map.of());
            try {
                connection.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            signals.close();
            stopped.countDown();
        }));
        TimeKeeper timeKeeper = new TimeKeeper(connection, connection.getServerInfo().getServerName(), settings::workBound,
                limits.message(), signals, Clock.systemUTC());
        timeKeeper.start();
        // The workflow versions the engine reads, kept once read, for all its part processors.
        leadership.set(new Leadership(connection, settings.parts(), limits, signals, timeKeeper, new Versions()));
        signals.info("Engine started", Map.of("parts", settings.parts(), "replicas", settings.replicas()));
        leadership.get().start();
        stopped.await();
    }
}
