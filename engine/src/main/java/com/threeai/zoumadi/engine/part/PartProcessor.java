// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.BrokerCodes;
import com.threeai.zoumadi.engine.start.Start;
import io.nats.client.Connection;
import io.nats.client.ConsumeOptions;
import io.nats.client.ConsumerContext;
import io.nats.client.FetchConsumeOptions;
import io.nats.client.FetchConsumer;
import io.nats.client.IterableConsumer;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamStatusCheckedException;
import io.nats.client.Message;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The part processor of one part. It takes the part with a head that names its engine, then
 * decides the part's commands one at a time, in order, from the one after the head's last decided, and writes each
 * decision's records and the head as one atomic batch, conditional on the head being the one it last wrote. Only that
 * condition gives the part up: another processor took it, and this one writes nothing more. A write the broker refuses
 * otherwise, for lack of room among them, is written again, and the part does not go on meanwhile; one refused because
 * of its record makes the command's instance Faulted. A write whose answer is lost makes it read the head.
 */
public final class PartProcessor implements Runnable {

    private static final String EXPECTED = "Nats-Expected-Last-Subject-Sequence";
    private static final String BATCH_ID = "Nats-Batch-Id";
    private static final String BATCH_SEQUENCE = "Nats-Batch-Sequence";
    private static final String BATCH_COMMIT = "Nats-Batch-Commit";
    private static final String MESSAGE_ID = "Nats-Msg-Id";
    // The broker takes no more than 1,000 records in one batch.
    private static final int BATCH_RECORDS = 1000;
    private static final Duration ANSWER = Duration.ofSeconds(10);
    // The pause before a read or a write is made again.
    static final Duration AGAIN = Duration.ofMillis(500);
    private static final Duration READER_IDLE = Duration.ofMinutes(1);
    private static final Duration FETCH_WAIT = Duration.ofSeconds(5);
    private static final int FETCH_COMMANDS = 100;
    // The waiting with no command that makes the processor check its reader of the commands, and how long one ask of
    // that reader's subscription lasts.
    private static final Duration QUIET = Duration.ofSeconds(5);
    private static final Duration ASK = Duration.ofSeconds(30);

    private final int part;
    private final String engine;
    private final Connection connection;
    private final JetStream jetStream;
    private final JetStreamManagement management;
    private final Signals signals;
    private final Consumer<PartProcessor> gaveUp;
    private final Decision.Limits limits;
    private final Versions versions;
    /** The machine's clock, read only for a decision that asks its moment. */
    private final Clock clock = Clock.systemUTC();
    private final String head;
    private volatile boolean stopping;
    private Thread thread;
    private Head current;
    private long currentPosition;

    /** @param versions the workflow versions the engine has read, which its part processors share */
    public PartProcessor(int part, String engine, Connection connection, Signals signals, Decision.Limits limits,
                         Versions versions, Consumer<PartProcessor> gaveUp) throws java.io.IOException {
        this.part = part;
        this.engine = engine;
        this.connection = connection;
        this.jetStream = connection.jetStream();
        this.management = connection.jetStreamManagement();
        this.signals = signals;
        this.gaveUp = gaveUp;
        this.limits = limits;
        this.versions = versions;
        this.head = "rec." + part + ".head";
    }

    public int part() {
        return part;
    }

    public void start() {
        thread = Thread.ofPlatform().name("part-" + part).start(this);
    }

    /** Stops the processor; leadership calls it when the state shows another server leads the part. */
    public void stop() {
        stopping = true;
        if (thread != null) thread.interrupt();
    }

    @Override
    public void run() {
        String error = null;
        try {
            if (takeOver() && rewrite()) decide();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            error = e.toString();
        } finally {
            if (!stopping) {
                if (error == null) signals.info("Part given up", Map.of("part", part));
                else signals.error("Part given up", "SYS_INTERNAL_ERROR",
                        Map.of("part", part, "reason", Signals.unquoted(error)));
                gaveUp.accept(this);
            }
        }
    }

