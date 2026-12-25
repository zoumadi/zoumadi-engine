// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.client.NotAccepted;
import com.threeai.zoumadi.client.NotKnown;
import com.threeai.zoumadi.client.Outcome;
import com.threeai.zoumadi.client.internal.Records;
import io.nats.client.impl.Headers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * A job given to this worker ({@code api/asyncapi.yaml} Job), as the decision that made it Waiting wrote
 * it, and the commands the worker sends for it. Each report returns its outcome once the engine has decided it: a
 * refused one names its code and reason. A report sent again takes effect at most once, so a program whose report the
 * broker did not accept may send it again.
 */
public final class Job {

    // The spec's JobId: <part>-<position>-<k>-<position>.
    private static final Pattern ID = Pattern.compile("([1-9][0-9]*)-[1-9][0-9]*-[1-9][0-9]*-[1-9][0-9]*");
    // The spec's TraceParent: a W3C trace context traceparent.
    private static final Pattern TRACEPARENT = Pattern.compile("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");

    private final String id;
    private final String instance;
    private final String workflow;
    private final int version;
    private final String step;
    private final String type;
    private final int tryNumber;
    private final int triesLeft;
    private final String data;
    private final String traceparent;
    private final String tracestate;
    private final int part;
    private final String sender;
    private final Reporter reporter;
    private volatile boolean reported;
    private String reportTraceparent;
    private String reportTracestate;

