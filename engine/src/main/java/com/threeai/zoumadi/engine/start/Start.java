// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import com.threeai.zoumadi.engine.part.Decision;
import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.AuthHandler;
import io.nats.client.AuthenticationException;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.ErrorListener;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfo;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;
import io.nats.client.support.Status;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Map;

/**
 * The start and settings module: connects to the server beside the engine, waiting while the server does not
 * yet accept connections and while its JetStream does not yet answer, and creates or checks the engine's broker
 * objects. A connection the server refuses stops the start; so does a broker object the engine cannot run with.
 * Once started, a lost connection stops the program: the client's own reconnecting is turned off, since a credential
 * the server ended may let it in again for a moment.
 */
public final class Start {

    /** Why the program does not start; its message names the setting or the broker object. */
    public static final class Refused extends Exception {
        public Refused(String why) {
            super(why);
        }
    }

    private static final Duration PAUSE = Duration.ofMillis(500);
    /** The release record's subject. */
    static final String RELEASE = "eng.release";
    private static final String EXPECTED = "Nats-Expected-Last-Subject-Sequence";

    private final Settings settings;
    private final Signals signals;

    public Start(Settings settings, Signals signals) {
        this.settings = settings;
        this.signals = signals;
    }

    /**
     * Limits whose largest record, a job in Incident, would not fit in the broker's largest message less a decision's
     * headers stop the start; the refusal names the limits. No limit is corrected.
     */
    public static void checkLimits(Decision.Limits limits) throws Refused {
        long largest = limits.largestRecord();
        if (largest > limits.record()) {
            throw new Refused(Settings.COMMAND_LIMIT + ", " + Settings.INSTANCE_LIMIT + ", "
                    + Settings.FAILURE_TEXT_LIMIT + ": a job in Incident with each of them full is " + largest
                    + " bytes, more than the " + limits.record() + " bytes the broker's largest message, "
                    + limits.message() + " bytes, leaves for a record");
        }
    }

    /** The stream of a part's records. */
    public static String records(int part) {
        return "PART_" + part;
    }

    /** The stream of a part's commands, with a room and a leader of its own; its duplicate window is the repeat window. */
    public static String commands(int part) {
        return "COMMANDS_" + part;
    }

    /** The stream of the job channels, one for every part, read by each job type's shared consumer. */
    public static String jobs() {
        return "JOBS";
    }

    /**
     * The limit on a line for a connection whose first line carries {@code credential}: its length and 1,024 bytes when
     * that is above {@code limit}, the client's own; otherwise {@code limit}.
     */
    static int controlLine(AuthHandler credential, int limit) {
        char[] jwt = credential == null ? null : credential.getJWT();
        return jwt == null ? limit : Math.max(limit, jwt.length + 1024);
    }

    /** Whether the server's error is its refusal of a line longer than its control line. */
    static boolean controlLineRefused(String error) {
        return error != null && error.toLowerCase(java.util.Locale.ROOT).contains("maximum control line exceeded");
    }

    /** The stream of the engine's own record, the release that last wrote the broker's records. */
    public static String engine() {
        return "ENGINE";
    }

    /**
     * The connection's options: to {@code server}, the server beside the engine, and to it alone, not made again by the
     * client. The client takes no other server the server names: it would try them in
     * turn, and a credential they all refuse would never be refused to the start.
     */
    static Options.Builder connectionOptions(String server) {
        return new Options.Builder().server(server).ignoreDiscoveredServers().maxReconnects(0)
                .connectionTimeout(Duration.ofSeconds(5)).inboxPrefix("_INBOX_engine");
    }