    private boolean takeOver() throws Exception {
        Positioned before = readHead();
        Head taking = before.head().takenBy(engine);
        Message write = NatsMessage.builder().subject(head).data(taking.json())
                .headers(new Headers().put(EXPECTED, Long.toString(before.position()))).build();
        PublishAck ack = null;
        boolean told = false;
        while (ack == null) {
            if (stopping) return false;
            try {
                ack = jetStream.publish(write);
            } catch (JetStreamApiException e) {
                Refusals.Refusal refusal = Refusals.ofWrite(Refusals.Room.RECORDS, e.getApiErrorCode(),
                        e.getErrorDescription());
                // Another processor wrote the head since it was read; it holds the part.
                if (refusal.what() == Refusals.What.TAKEN) return false;
                // Any other refusal is met by writing the head again.
                told = refusedWrite(signals, part, refusal, e, told);
                Thread.sleep(AGAIN.toMillis());
            } catch (java.io.IOException e) {
                // The answer is lost: whether the head was stored is not known, so the part is given up.
                return false;
            }
        }
        current = taking.at(ack.getSeqno());
        currentPosition = ack.getSeqno();
        signals.tookOver();
        signals.info("Part taken", Map.of("part", part, "takeover", current.takeover(), "decided", current.decided()));
        return true;
    }

    /**
     * Writes every Waiting job of the part to its channel again, after the takeover and before the first command,
     * each under the decision that made it Waiting: a job whose message the stopped holder never
     * wrote reaches its workers, and the broker drops a repeat inside the channels' duplicate window. A reader of the
     * latest value of each job and of the head gives the head last, and the read ends with it; a head before this
     * takeover is a reader made on a server that has not yet stored every record before it, so the jobs are read again
     * from a new reader, and a head after it is another processor's takeover, which gives the part up. False once the
     * part is given up or the processor is stopping.
     */
    private boolean rewrite() throws Exception {
        boolean told = false;
        // Where the furthest record any reader brought lies: a new reader brings again what an earlier one brought.
        long furthest = 0;
        for (int round = 1; !stopping; round++) {
            String name = "jobs" + part + "-" + engine + "-" + current.takeover() + "-" + round;
            ConsumerContext reader;
            try {
                management.addOrUpdateConsumer(Start.records(part), ConsumerConfiguration.builder().name(name)
                        .filterSubjects("rec." + part + ".job.>", head).deliverPolicy(DeliverPolicy.LastPerSubject)
                        .ackPolicy(AckPolicy.None).numReplicas(1).memStorage(true).inactiveThreshold(READER_IDLE)
                        .build());
                reader = jetStream.getConsumerContext(Start.records(part), name);
            } catch (java.io.IOException e) {
                Thread.sleep(AGAIN.toMillis());
                continue;
            } catch (JetStreamApiException e) {
                // As for the reader of the commands: asked for again, and logged once until a read brings a record no
                // read before it brought.
                told = refusedRead(e, told);
                Thread.sleep(AGAIN.toMillis());
                continue;
            }
            FetchConsumeOptions ask = FetchConsumeOptions.builder().max(askBytes(), FETCH_COMMANDS)
                    .expiresIn(FETCH_WAIT.toMillis()).build();
            long headAt = 0;
            int written = 0;
            try {
                reading:
                for (long pending = -1; pending != 0 && !stopping; ) {
                    boolean brought = false;
                    try (FetchConsumer fetched = reader.fetch(ask)) {
                        for (Message m = fetched.nextMessage(); m != null; m = fetched.nextMessage()) {
                            brought = true;
                            // A record no read before brought: a refusal after it is logged again.
                            long at = m.metaData().streamSequence();
                            if (at > furthest) {
                                furthest = at;
                                told = false;
                            }
                            pending = m.metaData().pendingCount();
                            if (m.getSubject().equals(head)) {
                                // The head is the newest record, and comes last: every job is read, and the read
                                // does not wait out its fetch for more.
                                headAt = m.metaData().streamSequence();
                                break reading;
                            }
                            // A record not in its form is left: its instance is Faulted when a command names it.
                            Job job = Job.read(m.getSubject(), m.getData());
                            if (job != null && job.state().equals("WAITING")) {
                                if (!toChannel(JobMessage.of(part, job, m.getData()), Map.of())) return false;
                                written++;
                            }
                        }
                    }
                    if (!brought) break;
                }
            } catch (JetStreamApiException e) {
                // Logged as a refused making is, and a new reader is made after the pause below.
                told = refusedRead(e, told);
            } catch (java.io.IOException | JetStreamStatusCheckedException e) {
                // The reader no longer reads; a new one is made after the pause below.
            }
            if (headAt > currentPosition) return false;
            if (headAt == currentPosition) {
                signals.info("Waiting jobs written again", Map.of("part", part, "jobs", written));
                return true;
            }
            Thread.sleep(AGAIN.toMillis());
        }
        return false;
    }

