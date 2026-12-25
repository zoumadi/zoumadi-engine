// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.threeai.zoumadi.client.internal.Records;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * An instance as its latest record says it is ({@code api/asyncapi.yaml} Instance).
 *
 * @param state           {@code ACTIVE}, {@code RESTRICTED}, {@code FAULTED}, {@code COMPLETE} or {@code TERMINATED}
 * @param revision        changes with every decision that changes the instance
 * @param data            the instance's data, a JSON object of data items as the record carries it
 * @param correlationKey  the caller's reference; null when its start carried none
 * @param incident        the incident of the step where it stands; null when there is none
 * @param fault           why the engine moves it no more; null when it is not Faulted
 * @param calledInstance  the instance it called; null when it waits on no call
 * @param callingInstance the instance that called it; null when no instance did
 */
public record Instance(String id, String workflow, int version, String step, String state, long revision, String data,
                       String correlationKey, Incident incident, Fault fault, String calledInstance,
                       String callingInstance) {

    /**
     * An incident: its code and reason, the step's job when the step has one, and what the worker
     * reported: a failure text, or a business error's code and detail. An incident of an expression names the
     * gateway's path, or the service task's input or output, and the expression that gave no value; an incident of an
     * error whose search stopped at a calling instance that was not asked names that instance, {@code notAsked}. Each
     * is null when the incident names none.
     */
    public record Incident(String code, String reason, String job, String failureText, String errorCode,
                           String errorDetail, String path, String input, String output, String expression,
                           String notAsked) {
    }

    /** A fault. */
    public record Fault(String code, String reason) {
    }

    static Instance read(byte[] record) {
        try {
            JsonNode i = Records.EXACT.readTree(record);
            JsonNode incident = i.get("incident");
            JsonNode fault = i.get("fault");
            return new Instance(i.path("id").asText(), i.path("workflow").asText(), i.path("version").asInt(),
                    i.path("step").asText(), i.path("state").asText(), i.path("revision").asLong(), data(i),
                    Records.text(i, "correlationKey"),
                    incident == null || incident.isNull() ? null : new Incident(Records.text(incident, "code"),
                            Records.text(incident, "reason"), Records.text(incident, "job"),
                            Records.text(incident, "failureText"), Records.text(incident, "errorCode"),
                            Records.text(incident, "errorDetail"), Records.text(incident, "path"),
                            Records.text(incident, "input"), Records.text(incident, "output"),
                            Records.text(incident, "expression"), Records.text(incident, "notAsked")),
                    fault == null || fault.isNull() ? null
                            : new Fault(Records.text(fault, "code"), Records.text(fault, "reason")),
                    Records.text(i, "calledInstance"), Records.text(i, "callingInstance"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String data(JsonNode instance) throws JsonProcessingException {
        JsonNode data = instance.get("data");
        return data == null || data.isNull() ? "{}" : Records.EXACT.writeValueAsString(data);
    }
}
