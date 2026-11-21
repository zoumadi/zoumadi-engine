// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.leadership;

import com.threeai.zoumadi.engine.part.Decision;
import com.threeai.zoumadi.engine.part.PartProcessor;
import com.threeai.zoumadi.engine.part.Refusals;
import com.threeai.zoumadi.engine.part.Versions;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.BrokerCodes;
import com.threeai.zoumadi.engine.start.Start;
import com.threeai.zoumadi.engine.time.TimeKeeper;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.api.ClusterInfo;

import java.io.IOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * The leadership module: learns which parts its server
 * leads from the streams' state alone. A part's leader notice and its processor giving it up are each a reason to read
 * that part's state again, the start and the client reporting dropped messages to read every part's. It starts a part
 * processor for each part its server leads with none running, and stops one when the state shows another leader; the
 * time keeper follows each part while its processor runs. A state that shows no leader changes nothing; a
 * read not answered is made again, and changes nothing until it is.
 */
public final class Leadership implements Runnable {

    /** The leader of a part's records, as its stream's state names it. */
    interface State {
        /** The name of the server that leads the part's records; null while none does, as during an election. */
        String leader(int part) throws IOException, JetStreamApiException;
    }

    /** A part's processor, as leadership starts and stops it. */
    interface Processor {
        void start();

        void stop();
    }

    /** Makes a part's processor, which runs {@code gaveUp} if it gives the part up. */
    interface Processors {
        Processor make(int part, Runnable gaveUp) throws IOException;
    }

    private static final Duration AGAIN = Duration.ofSeconds(1);
    private static final String NOTICES = "$JS.EVENT.ADVISORY.STREAM.LEADER_ELECTED.";

    private final String server;
    private final int parts;
    private final State state;
    private final Processors processors;
    private final Signals signals;
    private final IntConsumer follow;
    private final IntConsumer forget;
    private final Set<Integer> pending = new TreeSet<>();
    private final Set<Integer> refused = new HashSet<>();
    private final Map<Integer, Processor> running = new ConcurrentHashMap<>();
    private Connection connection;

    public Leadership(Connection connection, int parts, Decision.Limits limits, Signals signals, TimeKeeper timeKeeper,
                      Versions versions) throws IOException {
        this(connection.getServerInfo().getServerName(), parts, state(connection.jetStreamManagement(),
                        connection.getServerInfo().getServerName()),
                processors(connection, signals, limits, versions), signals, timeKeeper::follow, timeKeeper::forget);
        this.connection = connection;
    }

    Leadership(String server, int parts, State state, Processors processors, Signals signals, IntConsumer follow,
               IntConsumer forget) {
        this.server = server;
        this.parts = parts;
        this.state = state;
        this.processors = processors;
        this.signals = signals;
        this.follow = follow;
        this.forget = forget;
    }

    public void start() {
        Dispatcher notices = connection.createDispatcher(m -> notice(m.getSubject()));
        notices.subscribe(NOTICES + "*");
        readAll();
        Thread.ofPlatform().name("leadership").start(this);
    }

    /** The client dropped messages, a leader notice perhaps among them: every part's state is read again. */
    public void dropped() {
        signals.log("WARN", "The client dropped messages", null, Map.of());
        readAll();
    }

    /** A leader notice: one for a part's records is a reason to read that part's state again; any other is none. */
    void notice(String subject) {
        String stream = subject.substring(subject.lastIndexOf('.') + 1);
        int part;
        try {
            part = Integer.parseInt(stream.substring(stream.indexOf('_') + 1));
        } catch (NumberFormatException e) {
            return;
        }
        if (part >= 1 && part <= parts && Start.records(part).equals(stream)) readAgain(Set.of(part));
    }

    void readAll() {
        Set<Integer> all = new HashSet<>();
        for (int part = 1; part <= parts; part++) all.add(part);
        readAgain(all);
    }

    synchronized void readAgain(Set<Integer> some) {
        pending.addAll(some);
        notifyAll();
    }

    @Override
    public void run() {
        try {
            while (true) {
                waitForReasons();
                Set<Integer> unanswered = readPending();
                if (!unanswered.isEmpty()) {
                    Thread.sleep(AGAIN);
                    readAgain(unanswered);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized void waitForReasons() throws InterruptedException {
        while (pending.isEmpty()) wait();
    }

    /** Reads the state of each part with a reason to; returns the parts whose read was not answered. */
    Set<Integer> readPending() {
        Set<Integer> some;
        synchronized (this) {
            some = new TreeSet<>(pending);
            pending.clear();
        }
        Set<Integer> unanswered = new TreeSet<>();
        for (int part : some) {
            if (!read(part)) unanswered.add(part);
        }
        return unanswered;
    }

    /** Reads one part's state and acts on it; false when the read, or a processor's making, was not answered. */
    private boolean read(int part) {
        String leader;
        try {
            leader = state.leader(part);
        } catch (JetStreamApiException e) {
            // A refusal is logged once while the read is made again; JetStream that cannot answer yet is waited for.
            int code = e.getApiErrorCode();
            if (!BrokerCodes.notYet(code) && refused.add(part)) {
                signals.error("A read the broker refused", Refusals.ofRead(code),
                        Map.of("part", part, "broker", code + " " + e.getErrorDescription()));
            }
            return false;
        } catch (IOException e) {
            return false;
        }
        refused.remove(part);
        if (leader == null) return true;
        Processor processor = running.get(part);
        if (server.equals(leader) && processor == null) {
            AtomicReference<Processor> made = new AtomicReference<>();
            try {
                made.set(processors.make(part, () -> gaveUp(part, made.get())));
            } catch (IOException e) {
                return false;
            }
            running.put(part, made.get());
            signals.claimed(part, true);
            follow.accept(part);
            made.get().start();
        } else if (!server.equals(leader) && processor != null) {
            running.remove(part, processor);
            processor.stop();
            signals.claimed(part, false);
            forget.accept(part);
            signals.info("Part given up", Map.of("part", part, "leader", leader));
        }
        return true;
    }

    private void gaveUp(int part, Processor processor) {
        if (running.remove(part, processor)) {
            signals.claimed(part, false);
            forget.accept(part);
        }
        readAgain(Set.of(part));
    }

    private static State state(JetStreamManagement management, String server) {
        return part -> {
            ClusterInfo cluster = management.getStreamInfo(Start.records(part)).getClusterInfo();
            // A server outside a cluster leads every stream it holds.
            return cluster == null ? server : cluster.getLeader();
        };
    }

    private static Processors processors(Connection connection, Signals signals, Decision.Limits limits,
                                         Versions versions) {
        String server = connection.getServerInfo().getServerName();
        return (part, gaveUp) -> {
            PartProcessor processor = new PartProcessor(part, server, connection, signals, limits, versions,
                    given -> gaveUp.run());
            return new Processor() {
                @Override
                public void start() {
                    processor.start();
                }

                @Override
                public void stop() {
                    processor.stop();
                }
            };
        };
    }
}