    /**
     * Reads the part's commands in order and decides each. The processor makes its own reader of the commands, from
     * the one after its head's last decided, and reads it on one subscription, which asks for what it can hold as the
     * processor decides. Five seconds of waiting that bring nothing while the reader is gone, or while a command
     * follows
     * the head's last decided, are a reader that no longer reads, and a command brought past one still there after the
     * head is a reader that passed it by; the processor makes a new one from the place its head names. The engine
     * removes no broker object: a reader the processor no longer reads is removed by the broker once it has been idle
     * for {@link #READER_IDLE}.
     */
    private void decide() throws Exception {
        Told refused = new Told();
        for (int round = 1; !stopping; round++) {
            String name = "part" + part + "-" + engine + "-" + current.takeover() + "-" + round;
            ConsumerContext reader;
            try {
                management.addOrUpdateConsumer(Start.commands(part), ConsumerConfiguration.builder().name(name)
                        .filterSubject("cmd." + part + ".>").deliverPolicy(DeliverPolicy.ByStartSequence)
                        .startSequence(current.decided() + 1).ackPolicy(AckPolicy.None).numReplicas(1)
                        .memStorage(true).inactiveThreshold(READER_IDLE).build());
                reader = jetStream.getConsumerContext(Start.commands(part), name);
            } catch (java.io.IOException e) {
                // Not answered, as while the commands elect a new leader; asked again.
                Thread.sleep(AGAIN.toMillis());
                continue;
            } catch (JetStreamApiException e) {
                // The reader is asked for again, and the part goes on once the broker makes it; a refusal is logged
                // once, but while JetStream cannot answer yet, as while the commands elect a new leader.
                refused.logged = refusedRead(e, refused.logged);
                Thread.sleep(AGAIN.toMillis());
                continue;
            }
            signals.info("Reading commands", Map.of("part", part, "from", current.decided() + 1));
            if (!read(reader, refused)) return;
        }
    }

