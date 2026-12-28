// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.time;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.engine.part.Refusals;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.BrokerCodes;
import com.threeai.zoumadi.engine.start.Start;
import io.nats.client.ConsumeOptions;
import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.MessageConsumer;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.OrderedConsumerConfiguration;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The time keeper. For each part its engine holds, it
 * reads the latest value of each job and each time record and then each new one. When a job's wait time or work bound has
 * passed it writes a command to the part naming the job and the revision it read, and when a step's time has come one
 * naming the instance and the start of the step: once for each, and again only when the broker does not take it. It
 * changes no instance, no job and no time record; the part processor decides each command in its turn, and refuses one
 * whose job a later decision has changed or whose step has ended. With nothing due, it waits; while it owes a command it
 * looks at the clock once a minute, and does no other work.
 *
 * <p>One thread owns what it keeps; the readers only hand it what they read.
 */
public final class TimeKeeper implements Runnable {

    private static final Duration AGAIN = Duration.ofSeconds(1);
    private static final ObjectMapper JSON = new ObjectMapper();
    /**
     * The longest wait while a command is owed. A wait counts elapsed time, which a clock set forward does not shorten
     * and which stands still while the machine is suspended, so the clock is read again at least this often.
     */
    private static final Duration LOOK = Duration.ofMinutes(1);

    private final JetStream jetStream;
    private final String engine;
    private final Signals signals;
    private final Clock clock;
    private final long largest;
    private final Dues dues;
    private final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();
    private final Set<Integer> held = new HashSet<>();
    private final Map<Integer, MessageConsumer> readers = new HashMap<>();
    private final Map<Integer, Object> readings = new HashMap<>();
    /** The commands whose refusal is logged and counted: once for each, until the broker takes it. */
    private final Set<String> refused = new HashSet<>();
    /** The parts whose reader the broker refused to make: logged once, until it makes one. */
    private final Set<Integer> unread = new HashSet<>();

    /**
     * @param engine    the engine's name, which its commands' channels name as their sender
     * @param workBound the work bound of a job type
     * @param largest   the broker's largest message, which bounds what a reader asks for at once
     */
    public TimeKeeper(Connection connection, String engine, Function<String, Duration> workBound, long largest,
                      Signals signals, Clock clock) throws IOException {
        this.jetStream = connection.jetStream();
        this.engine = engine;
        this.signals = signals;
        this.clock = clock;
        this.largest = largest;
        this.dues = new Dues(workBound);
    }

    public void start() {
        Thread.ofPlatform().name("time-keeper").start(this);
    }

    /** Reads the jobs and the time records of {@code part}; leadership calls it when it starts the part's processor. */
    public void follow(int part) {
        events.add(() -> {
            held.add(part);
            read(part);
        });
    }

    /** Reads {@code part} no more and owes it nothing; leadership calls it when the processor stops. */
    public void forget(int part) {
        events.add(() -> {
            held.remove(part);
            readings.remove(part);
            MessageConsumer reader = readers.remove(part);
            if (reader != null) reader.stop();
            dues.forget(part);
            refused.removeIf(due -> due.startsWith(part + ":"));
            unread.remove(part);
        });
    }

    @Override
    public void run() {
        try {
            while (true) {
                Dues.Due due = dues.next();
                // A command already due is written before what the readers brought since; but once the broker does not
                // take one, what they brought comes first, or a part that takes none and is owed many, each written
                // again a moment later, would keep the thread from every other part.
                if (due != null && !due.at().isAfter(clock.instant())) {
                    if (!write(due)) {
                        for (Runnable event = events.poll(); event != null; event = events.poll()) event.run();
                    }
                    continue;
                }
                Runnable event = due == null ? events.take()
                        : events.poll(wait(Duration.between(clock.instant(), due.at())).toMillis(), TimeUnit.MILLISECONDS);
                if (event != null) event.run();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** How long the thread waits for a command due in {@code time}: until then, and a minute at most. */
    static Duration wait(Duration time) {
        return time.compareTo(LOOK) >= 0 ? LOOK : time;
    }

    /**
     * One reader of the part's jobs and time records, from the latest value of each, which the broker removes once it is idle. A reader
     * the broker does not make is asked for again, while the part is still held.
     */
    private void read(int part) {
        if (!held.contains(part) || readers.containsKey(part)) return;
        Object reading = new Object();
        readings.put(part, reading);
        try {
            MessageConsumer reader = jetStream.getStreamContext(Start.records(part))
                    .createOrderedConsumer(new OrderedConsumerConfiguration()
                            .filterSubjects("rec." + part + ".job.>", "rec." + part + ".time.>")
                            .deliverPolicy(DeliverPolicy.LastPerSubject))
                    .consume(ConsumeOptions.builder().batchBytes(2 * largest).build(), m -> {
                        Dues.Seen seen = dues.read(part, m.getSubject(), m.getData(), m.metaData().timestamp().toInstant());
                        // What a reader the part no longer has brought is left.
                        events.add(() -> {
                            if (readings.get(part) == reading) dues.seen(seen);
                        });
                    });
            readers.put(part, reader);
            unread.remove(part);
        } catch (IOException | JetStreamApiException e) {
            readings.remove(part);
            // A refusal is logged once, but while JetStream cannot answer yet.
            if (e instanceof JetStreamApiException refusal && !BrokerCodes.notYet(refusal.getApiErrorCode())
                    && unread.add(part)) {
                signals.error("A read the broker refused", Refusals.ofRead(refusal.getApiErrorCode()),
                        Map.of("part", part, "broker", refusal.getApiErrorCode() + " " + refusal.getErrorDescription()));
            }
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(AGAIN);
                    events.add(() -> read(part));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    /**
     * Writes the command to its part. One the broker does not take is written again a moment later; one the part
     * decides twice is refused the second time, since its job's revision has changed or its step has started or ended.
     *
     * @return whether the broker took it
     */
    private boolean write(Dues.Due due) {
        try {
            byte[] body = JSON.writeValueAsBytes(due.ofAStep()
                    ? JSON.createObjectNode().put("instance", due.of()).put("start", due.last())
                    : JSON.createObjectNode().put("job", due.of()).put("revision", due.last()));
            jetStream.publish("cmd." + due.part() + "." + due.kind() + "." + engine, body);
            dues.sent(due);
            refused.remove(key(due));
            return true;
        } catch (JetStreamApiException e) {
            // Logged and counted once for each command, with the code of the commands' room; the
            // log names no subject, which names a job.
            if (refused.add(key(due))) {
                String code = Refusals.ofWrite(Refusals.Room.COMMANDS, e.getApiErrorCode(), e.getErrorDescription())
                        .code();
                signals.refused(code);
                signals.error("A write the broker refused", code,
                        Map.of("part", due.part(), "broker", e.getApiErrorCode() + " " + e.getErrorDescription()));
            }
            dues.later(due, clock.instant().plus(AGAIN));
        } catch (IOException e) {
            // Not answered: written again a moment later.
            dues.later(due, clock.instant().plus(AGAIN));
        }
        return false;
    }

    /** A command of the time keeper: its part, the job and its revision or the instance and the start, and its kind. */
    private static String key(Dues.Due due) {
        return due.part() + ":" + due.of() + ":" + due.last() + ":" + due.kind();
    }
}
