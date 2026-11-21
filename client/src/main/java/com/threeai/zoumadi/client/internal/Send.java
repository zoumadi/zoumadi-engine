// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

import com.threeai.zoumadi.client.NotAccepted;
import com.threeai.zoumadi.client.NotKnown;
import io.nats.client.AuthHandler;
import io.nats.client.Connection;
import io.nats.client.ErrorListener;
import io.nats.client.JetStreamApiException;
import io.nats.client.Options;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.NatsMessage;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How the libraries send a command and which of its three answers it got: accepted, with its
 * position; not accepted, with the code that names why; or not known. Not part of the
 * libraries' API: the client and worker libraries share it, and it may change in any release.
 *
 * <p>The broker refuses a command its permissions do not allow by telling the connection, not by answering the
 * command, so the library listens for that on the connection, beside the program's own listener, which it keeps.
 */
public final class Send implements ErrorListener {

    // A full room: NATS' code of a store that failed for a stream's room, with its text, and a server's or an account's
    // storage, as the engine reads them (engine Refusals).
    private static final Pattern ROOM = Pattern.compile("maximum (bytes|messages) exceeded");
    private static final Set<Integer> STORAGE =
            Set.of(BrokerCodes.STORAGE_RESOURCES_EXCEEDED, BrokerCodes.INSUFFICIENT_RESOURCES);
    private static final Pattern VIOLATION = Pattern.compile("Permissions Violation for Publish to \"([^\"]+)\"");

    private final ErrorListener theirs;
    private final Map<String, Boolean> refused = new ConcurrentHashMap<>();

    private Send(ErrorListener theirs) {
        this.theirs = theirs;
    }

    /** The program's options, with the library listening beside the program's own listener. */
    public static Send listening(Options.Builder options) {
        return new Send(options.build().getErrorListener());
    }

    /**
     * {@code options} with this listener in the program's listener's place, the program's still hearing everything, and
     * the limit on a line fitted to the credential they carry: the connection's first line carries
     * the credential, and a grant grows with the parts it names.
     */
    public Options.Builder on(Options.Builder options) {
        Options built = options.build();
        Options.Builder fitted = new Options.Builder(built).errorListener(this);
        int line = controlLine(built.getAuthHandler(), built.getMaxControlLine());
        if (line > built.getMaxControlLine()) fitted.maxControlLine(line);
        return fitted;
    }

    /** The credential's length and 1,024 bytes, when that is above {@code limit}; otherwise {@code limit}. */
    static int controlLine(AuthHandler handler, int limit) {
        char[] jwt = handler == null ? null : handler.getJWT();
        return jwt == null ? limit : Math.max(limit, jwt.length + 1024);
    }

    /**
     * Sends {@code message} to the commands' room and returns the broker's answer.
     *
     * @throws NotAccepted when the broker did not store it, with the code that names why
     * @throws NotKnown    when its answer was lost
     */
    public PublishAck publish(Connection connection, NatsMessage message) throws NotAccepted, NotKnown {
        String subject = message.getSubject();
        refused.remove(subject);
        try {
            return connection.jetStream().publish(message);
        } catch (JetStreamApiException e) {
            throw new NotAccepted(code(e.getApiErrorCode(), e.getErrorDescription()), e);
        } catch (IOException e) {
            if (refused.remove(subject) != null) throw new NotAccepted("AUTH_PRINCIPAL_NOT_PERMITTED", e);
            // No responders: no room takes the command's channel, or none has a leader yet; nothing was stored.
            if (e.getMessage() != null && e.getMessage().contains("503")) {
                throw new NotAccepted("SYS_COMMAND_LOG_BROKER_REFUSAL_503", e);
            }
            throw new NotKnown(e);
        }
    }

    /** The code of the broker's refusal numbered {@code code} with {@code text}. */
    static String code(int code, String text) {
        if (STORAGE.contains(code) || code == BrokerCodes.STREAM_STORE_FAILED && text != null && ROOM.matcher(text).find()) {
            return "SYS_COMMAND_LOG_CAPACITY_EXHAUSTED";
        }
        return "SYS_COMMAND_LOG_BROKER_REFUSAL_" + code;
    }

    @Override
    public void errorOccurred(Connection conn, String error) {
        Matcher m = error == null ? null : VIOLATION.matcher(error);
        if (m != null && m.find()) refused.put(m.group(1), Boolean.TRUE);
        if (theirs != null) theirs.errorOccurred(conn, error);
    }

    @Override
    public void exceptionOccurred(Connection conn, Exception exp) {
        if (theirs != null) theirs.exceptionOccurred(conn, exp);
    }

    @Override
    public void slowConsumerDetected(Connection conn, io.nats.client.Consumer consumer) {
        if (theirs != null) theirs.slowConsumerDetected(conn, consumer);
    }

    @Override
    public void messageDiscarded(Connection conn, io.nats.client.Message msg) {
        if (theirs != null) theirs.messageDiscarded(conn, msg);
    }

    @Override
    public void heartbeatAlarm(Connection conn, io.nats.client.JetStreamSubscription sub, long lastStreamSequence,
                               long lastConsumerSequence) {
        if (theirs != null) theirs.heartbeatAlarm(conn, sub, lastStreamSequence, lastConsumerSequence);
    }

    @Override
    public void unhandledStatus(Connection conn, io.nats.client.JetStreamSubscription sub,
                                io.nats.client.support.Status status) {
        if (theirs != null) theirs.unhandledStatus(conn, sub, status);
    }

    @Override
    public void pullStatusWarning(Connection conn, io.nats.client.JetStreamSubscription sub,
                                  io.nats.client.support.Status status) {
        if (theirs != null) theirs.pullStatusWarning(conn, sub, status);
    }

    @Override
    public void pullStatusError(Connection conn, io.nats.client.JetStreamSubscription sub,
                                io.nats.client.support.Status status) {
        if (theirs != null) theirs.pullStatusError(conn, sub, status);
    }

    @Override
    public void flowControlProcessed(Connection conn, io.nats.client.JetStreamSubscription sub, String subject,
                                     FlowControlSource source) {
        if (theirs != null) theirs.flowControlProcessed(conn, sub, subject, source);
    }

    @Override
    public void socketWriteTimeout(Connection conn) {
        if (theirs != null) theirs.socketWriteTimeout(conn);
    }
}