    /** Decides what the reader brings; false once the part is given up, true when the reader must be made again. */
    private boolean read(ConsumerContext reader, Told refused) throws Exception {
        // One subscription for as long as the reader is kept: a command the broker gives as one of its asks ends still
        // reaches it, where a read that closed its own when its wait ran out would lose it for good.
        ConsumeOptions ask = ConsumeOptions.builder().batchBytes(askBytes()).expiresIn(ASK.toMillis()).build();
        try (IterableConsumer commands = reader.iterate(ask)) {
            long waiting = System.nanoTime();
            while (!stopping) {
                long left = QUIET.toNanos() - (System.nanoTime() - waiting);
                Message command = left > 0 ? commands.nextMessage(Duration.ofNanos(left)) : null;
                if (command == null) {
                    // The end of one of the subscription's asks brings nothing too, while commands are there: only
                    // five seconds of waiting that bring nothing make the processor check its reader.
                    if (left > 0) continue;
                    if (follows(refused)) return true;
                    waiting = System.nanoTime();
                    continue;
                }
                long position = command.metaData().streamSequence();
                if (position <= current.decided()) continue;
                if (position > current.decided() + 1 && passedBy(position)) return true;
                // A command to decide: a refusal after it is logged again. A command the reader brings again, after a
                // refusal of the check it makes, is not one.
                refused.logged = false;
                long started = System.nanoTime();
                Kind kind = Channel.of(command.getSubject()).kind();
                Headers headers = command.getHeaders();
                // The decision's span, in the command's trace, which its jobs and go on carry on.
                try (Signals.Decided span = signals.deciding(part, kind == null ? "other" : kind.token,
                        headers == null ? null : headers.getFirst("traceparent"),
                        headers == null ? null : headers.getFirst("tracestate"))) {
                    Found found = found(Decide.needs(part, command.getSubject(), command.getData(), limits));
                    Decision decision = Decide.of(part, position, command.getSubject(), command.getData(), current,
                            limits, found, versions);
                    // A decision that needs more than it was given names it, and is made again once it is read.
                    while (decision.more() != null) {
                        found = found.with(found(decision.more()));
                        decision = Decide.of(part, position, command.getSubject(), command.getData(), current,
                                limits, found, versions);
                    }
                    for (Decision.GoOn goOn : decision.goOns()) {
                        if (!toCommands(goOn, span.carried())) return false;
                    }
                    Written written = write(decision);
                    if (written == Written.UNWRITABLE) {
                        // Refused for good because of a record: an error the engine did not foresee.
                        decision = Decide.unwritable(part, position, command.getSubject(), current, limits, found);
                        written = write(decision);
                    }
                    if (written != Written.STORED || !toChannels(decision.messages(), span.carried())) return false;
                    span.result(decision.code());
                    signal(signals, part, command.getSubject(), decision, started);
                }
                // The time a decision takes is the processor's, not the reader's waiting.
                waiting = System.nanoTime();
            }
        } catch (JetStreamApiException e) {
            // The subscription, or the read of the command it passed by, refused: logged once, and the reader is made
            // again after a pause, as when its making is refused.
            refused.logged = refusedRead(e, refused.logged);
            Thread.sleep(AGAIN.toMillis());
            return true;
        } catch (java.io.IOException | JetStreamStatusCheckedException e) {
            // Not answered, or an ask of the subscription ended with the broker's status: the reader is made again
            // after a pause.
            Thread.sleep(AGAIN.toMillis());
            return true;
        }
        return false;
    }

    /**
     * Whether a command follows the head's last decided, after five seconds in which the reader brought none: the head,
     * not the reader, says where the part is. Such a command, which the commands' leader answers for, makes a reader
     * that no longer reads: its server stopped, or it was made on a server about to be counted gone. A read not
     * answered or refused, but for "no message found", makes the reader again too; a refusal is logged once, until the
     * reader brings a command to decide or this check finds none.
     */
    private boolean follows(Told refused) {
        try {
            management.getNextMessage(Start.commands(part), current.decided() + 1, "cmd." + part + ".>");
            return true;
        } catch (JetStreamApiException e) {
            if (e.getApiErrorCode() == BrokerCodes.NO_MESSAGE_FOUND) {
                refused.logged = false;
                return false;
            }
            refused.logged = refusedRead(e, refused.logged);
            return true;
        } catch (java.io.IOException e) {
            return true;
        }
    }

    /**
     * Whether the reader passed by a command before the one it brought at {@code position}: the first command after the
     * head's last decided lies before it. The reader asks for no acknowledgement, so the broker does not give a command
     * lost on its way again; a new reader from the head brings it. None before it means an outside service removed the
     * commands between, and the one brought is decided.
     */
    private boolean passedBy(long position) throws java.io.IOException, JetStreamApiException {
        long first = management.getNextMessage(Start.commands(part), current.decided() + 1, "cmd." + part + ".>")
                .getSeq();
        if (first >= position) return false;
        signals.log("WARN", "A command the reader passed by", null,
                Map.of("part", part, "position", first, "brought", position));
        return true;
    }