    private Job(JsonNode record, Headers headers, String sender, Reporter reporter) {
        this.id = required(record, "id");
        this.instance = required(record, "instance");
        this.workflow = required(record, "workflow");
        this.version = record.path("version").asInt();
        if (version < 1) throw new IllegalArgumentException("a job names its version");
        this.step = required(record, "step");
        this.type = required(record, "type");
        this.tryNumber = record.path("try").asInt();
        this.triesLeft = record.path("triesLeft").asInt();
        if (tryNumber < 1 || triesLeft < 0) throw new IllegalArgumentException("a job's try is at least 1");
        var m = ID.matcher(id);
        if (!m.matches()) throw new IllegalArgumentException("a job's identity is <part>-<position>-<k>-<position>");
        this.part = Integer.parseInt(m.group(1));
        try {
            JsonNode items = record.get("data");
            this.data = items == null || items.isNull() ? "{}" : Records.EXACT.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
        this.traceparent = headers == null ? null : headers.getFirst("traceparent");
        this.tracestate = headers == null ? null : headers.getFirst("tracestate");
        this.sender = sender;
        this.reporter = reporter;
    }

    /** Reads a job from its message on its type's channel; refuses one that is not in the job's form. */
    static Job read(byte[] body, Headers headers, String sender, Reporter reporter) {
        JsonNode record;
        try {
            record = Records.EXACT.readTree(body);
        } catch (IOException e) {
            throw new IllegalArgumentException("the message is not JSON", e);
        }
        if (record == null || !"job".equals(record.path("kind").asText())) {
            throw new IllegalArgumentException("the message is not a job");
        }
        return new Job(record, headers, sender, reporter);
    }

    /** The job's identity. */
    public String id() {
        return id;
    }

    /** The instance whose step the job is. */
    public String instance() {
        return instance;
    }

    /** The workflow of the job's instance. */
    public String workflow() {
        return workflow;
    }

    /** The version of the workflow the job's instance runs. */
    public int version() {
        return version;
    }

    /** The step of the instance's workflow the job is for. */
    public String step() {
        return step;
    }

    /** The job's type, the service task's topic. */
    public String type() {
        return type;
    }

    /** The job's try, from 1; a report names it, and only the first report of a try counts. */
    public int tryNumber() {
        return tryNumber;
    }

    /** The tries the job has before it is Incident, this one among them. */
    public int triesLeft() {
        return triesLeft;
    }

    /**
     * The instance's data as it stood when the job was issued, with its service task's inputs over it: a JSON object of
     * data items.
     */
    public String data() {
        return data;
    }

    /** The W3C {@code traceparent} the job carries; null when it carries none. */
    public String traceparent() {
        return traceparent;
    }

    /** The W3C {@code tracestate} the job carries; null when it carries none. */
    public String tracestate() {
        return tracestate;
    }

    /**
     * Puts the W3C trace context its program gives on this job's later reports.
     *
     * @param tracestate null for none
     */
    public Job trace(String traceparent, String tracestate) {
        if (traceparent == null || !TRACEPARENT.matcher(traceparent).matches()) {
            throw new IllegalArgumentException("a trace needs a W3C traceparent");
        }
        this.reportTraceparent = traceparent;
        this.reportTracestate = tracestate;
        return this;
    }

    /** Tells the engine the work is still going on: the job's work bound starts again. */
    public Outcome stillWorking() throws NotAccepted, NotKnown, InterruptedException {
        return send("working", reference());
    }

    /** Reports the job done with no result data. */
    public Outcome done() throws NotAccepted, NotKnown, InterruptedException {
        return done("{}");
    }

    /**
     * Reports the job done; each item of {@code data} is put into the instance under its name, but one named as an input
     * of the service task, which only an output of the task puts there.
     *
     * @param data a JSON object of data items, each a typed value as {@code api/asyncapi.yaml} gives it
     */
    public Outcome done(String data) throws NotAccepted, NotKnown, InterruptedException {
        ObjectNode body = report();
        body.set("data", items(data == null ? "{}" : data, "the result data"));
        return send("done", body);
    }

    /** The JSON object of data items that {@code data} is the text of; anything else is refused before it is sent. */
    private static JsonNode items(String data, String what) {
        JsonNode items;
        try {
            items = Records.EXACT.readTree(data);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(what + " is not JSON", e);
        }
        if (items == null || !items.isObject()) throw new IllegalArgumentException(what + " is a JSON object of data items");
        return items;
    }

    /** Reports a failure of this try; the workflow's tries and wait apply. */
    public Outcome failure(String failureText) throws NotAccepted, NotKnown, InterruptedException {
        return failure(failureText, null, null);
    }

    /**
     * Reports a failure of this try, asking for fewer tries left or a shorter wait. The engine keeps the
     * failure text cut at its limit.
     *
     * @param triesLeft the tries the failure leaves; null for the workflow's
     * @param wait      the wait before the next try; null for the workflow's
     */
    public Outcome failure(String failureText, Integer triesLeft, Duration wait) throws NotAccepted, NotKnown, InterruptedException {
        if (triesLeft != null && triesLeft < 0) throw new IllegalArgumentException("the tries left are at least 0");
        if (wait != null && wait.isNegative()) throw new IllegalArgumentException("a wait is at least zero");
        ObjectNode body = report();
        if (failureText != null) body.put("failureText", failureText);
        if (triesLeft != null) body.put("triesLeft", triesLeft.intValue());
        if (wait != null) body.put("wait", wait.toString());
        return send("failure", body);
    }

    /**
     * Reports a business error, which trying again would not change; no try is spent.
     *
     * @param errorCode the worker's code for it, at least one character
     * @param detail    null for none
     */
    public Outcome businessError(String errorCode, String detail) throws NotAccepted, NotKnown, InterruptedException {
        return businessError(errorCode, detail, null);
    }

    /**
     * Reports a business error that carries data, which trying again would not change; no try is spent. When an error
     * event catches the error, each item of {@code data} is put into the job's instance under its name, as a done's
     * result is, but one named as an input of the service task; when none does, the data is not kept.
     *
     * @param errorCode the worker's code for it, at least one character
     * @param detail    null for none
     * @param data      a JSON object of data items, each a typed value as {@code api/asyncapi.yaml} gives it; null for
     *                  none
     */
    public Outcome businessError(String errorCode, String detail, String data)
            throws NotAccepted, NotKnown, InterruptedException {
        if (errorCode == null || errorCode.isEmpty()) throw new IllegalArgumentException("a business error has a code");
        ObjectNode body = report().put("errorCode", errorCode);
        if (detail != null) body.put("errorDetail", detail);
        if (data != null) body.set("data", items(data, "a business error's data"));
        return send("error", body);
    }

    /** The take that asks for this job. */
    byte[] take() {
        return bytes(reference());
    }

    int part() {
        return part;
    }

    /** The channel of this job's command of {@code kind}: its part, kind, sender and type. */
    String subject(String kind) {
        return "cmd." + part + "." + kind + "." + sender + "." + type;
    }

    /** Whether the handler sent a report for it. */
    boolean reported() {
        return reported;
    }

    private ObjectNode reference() {
        return Records.EXACT.createObjectNode().put("instance", instance).put("step", step).put("job", id);
    }

    private ObjectNode report() {
        return reference().put("try", tryNumber);
    }

    private Outcome send(String kind, ObjectNode body) throws NotAccepted, NotKnown, InterruptedException {
        if (!kind.equals("working")) reported = true;
        Headers headers = null;
        if (reportTraceparent != null) {
            headers = new Headers().put("traceparent", reportTraceparent);
            if (reportTracestate != null) headers.put("tracestate", reportTracestate);
        }
        return reporter.report(part, subject(kind), bytes(body), headers);
    }

    private static byte[] bytes(ObjectNode body) {
        try {
            return Records.EXACT.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String required(JsonNode record, String field) {
        String value = Records.text(record, field);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("a job names its " + field);
        return value;
    }
}