    /**
     * Connects and waits for JetStream. {@code lost} runs when the connection is lost after this returns;
     * {@code dropped} when the client reports messages it dropped.
     */
    public Connection connect(Runnable lost, Runnable dropped) throws Refused, InterruptedException {
        // The server's last error to the connection, by which a refusal of its first line is told from a server that
        // does not answer yet.
        java.util.concurrent.atomic.AtomicReference<String> serverError = new java.util.concurrent.atomic.AtomicReference<>();
        Options.Builder options = connectionOptions(settings.server())
                .connectionListener(listener(lost)).errorListener(new ErrorListener() {
                    @Override
                    public void slowConsumerDetected(Connection conn, io.nats.client.Consumer consumer) {
                        dropped.run();
                    }

                    @Override
                    public void heartbeatAlarm(Connection conn, JetStreamSubscription sub, long lastStreamSequence,
                                               long lastConsumerSequence) {
                        signals.reported("heartbeat alarm", "last stream position " + lastStreamSequence);
                    }

                    @Override
                    public void pullStatusWarning(Connection conn, JetStreamSubscription sub, Status status) {
                        signals.reported("pull status warning", status.toString());
                    }

                    @Override
                    public void pullStatusError(Connection conn, JetStreamSubscription sub, Status status) {
                        signals.reported("pull status error", status.toString());
                    }

                    @Override
                    public void exceptionOccurred(Connection conn, Exception exp) {
                        signals.reported("exception", exp.toString());
                    }

                    @Override
                    public void errorOccurred(Connection conn, String error) {
                        serverError.set(error);
                        signals.reported("error", error);
                    }
                });
        if (settings.credentials() != null) {
            // The client reads the file only while it connects, and takes a file it cannot read for a server that
            // does not answer; so the start reads it first.
            if (!java.nio.file.Files.isReadable(java.nio.file.Path.of(settings.credentials()))) {
                throw new Refused(Settings.CREDENTIALS + ": " + settings.credentials() + " cannot be read");
            }
            AuthHandler credential = Nats.credentials(settings.credentials());
            options.authHandler(credential);
            // The first line carries the credential, which grows with the parts its grant names.
            int line = controlLine(credential, Options.DEFAULT_MAX_CONTROL_LINE);
            if (line > Options.DEFAULT_MAX_CONTROL_LINE) options.maxControlLine(line);
        }
        if (settings.tlsCa() != null) options.sslContext(trusting(settings.tlsCa()));
        Connection connection = null;
        boolean told = false;
        while (connection == null) {
            try {
                connection = Nats.connect(options.build());
            } catch (AuthenticationException e) {
                throw new Refused("the server refused the connection: " + e.getMessage());
            } catch (IOException e) {
                if (cause(e, SSLException.class)) throw new Refused("the TLS connection failed: " + e.getMessage());
                if (controlLineRefused(serverError.get())) {
                    throw new Refused("the server refused the connection's first line, which carries the credential, "
                            + "as longer than its control line; set its max_control_line above that line");
                }
                if (!told) signals.info("Waiting for the server to accept connections", Map.of());
                told = true;
                Thread.sleep(PAUSE);
            }
        }
        awaitJetStream(connection);
        return connection;
    }

    private void awaitJetStream(Connection connection) throws Refused, InterruptedException {
        boolean told = false;
        while (true) {
            try {
                connection.jetStreamManagement().getAccountStatistics();
                return;
            } catch (JetStreamApiException e) {
                if (!waits(e.getApiErrorCode())) {
                    throw new Refused("the broker's JetStream refused: " + e.getApiErrorCode() + " " + e.getErrorDescription());
                }
            } catch (IOException e) {
                // No answer yet, as while a new cluster forms.
            }
            if (!told) signals.info("Waiting for the broker's JetStream", Map.of());
            told = true;
            Thread.sleep(PAUSE);
        }
    }

    /** Creates each broker object the engine relies on, or checks the one that exists. */
    public void brokerObjects(Connection connection) throws Refused, IOException, InterruptedException {
        JetStreamManagement jsm = connection.jetStreamManagement();
        for (int part = 1; part <= settings.parts(); part++) {
            ensure(jsm, commandsStream(settings, part));
            ensure(jsm, recordsStream(settings, part));
        }
        ensure(jsm, jobsStream(settings));
        ensure(jsm, engineStream(settings));
    }

    /**
     * A part's commands as the engine relies on them. Each channel names the command's kind and its sender, under
     * which its outcome is written, so a channel that names neither is not accepted.
     */
    static StreamConfiguration commandsStream(Settings settings, int part) {
        return StreamConfiguration.builder().name(commands(part)).subjects("cmd." + part + ".*.*", "cmd." + part + ".*.*.>")
                .storageType(StorageType.File).replicas(settings.replicas()).duplicateWindow(settings.repeatWindow())
                .discardPolicy(DiscardPolicy.New).maxBytes(settings.commandsRoom()).build();
    }

    /** A part's records as the engine relies on them. */
    static StreamConfiguration recordsStream(Settings settings, int part) {
        return StreamConfiguration.builder().name(records(part)).subjects("rec." + part + ".>")
                .storageType(StorageType.File).replicas(settings.replicas()).allowAtomicPublish(true)
                .discardPolicy(DiscardPolicy.New).maxBytes(settings.recordsRoom()).build();
    }