    /**
     * The signals of a command decided and stored: its kind and result, the time it took, the jobs
     * it issued, what a carried out command did to its job, the incidents and Faulted instances it raised, and a load
     * decided. A takeover writes its part's Waiting jobs again without a decision, and counts none of them issued.
     */
    static void signal(Signals signals, int part, String subject, Decision decision, long started) {
        Channel channel = Channel.of(subject);
        Kind kind = channel.kind();
        String token = kind == null ? "other" : kind.token;
        signals.decided(part, token, decision.code(), Duration.ofNanos(System.nanoTime() - started));
        if (decision.code() == null) for (String type : decision.issued()) signals.jobIssued(type);
        if (decision.code() == null && kind != null) {
            switch (kind) {
                case TAKE -> signals.jobTaken(channel.name());
                case WORKING -> signals.jobReport(channel.name(), "still working");
                case DONE -> signals.jobReport(channel.name(), "done");
                case FAILURE -> signals.jobReport(channel.name(), "failure");
                case ERROR -> signals.jobReport(channel.name(), "business error");
                case WAIT_PASSED, BOUND_PASSED -> {
                    // The time keeper's channel names no type: the job's record, which the decision changed, does.
                    String type = jobType(decision);
                    if (type != null) signals.boundPassed(type, kind == Kind.WAIT_PASSED ? "wait time" : "work bound");
                }
                default -> {
                }
            }
        }
        for (Decision.Raised raised : decision.raised()) {
            if (raised.faulted()) signals.faulted(part, token, raised.workflow(), raised.instance());
            else signals.incident(part, token, raised.code(), raised.type(), raised.workflow(), raised.instance());
        }
        if (kind == Kind.LOAD) signals.loadDecided(part, decision.code());
    }

    /** The type of the job whose record the decision writes, or null when it writes none. */
    private static String jobType(Decision decision) {
        for (Record record : decision.records()) {
            String[] tokens = record.subject().split("\\.");
            if (tokens.length > 5 && tokens[2].equals("job")) {
                return String.join(".", java.util.Arrays.copyOfRange(tokens, 5, tokens.length));
            }
        }
        return null;
    }

    /** Reads what the decision of a command names, by identity and from the leader. */
    private Found found(Needs needs) throws InterruptedException {
        return Reads.found(part, needs, versions, this::last, clock);
    }

    /**
     * The last record under {@code subjects} in the records of part {@code of}, or null when there is none. A read not
     * answered or refused is made again, and the part does not go on until it is answered; a refusal is logged once.
     * The log names no subject, which may name an instance.
     */
    private Found.Read last(int of, String subjects) throws InterruptedException {
        boolean told = false;
        while (true) {
            try {
                MessageInfo found = management.getLastMessage(Start.records(of), subjects);
                return new Found.Read(found.getSubject(), found.getData());
            } catch (JetStreamApiException e) {
                if (e.getApiErrorCode() == BrokerCodes.NO_MESSAGE_FOUND) return null;
                told = refusedRead(e, told);
            } catch (java.io.IOException e) {
                // Not answered; asked again.
            }
            Thread.sleep(AGAIN.toMillis());
        }
    }

    /** What became of a decision's write. */
    private enum Written {
        STORED, TAKEN, UNWRITABLE, STOPPING
    }

