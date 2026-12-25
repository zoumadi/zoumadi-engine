// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.client.Outcome;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.impl.Headers;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What the worker library reads and writes, in the forms of the wire contract ({@code api/asyncapi.yaml}) and of the
 * type's shared consumer: the consumer, a job as its message carries it, and the commands
 * a worker sends for it.
 */
class JobFormTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    /** The commands a job sent, as subject and body. */
    private final List<String[]> sent = new ArrayList<>();
    private final Reporter recording = (part, subject, body, headers) -> {
        sent.add(new String[] {subject, new String(body, StandardCharsets.UTF_8),
                headers == null ? null : headers.getFirst("traceparent")});
        return new Outcome(sent.size(), "CARRIED_OUT", null, null, null, List.of(), List.of());
    };

    @Test
    void aTypesSharedConsumerIsNamedByItsDigestAndReadsOnlyItsChannels() throws Exception {
        String type = "check.credit";
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(type.getBytes(StandardCharsets.UTF_8)));
        assertEquals("jobs-" + digest.substring(0, 24), ZoumadiWorker.consumerName(type));
        ConsumerConfiguration c = ZoumadiWorker.consumer(type, Duration.ofMinutes(10));
        assertEquals(ZoumadiWorker.consumerName(type), c.getDurable());
        assertEquals("job.*.check.credit.*", c.getFilterSubject());
        assertEquals(AckPolicy.Explicit, c.getAckPolicy());
        assertEquals(Duration.ofMinutes(10), c.getAckWait());
        assertEquals(DeliverPolicy.All, c.getDeliverPolicy());
    }

    @Test
    void aJobIsReadFromItsMessageWithTheTraceItCarries() throws Exception {
        Job job = example();
        assertEquals("3-17-1-17", job.id());
        assertEquals("3-17-1", job.instance());
        assertEquals("orders.approval", job.workflow());
        assertEquals(2, job.version());
        assertEquals("CheckCredit", job.step());
        assertEquals("check.credit", job.type());
        assertEquals(1, job.tryNumber());
        assertEquals(3, job.triesLeft());
        assertEquals(JSON.readTree("{\"orderId\":{\"type\":\"String\",\"value\":\"ORD-1\"}}"), JSON.readTree(job.data()));
        assertEquals(TRACEPARENT, job.traceparent());
        assertNull(job.tracestate());
    }

    @Test
    void eachReportGoesToTheJobsPartOnItsTypesChannelInTheContractsForm() throws Exception {
        Job job = example();
        job.stillWorking();
        job.done("{\"creditOk\":{\"type\":\"Boolean\",\"value\":true}}");
        job.failure("The credit service did not answer", 1, Duration.ofSeconds(30));
        job.failure("no limits");
        job.businessError("CREDIT_REFUSED", "The score is below the threshold");
        job.done();
        assertEquals(List.of("cmd.3.working.worker-1.check.credit", "cmd.3.done.worker-1.check.credit",
                "cmd.3.failure.worker-1.check.credit", "cmd.3.failure.worker-1.check.credit",
                "cmd.3.error.worker-1.check.credit", "cmd.3.done.worker-1.check.credit"),
                sent.stream().map(s -> s[0]).toList());
        String[] schemas = {"StillWorking", "Done", "Failure", "Failure", "BusinessError", "Done"};
        for (int k = 0; k < schemas.length; k++) {
            assertEquals(List.of(), WireContract.errors(schemas[k], sent.get(k)[1].getBytes(StandardCharsets.UTF_8)),
                    schemas[k] + " " + sent.get(k)[1]);
        }
        JsonNode failure = JSON.readTree(sent.get(2)[1]);
        assertEquals(1, failure.get("try").asInt());
        assertEquals(1, failure.get("triesLeft").asInt());
        assertEquals("PT30S", failure.get("wait").asText());
        JsonNode bare = JSON.readTree(sent.get(3)[1]);
        assertNull(bare.get("triesLeft"));
        assertNull(bare.get("wait"));
        assertEquals("3-17-1-17", JSON.readTree(sent.get(0)[1]).get("job").asText());
    }

    @Test
    void aBusinessErrorCarriesItsDataInTheContractsFormAndTheOneWithoutDataCarriesNone() throws Exception {
        Job job = example();
        job.businessError("CREDIT_REFUSED", "The score is below the threshold",
                "{\"score\":{\"type\":\"Long\",\"value\":412},\"none\":{\"type\":\"Null\",\"value\":null}}");
        job.businessError("CREDIT_REFUSED", null, null);
        job.businessError("CREDIT_REFUSED", "The score is below the threshold");
        for (String[] report : sent) {
            assertEquals("cmd.3.error.worker-1.check.credit", report[0]);
            assertEquals(List.of(), WireContract.errors("BusinessError", report[1].getBytes(StandardCharsets.UTF_8)),
                    report[1]);
        }
        JsonNode with = JSON.readTree(sent.get(0)[1]);
        assertEquals("CREDIT_REFUSED", with.get("errorCode").asText());
        assertEquals("The score is below the threshold", with.get("errorDetail").asText());
        assertEquals(JSON.readTree("{\"score\":{\"type\":\"Long\",\"value\":412},\"none\":{\"type\":\"Null\",\"value\":null}}"),
                with.get("data"));
        assertEquals(1, with.get("try").asInt());
        // No data given: the report carries none, with a detail or without one.
        assertEquals(JSON.readTree("{\"instance\":\"3-17-1\",\"step\":\"CheckCredit\",\"job\":\"3-17-1-17\",\"try\":1,"
                + "\"errorCode\":\"CREDIT_REFUSED\"}"), JSON.readTree(sent.get(1)[1]));
        assertNull(JSON.readTree(sent.get(2)[1]).get("data"));
        assertEquals("The score is below the threshold", JSON.readTree(sent.get(2)[1]).get("errorDetail").asText());
    }

    @Test
    void aTakeNamesTheJobAndCarriesNoTry() throws Exception {
        Job job = example();
        byte[] take = job.take();
        assertEquals(List.of(), WireContract.errors("Take", take));
        assertEquals(JSON.readTree("{\"instance\":\"3-17-1\",\"step\":\"CheckCredit\",\"job\":\"3-17-1-17\"}"),
                JSON.readTree(take));
        assertEquals("cmd.3.take.worker-1.check.credit", job.subject("take"));
    }

    @Test
    void theTraceItsProgramGivesIsPutOnItsReports() throws Exception {
        Job job = example();
        job.done();
        assertNull(sent.get(0)[2], "a report carries the trace its program gives, and none was given");
        job.trace(TRACEPARENT, null).done();
        assertEquals(TRACEPARENT, sent.get(1)[2]);
    }

    @Test
    void whatTheWireWouldRefuseIsRefusedBeforeItIsSent() throws Exception {
        Job job = example();
        assertThrows(IllegalArgumentException.class, () -> job.done("[1]"));
        assertThrows(IllegalArgumentException.class, () -> job.failure("t", -1, null));
        assertThrows(IllegalArgumentException.class, () -> job.failure("t", null, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> job.businessError("", "d"));
        assertThrows(IllegalArgumentException.class, () -> job.businessError("", "d", "{}"));
        assertThrows(IllegalArgumentException.class, () -> job.businessError("E", "d", "[1]"));
        assertThrows(IllegalArgumentException.class, () -> job.businessError("E", "d", "not json"));
        assertThrows(IllegalArgumentException.class, () -> job.trace("not a trace", null));
        assertEquals(List.of(), sent);
    }

    @Test
    void aJobTypeThatCannotBeTokensOfAChannelIsRefusedBeforeItIsServed() {
        for (String type : new String[] {"", "_check", "check..credit", "check credit", "check*", "check>",
                "check\r\ncredit", "check\u0000credit", "check.😀", "x".repeat(257)}) {
            assertThrows(IllegalArgumentException.class, () -> ZoumadiWorker.typeName(type), type);
        }
        ZoumadiWorker.typeName("check.credit-v_2");
    }

    @Test
    void aJobsDataIsGivenAsItWasWrittenANullWithNoTypeAmongItAndAJobWithNoWorkflowOrVersionIsNone() {
        String form = "{\"kind\":\"job\",\"id\":\"3-17-1-17\",\"instance\":\"3-17-1\",\"workflow\":\"orders\",\"version\":12,"
                + "\"step\":\"Check\",\"type\":\"check\",\"try\":1,\"triesLeft\":3,\"state\":\"WAITING\",\"revision\":17,\"data\":"
                + "{\"none\":{\"type\":\"Null\",\"value\":null},\"amount\":{\"type\":\"Double\",\"value\":1.50}}}";
        Job job = Job.read(form.getBytes(StandardCharsets.UTF_8), null, "worker-1", recording);
        assertEquals(12, job.version());
        assertEquals("{\"none\":{\"type\":\"Null\",\"value\":null},\"amount\":{\"type\":\"Double\",\"value\":1.50}}", job.data());
        for (String part : new String[] {"\"workflow\":\"orders\",", "\"version\":12,"}) {
            assertThrows(IllegalArgumentException.class, () -> Job.read(form.replace(part, "")
                    .getBytes(StandardCharsets.UTF_8), null, "worker-1", recording), part);
        }
    }

    private Job example() throws Exception {
        JsonNode message = WireContract.spec().path("components").path("messages").path("JobOnChannel")
                .path("examples").get(0);
        Headers headers = new Headers().put("Nats-Msg-Id", message.path("headers").path("Nats-Msg-Id").asText())
                .put("traceparent", TRACEPARENT);
        return Job.read(JSON.writeValueAsBytes(message.path("payload")), headers, "worker-1", recording);
    }
}
