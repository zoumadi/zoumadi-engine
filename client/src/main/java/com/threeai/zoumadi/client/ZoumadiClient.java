// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.client.internal.Records;
import com.threeai.zoumadi.client.internal.Send;
import com.threeai.zoumadi.client.internal.Watch;
import io.nats.client.Connection;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * The client library: callers send starts, operators send loads, retries, restrictions, lifts and cancels,
 * and each reads the outcomes of its own commands and the instances its sender may read. It talks only to the broker,
 * under the identity the deployment's identity service gave it, and writes only commands.
 *
 * <p>Its replies come on inboxes that carry its sender, so the broker can grant each client only its own. It watches a
 * key with a reader filtered on that key and reads no stream's state ({@link Watch}).
 */
public final class ZoumadiClient implements AutoCloseable {

    // The spec's InstanceId: <part>-<position>-<k>.
    private static final Pattern INSTANCE = Pattern.compile("([1-9][0-9]*)-[1-9][0-9]*-[1-9][0-9]*");

    private final Connection connection;
    private final Send send;
    private final String sender;
    private final int parts;

    private ZoumadiClient(Connection connection, Send send, String sender, int parts) {
        StartCommand.token("sender", sender);
        if (parts < 1) throw new IllegalArgumentException("the number of parts is at least 1");
        this.connection = connection;
        this.send = send;
        this.sender = sender;
        this.parts = parts;
    }

    /**
     * Connects as {@code sender}, the identity the broker accepts this client under, for a deployment of {@code parts}
     * parts, the number every engine is given.
     */
    public static ZoumadiClient connect(Options.Builder options, String sender, int parts) throws Exception {
        StartCommand.token("sender", sender);
        Send send = Send.listening(options);
        return new ZoumadiClient(Nats.connect(send.on(options).inboxPrefix(inboxPrefix(sender)).build()), send, sender,
                parts);
    }

    /** A client that makes commands and sends none, for the library's own tests. */
    static ZoumadiClient offline(String sender, int parts) {
        return new ZoumadiClient(null, null, sender, parts);
    }

    /** The inbox prefix of a sender's replies; the deployment grants the sender only these. */
    public static String inboxPrefix(String sender) {
        return "_INBOX_" + sender;
    }

    /** A start of the latest version of {@code workflow}, with the request identity its caller chose. */
    public StartRequest newStart(String workflow, String requestId) {
        return new StartRequest(this, sender, workflow, requestId, parts);
    }

    /** A load of one or more workflow files, each a BPMN 2.0 document drawn for Camunda 7, as its text. */
    public Request newLoad(List<String> files) {
        if (files == null || files.isEmpty()) throw new IllegalArgumentException("a load carries at least one file");
        ArrayNode list = StartCommand.EXACT.createArrayNode();
        for (String file : files) {
            if (file == null || file.isEmpty()) throw new IllegalArgumentException("a load's file is not empty");
            list.add(file);
        }
        ObjectNode body = StartCommand.EXACT.createObjectNode();
        body.set("files", list);
        return new Request(this, 1, "cmd.1.load." + sender, bytes(body));
    }

    /** A retry of the step of {@code instance}'s incident. */
    public Request newRetry(String instance) {
        return instanceCommand("retry", instance);
    }

    /** A restriction of {@code instance}'s processing. */
    public Request newRestrict(String instance) {
        return instanceCommand("restrict", instance);
    }

    /** A lift of {@code instance}'s restriction. */
    public Request newLift(String instance) {
        return instanceCommand("lift", instance);
    }

    /** A cancel of {@code instance}. */
    public Request newCancel(String instance) {
        return instanceCommand("cancel", instance);
    }

    /** The part a start with this request identity goes to. */
    public int part(String requestId) {
        return new StartCommand(sender, requestId, "{}", "w", parts).part();
    }

    /**
     * Waits for the outcome of a command this client sent, by watching the key it is written under.
     *
     * @throws TimeoutException when no outcome is written within {@code wait}
     */
    public Outcome outcome(Sent sent, Duration wait) throws Exception {
        String key = outcomeKey(sent.part(), sender, sent.position());
        Optional<byte[]> record = Watch.last(connection, sent.part(), key, wait);
        if (record.isEmpty()) throw new TimeoutException("no outcome under " + key + " within " + wait);
        return Outcome.read(sent.position(), record.get());
    }

    /**
     * The latest record of {@code instance}, an instance of {@code workflow}: callers are allowed instances by workflow,
     * and the key names it. Nothing when no record comes within {@code wait}.
     */
    public Optional<Instance> instance(String instance, String workflow, Duration wait) throws Exception {
        String key = instanceKey(instance, workflow);
        return Watch.last(connection, partOf(instance), key, wait).map(Instance::read);
    }

    /** Where a command's outcome is kept: on its part's records, under the sender and its position. */
    static String outcomeKey(int part, String sender, long position) {
        return Records.outcomeKey(part, sender, position);
    }

    static String instanceKey(String instance, String workflow) {
        StartCommand.workflowName(workflow);
        return "rec." + partOf(instance) + ".inst." + instance + "." + workflow;
    }

    static int partOf(String instance) {
        var m = instance == null ? null : INSTANCE.matcher(instance);
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("an instance's identity is <part>-<position>-<k>, each a whole number from 1");
        }
        return Integer.parseInt(m.group(1));
    }

    Sent publish(Request request) throws NotAccepted, NotKnown {
        if (connection == null) throw new IllegalStateException("this client is not connected");
        Headers headers = request.headers();
        PublishAck ack = send.publish(connection, NatsMessage.builder().subject(request.subject())
                .headers(headers.isEmpty() ? null : headers).data(request.body()).build());
        return new Sent(request.part(), ack.getSeqno());
    }

    private Request instanceCommand(String kind, String instance) {
        int part = partOf(instance);
        return new Request(this, part, "cmd." + part + "." + kind + "." + sender,
                bytes(StartCommand.EXACT.createObjectNode().put("instance", instance)));
    }

    private static byte[] bytes(ObjectNode body) {
        try {
            return StartCommand.EXACT.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws InterruptedException {
        if (connection != null) connection.close();
    }
}