    /**
     * Writes the decision as one atomic batch, conditional on the head this processor last wrote. A
     * refusal by the head's condition means another processor took the part; one because of a record leaves the
     * decision unwritable; any other, no room among them, is written again after a pause, logged and counted once, and
     * the part does not go on meanwhile. A write whose answer is lost makes the processor read the
     * head: the head the write would have made means it was stored, the head it was conditional on that it was not.
     */
    private Written write(Decision decision) throws Exception {
        boolean told = false;
        while (!stopping) {
            try {
                PublishAck ack = batch(decision.records(), currentPosition);
                current = decision.head();
                currentPosition = ack.getSeqno();
                return Written.STORED;
            } catch (JetStreamApiException e) {
                Refusals.Refusal refusal = Refusals.ofWrite(Refusals.Room.RECORDS, e.getApiErrorCode(),
                        e.getErrorDescription());
                if (refusal.what() == Refusals.What.TAKEN) return Written.TAKEN;
                told = refusedWrite(signals, part, refusal, e, told);
                if (refusal.what() == Refusals.What.FAULT) return Written.UNWRITABLE;
            } catch (java.io.IOException | java.util.concurrent.TimeoutException e) {
                // The answer is lost; the head says whether the write was stored.
                Positioned found = readHead();
                if (found.head().equals(decision.head())) {
                    current = found.head();
                    currentPosition = found.position();
                    return Written.STORED;
                }
                if (found.position() != currentPosition) return Written.TAKEN;
            }
            Thread.sleep(AGAIN.toMillis());
        }
        return Written.STOPPING;
    }

    /** Logs and counts a refused write once, while it is written again; true once told. */
    static boolean refusedWrite(Signals signals, int part, Refusals.Refusal refusal, JetStreamApiException e,
                                boolean told) {
        if (told) return true;
        signals.refused(refusal.code());
        signals.error("A write the broker refused", refusal.code(),
                Map.of("part", part, "broker", e.getApiErrorCode() + " " + e.getErrorDescription()));
        return true;
    }

    /**
     * Logs a refused read once, while it is made again; JetStream that cannot answer yet
     * ({@link BrokerCodes#notYet}) is waited for, as while a stream elects a new leader. A read is not counted among
     * the
     * write refusals. True once told.
     */
    private boolean refusedRead(JetStreamApiException e, boolean told) {
        if (told || BrokerCodes.notYet(e.getApiErrorCode())) return told;
        signals.error("A read the broker refused", Refusals.ofRead(e.getApiErrorCode()),
                Map.of("part", part, "broker", e.getApiErrorCode() + " " + e.getErrorDescription()));
        return true;
    }

    /**
     * Writes each job the decision made Waiting to the channel of its type, once the decision is stored and before the
     * next command. A write not answered or refused is made again, and the part does not go on until
     * it is stored, as when the job channels have no room; the broker drops a repeat inside the channels'
     * duplicate window. False once the processor is stopping.
     */
    private boolean toChannels(List<JobMessage> messages, Map<String, String> trace) throws InterruptedException {
        for (JobMessage message : messages) {
            if (!toChannel(message, trace)) return false;
        }
        return true;
    }

    /** A job's message, with the W3C headers of the decision's trace when there is one. */
    private boolean toChannel(JobMessage message, Map<String, String> trace) throws InterruptedException {
        return store(NatsMessage.builder().subject(message.subject())
                .headers(traced(new Headers().put(MESSAGE_ID, message.id()), trace)).data(message.data()).build(),
                Refusals.Room.JOBS);
    }

    private static Headers traced(Headers headers, Map<String, String> trace) {
        trace.forEach(headers::put);
        return headers;
    }

    /**
     * Writes the go on a decision gives to the part's own commands, before the decision's records, under the identity
     * the decision gives it: an engine that takes the part over decides that command again and writes
     * the same go on, which the commands' duplicate window drops. Made again until it is stored, as when the commands
     * have no room; false once the processor is stopping.
     */
    private boolean toCommands(Decision.GoOn goOn, Map<String, String> trace) throws InterruptedException {
        ObjectNode body = Forms.JSON.createObjectNode().put("instance", goOn.instance()).put("revision", goOn.revision());
        if (goOn.below() != null) body.put("below", goOn.below());
        byte[] data = Forms.bytes(body);
        return store(NatsMessage.builder().subject("cmd." + part + ".go-on." + engine)
                .headers(traced(new Headers().put(MESSAGE_ID, goOn.id()), trace)).data(data).build(),
                Refusals.Room.COMMANDS);
    }