    /**
     * The job channels as the engine relies on them. Their duplicate window is the broker's own, two minutes, which
     * drops
     * a job written again inside it; the start does not compare it, since a repeat after it reaches a worker whose take
     * is refused.
     */
    static StreamConfiguration jobsStream(Settings settings) {
        return StreamConfiguration.builder().name(jobs()).subjects("job.>").storageType(StorageType.File)
                .replicas(settings.replicas()).discardPolicy(DiscardPolicy.New).maxBytes(settings.jobsRoom()).build();
    }

    /**
     * The update path, checked once the broker objects stand. The release record
     * names the release that last wrote the broker's records: with none, or one the engine's own follows on the path,
     * the engine writes its own, on the condition that the record is still the one it read, so that of two engines
     * starting together the second reads it again; with its own, it writes nothing; with any other, the start is
     * refused, naming both. An engine with no release of its own, run from its classes, does not start.
     */
    public void release(Connection connection, Release own) throws Refused, IOException, InterruptedException {
        if (own == null) throw new Refused("The engine has no release of its own: it runs from its JAR");
        JetStreamManagement jsm = connection.jetStreamManagement();
        JetStream jetStream = connection.jetStream();
        boolean told = false;
        while (true) {
            try {
                Release recorded = null;
                long at = 0;
                try {
                    MessageInfo last = jsm.getLastMessage(engine(), RELEASE);
                    recorded = Release.read(last.getData());
                    if (recorded == null) throw new Refused(RELEASE + ": the release record is not in its form");
                    at = last.getSeq();
                } catch (JetStreamApiException e) {
                    // No release record yet.
                    if (e.getApiErrorCode() != BrokerCodes.NO_MESSAGE_FOUND) throw e;
                }
                switch (own.after(recorded)) {
                    case SAME -> {
                        return;
                    }
                    case REFUSED -> throw new Refused(RELEASE + ": the broker's records were last written by release "
                            + recorded + ", which release " + own + " does not follow: an update goes to a newer patch "
                            + "of the same minor or to the next minor, and never back");
                    case WRITE -> {
                        try {
                            jetStream.publish(NatsMessage.builder().subject(RELEASE).data(Release.record(own))
                                    .headers(new Headers().put(EXPECTED, Long.toString(at))).build());
                            return;
                        } catch (JetStreamApiException e) {
                            // Another engine wrote the record since it was read; it is read again.
                            if (e.getApiErrorCode() != BrokerCodes.WRONG_LAST_SEQUENCE) throw e;
                            continue;
                        }
                    }
                }
            } catch (JetStreamApiException e) {
                if (!waits(e.getApiErrorCode())) {
                    throw new Refused(RELEASE + ": " + e.getApiErrorCode() + " " + e.getErrorDescription());
                }
            } catch (IOException e) {
                // Not answered.
            }
            if (!told) signals.info("Waiting for the broker's JetStream", Map.of("object", engine()));
            told = true;
            Thread.sleep(PAUSE);
        }
    }

    /** The engine's own record as the engine relies on it; the deployment sets no room for it. */
    static StreamConfiguration engineStream(Settings settings) {
        return StreamConfiguration.builder().name(engine()).subjects("eng.>").storageType(StorageType.File)
                .replicas(settings.replicas()).discardPolicy(DiscardPolicy.New).maxBytes(Settings.NO_ROOM).build();
    }

    /**
     * Whether the start waits on a refusal rather than stop: JetStream that cannot answer yet ({@link
     * BrokerCodes#notYet}), not yet available as while the servers of a cluster form, or a status the client gives
     * without the broker's code, as when no server answers yet. Every other refusal, those
     * of the 503 class with a broker code among them, lasts until the deployment acts, and stops the start with its
     * reason.
     */
    static boolean waits(int apiErrorCode) {
        return BrokerCodes.notYet(apiErrorCode);
    }

    /**
     * Creates the object or checks the one that exists. While JetStream does not answer, as while the servers of a new
     * cluster elect the leaders of their objects, it asks again: a start that is not answered is not refused.
     */
    private void ensure(JetStreamManagement jsm, StreamConfiguration wanted) throws Refused, InterruptedException {
        boolean told = false;
        while (true) {
            try {
                StreamInfo info;
                try {
                    info = jsm.getStreamInfo(wanted.getName());
                } catch (JetStreamApiException e) {
                    if (e.getApiErrorCode() != BrokerCodes.STREAM_NOT_FOUND) throw e;
                    try {
                        info = jsm.addStream(wanted);
                    } catch (JetStreamApiException created) {
                        if (created.getApiErrorCode() != BrokerCodes.STREAM_NAME_EXISTS) throw created;
                        // Another engine created it first; check the one it created.
                        info = jsm.getStreamInfo(wanted.getName());
                    }
                }
                check(wanted, info.getConfiguration());
                return;
            } catch (JetStreamApiException e) {
                if (!waits(e.getApiErrorCode())) {
                    throw new Refused(wanted.getName() + ": " + e.getApiErrorCode() + " " + e.getErrorDescription());
                }
            } catch (IOException e) {
                // Not answered.
            }
            if (!told) signals.info("Waiting for the broker's JetStream", Map.of("object", wanted.getName()));
            told = true;
            Thread.sleep(PAUSE);
        }
    }