    /**
     * Writes a message to {@code room} until the broker stores it: a write not answered or refused is made again, under
     * the same identity, and the part does not go on until it is stored. False once the processor is stopping.
     */
    private boolean store(Message written, Refusals.Room room) throws InterruptedException {
        boolean told = false;
        while (!stopping) {
            try {
                jetStream.publish(written);
                return true;
            } catch (JetStreamApiException e) {
                // Logged and counted once; the log names no subject, which names a job or an instance.
                Refusals.Refusal refusal = Refusals.ofWrite(room, e.getApiErrorCode(), e.getErrorDescription());
                told = refusedWrite(signals, part, refusal, e, told);
            } catch (java.io.IOException e) {
                // Not answered; written again with the same identity.
            }
            Thread.sleep(AGAIN.toMillis());
        }
        return false;
    }

    private PublishAck batch(List<Record> records, long expectedHead) throws Exception {
        String id = UUID.randomUUID().toString();
        for (int k = 1; k <= records.size(); k++) {
            Record r = records.get(k - 1);
            boolean last = k == records.size();
            Headers headers = new Headers().put(BATCH_ID, id).put(BATCH_SEQUENCE, Integer.toString(k));
            if (last) headers.put(BATCH_COMMIT, "1").put(EXPECTED, Long.toString(expectedHead));
            Message m = NatsMessage.builder().subject(r.subject()).headers(headers).data(r.data()).build();
            if (!last) {
                connection.publish(m);
                continue;
            }
            Message answer = connection.request(m, ANSWER);
            if (answer == null) throw new java.util.concurrent.TimeoutException("the commit was not answered");
            return new PublishAck(answer);
        }
        throw new IllegalArgumentException("a decision writes at least the head");
    }

    /**
     * What a reader asks for and the processor has not yet decided, at most: room for the largest command the broker
     * can hold, its data and headers being at most the broker's largest message and its subject and acknowledgement
     * subject shorter, so that no command is too large to be read; and no more, so that the connection does not take in
     * more than it holds while the processor writes a decision.
     */
    private int askBytes() {
        return (int) Math.min(Integer.MAX_VALUE, 2 * limits.message());
    }

    /** The most a batch's headers add to one of its records: the commit's, with the largest sequence and position. */
    static int headerRoom() {
        return new Headers().put(BATCH_ID, new UUID(0, 0).toString()).put(BATCH_SEQUENCE, Integer.toString(BATCH_RECORDS))
                .put(BATCH_COMMIT, "1").put(EXPECTED, Long.toString(Long.MAX_VALUE)).serializedLength();
    }

    /** The part's head and its position, from the stream's leader; a read not answered or refused is made again. */
    private Positioned readHead() throws InterruptedException {
        boolean told = false;
        while (true) {
            try {
                MessageInfo last = management.getLastMessage(Start.records(part), head);
                return new Positioned(Head.parse(last.getData()), last.getSeq());
            } catch (JetStreamApiException e) {
                if (e.getApiErrorCode() == BrokerCodes.NO_MESSAGE_FOUND) return new Positioned(Head.NONE, 0);
                told = refusedRead(e, told);
            } catch (java.io.IOException e) {
                // Not answered; asked again.
            }
            Thread.sleep(AGAIN.toMillis());
        }
    }

    private record Positioned(Head head, long position) {
    }

    /**
     * Whether a refused read of the commands was logged since the reader last brought a command to decide or the check
     * of the commands last found none: it is logged once until then.
     */
    private static final class Told {
        private boolean logged;
    }
}