    /**
     * Refuses a broker object the engine cannot run with: other copies; one that may lose or
     * remove a record before an outside service removes it, or answers a read from a copy rather than its leader;
     * records without atomic batches; commands with another duplicate window; another room; other channels.
     */
    static void check(StreamConfiguration wanted, StreamConfiguration found) throws Refused {
        String name = wanted.getName();
        if (found.getReplicas() != wanted.getReplicas()) {
            throw new Refused("SYS_REPLICATION_BELOW_MINIMUM " + name + " has " + found.getReplicas()
                    + " copies, the deployment set " + wanted.getReplicas());
        }
        // A full room refuses the new message; the default removes the oldest, which may not be decided yet.
        if (found.getDiscardPolicy() != wanted.getDiscardPolicy()) {
            throw new Refused(name + " has the discard policy " + found.getDiscardPolicy() + ", the engine needs "
                    + wanted.getDiscardPolicy());
        }
        // Every record stays until an outside service removes it.
        if (found.getStorageType() != StorageType.File) {
            throw new Refused(name + " keeps its records in memory, which a restart of its servers loses");
        }
        if (found.getRetentionPolicy() != RetentionPolicy.Limits) {
            throw new Refused(name + " has the retention " + found.getRetentionPolicy()
                    + ", which removes a record once it is read");
        }
        if (found.getMaxAge() != null && !found.getMaxAge().isZero()) {
            throw new Refused(name + " removes records older than " + found.getMaxAge());
        }
        if (found.getMaxMsgsPerSubject() > 0) {
            throw new Refused(name + " keeps " + found.getMaxMsgsPerSubject()
                    + " records per subject and removes the older ones");
        }
        if (found.getAllowMessageTtl()) {
            throw new Refused(name + " lets a write give its record a time to live");
        }
        if (found.getAllowRollup()) {
            throw new Refused(name + " lets a write remove records with a rollup");
        }
        // The engine reads from the leader; the client reads from any copy when the stream allows it.
        if (found.getAllowDirect()) {
            throw new Refused(name + " answers a read from a copy rather than from its leader (direct reads)");
        }
        if (wanted.getAllowAtomicPublish() && !found.getAllowAtomicPublish()) {
            throw new Refused(name + " does not allow atomic batches");
        }
        if (name.startsWith("COMMANDS_") && !found.getDuplicateWindow().equals(wanted.getDuplicateWindow())) {
            throw new Refused(name + " has the duplicate window " + found.getDuplicateWindow()
                    + ", the repeat window is " + wanted.getDuplicateWindow());
        }
        if (found.getMaxBytes() != wanted.getMaxBytes() || found.getMaxMsgs() != wanted.getMaxMsgs()) {
            throw new Refused(name + " has a room of " + room(found) + ", the deployment set " + room(wanted));
        }
        if (!found.getSubjects().equals(wanted.getSubjects())) {
            throw new Refused(name + " takes " + found.getSubjects() + ", the parts the deployment set need "
                    + wanted.getSubjects());
        }
    }

    private static String room(StreamConfiguration stream) {
        String bytes = stream.getMaxBytes() < 0 ? "none" : stream.getMaxBytes() + " bytes";
        return stream.getMaxMsgs() < 0 ? bytes : bytes + " and " + stream.getMaxMsgs() + " records";
    }

    private ConnectionListener listener(Runnable lost) {
        return (connection, event) -> {
            if (event == ConnectionListener.Events.DISCONNECTED || event == ConnectionListener.Events.CLOSED) {
                lost.run();
            }
        };
    }

    private static SSLContext trusting(String caFile) throws Refused {
        try (InputStream in = new FileInputStream(caFile)) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int k = 0;
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca-" + k++, certificate);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (Exception e) {
            throw new Refused(Settings.TLS_CA + ": " + e.getMessage());
        }
    }

    private static boolean cause(Throwable e, Class<? extends Throwable> kind) {
        for (Throwable t = e; t != null; t = t.getCause()) if (kind.isInstance(t)) return true;
        return false;
    }
}
