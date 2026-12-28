// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static com.threeai.zoumadi.engine.part.Forms.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call starts the called workflow as an instance of its own in the caller's part, and the caller takes its end back.
 * A decision makes one call and moves one calling instance on; a go on asks for what
 * follows. Each command is decided as the part processor decides it, against the records kept.
 */
class CallDecisionTest {

    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Step CHECK = Step.task("Check", "check", 3, Duration.ofSeconds(10));
    private static final Step CHARGE = Step.task("Charge", "charge", 3, Duration.ofSeconds(10));
    private static final Step END = Step.end("End");

    private Store store;
    private long position;

    @BeforeEach
    void store() {
        store = new Store(3, new Head("n1", 1L, 9));
        position = 10;
    }

    @Test
    void aDoneThatReachesACallStartsTheLatestVersionWithTheInItemsAndTheTwoNameEachOther() throws Exception {
        store.load("orders", 1, CHECK, call("Pay", "billing", Step.Binding.LATEST, null, "amount:total", "paid:paid"), END);
        store.load("billing", 1, CHARGE, END);
        store.load("billing", 2, CHARGE, END);
        assertEquals("carried out", start("orders").result());
        Decision d = done("3-10-1", "Check", "3-10-1-10", "check", "\"amount\":" + LONG + ",\"note\":" + TEXT);
        assertEquals("carried out", d.result());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.job.3-10-1.3-10-1-10.check", "rec.3.inst.3-11-1.billing",
                "rec.3.job.3-11-1.3-11-1-11.charge", "rec.3.out.worker-1.11", "rec.3.head"), subjects(d));
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("Pay", caller.get("step").asText());
        assertEquals("3-11-1", caller.get("calledInstance").asText());
        JsonNode called = instance("3-11-1", "billing");
        assertEquals(2, called.get("version").asLong(), "the latest version");
        assertEquals("Charge", called.get("step").asText());
        assertEquals("3-10-1", called.get("callingInstance").asText());
        assertEquals("{\"total\":" + LONG + "}", called.get("data").toString(), "only the in items, under their targets");
        assertEquals(List.of("3-11-1-11"), d.messages().stream().map(m -> m.id().split(":")[0]).toList());
        for (String id : List.of("3-10-1", "3-11-1")) {
            Record r = d.records().stream().filter(x -> x.subject().contains(".inst." + id + ".")).findFirst().orElseThrow();
            assertEquals(List.of(), WireContract.errors("Instance", r.data()), id);
        }
    }

    @Test
    void aCalledInstanceThatEndsHandsTheOutItemsBackAndItsCallerMovesOn() throws Exception {
        store.load("orders", 1, CHECK, call("Pay", "billing", Step.Binding.LATEST, null, "amount:total", "paid:paid"), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        done("3-10-1", "Check", "3-10-1-10", "check", "\"amount\":" + LONG);
        Decision d = done("3-11-1", "Charge", "3-11-1-11", "charge", "\"paid\":" + TRUE + ",\"inner\":" + TEXT);
        assertEquals("carried out", d.result());
        assertEquals("COMPLETE", instance("3-11-1", "billing").get("state").asText());
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("COMPLETE", caller.get("state").asText());
        assertEquals("End", caller.get("step").asText());
        assertFalse(caller.has("calledInstance"), "the call no longer runs");
        assertEquals("{\"amount\":" + LONG + ",\"paid\":" + TRUE + "}", caller.get("data").toString());
    }

    @Test
    void anInItemTheCallerDoesNotHoldIsNotCopiedAndItsTargetIsNotSetInTheCalledInstance() throws Exception {
        store.load("orders", 1, CHECK, call("Pay", "billing", Step.Binding.LATEST, null, "absent:total", null), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        assertEquals("carried out", done("3-10-1", "Check", "3-10-1-10", "check", "\"amount\":" + LONG).result());
        JsonNode called = instance("3-11-1", "billing");
        assertEquals("{}", called.get("data").toString(), "no item, not an item with no value");
    }

    @Test
    void anOutItemTheCalledInstanceDoesNotHoldIsNotCopiedAndTheCallersItemStaysAsItWas() throws Exception {
        store.load("orders", 1, CHECK, call("Pay", "billing", Step.Binding.LATEST, null, null, "paid:paid"), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        done("3-10-1", "Check", "3-10-1-10", "check", "\"paid\":" + TEXT);
        assertEquals("carried out", done("3-11-1", "Charge", "3-11-1-11", "charge", "\"inner\":" + LONG).result());
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("COMPLETE", caller.get("state").asText());
        assertEquals("{\"paid\":" + TEXT + "}", caller.get("data").toString(), "the item it held, not one with no value");
    }

    @Test
    void aCallForAVersionNotLoadedIsAnIncidentNamingItAndARetryAfterItsLoadStartsIt() throws Exception {
        store.load("orders", 1, call("Pay", "missing", Step.Binding.LATEST, null), END);
        assertEquals("carried out", start("orders").result());
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("VAL_CALLEE_VERSION_ABSENT", caller.get("incident").get("code").asText());
        assertTrue(caller.get("incident").get("reason").asText().contains("workflow missing"), caller.toString());
        assertFalse(caller.has("calledInstance"));
        store.load("missing", 1, CHECK, END);
        assertEquals("carried out", operator("retry", "3-10-1").result());
        caller = instance("3-10-1", "orders");
        assertFalse(caller.has("incident"));
        assertEquals("3-11-1", caller.get("calledInstance").asText());
        assertEquals("Check", instance("3-11-1", "missing").get("step").asText());
    }

    @Test
    void aCallStartsTheNumberedVersionOrTheOneItsLoadGaveAndOneThatEndsAtOnceMovesTheCallerOn() throws Exception {
        store.load("billing", 1, END);
        store.load("billing", 2, CHARGE, END);
        store.load("numbered", 1, call("Pay", "billing", Step.Binding.NUMBER, 1L), END);
        store.load("together", 1, call("Pay", "billing", Step.Binding.LOAD, 2L), END);
        // Version 1 ends at once: the start makes the call and moves its caller on, one of each.
        assertEquals("carried out", start("numbered").result());
        assertEquals(1, instance("3-10-2", "billing").get("version").asLong());
        assertEquals("COMPLETE", instance("3-10-2", "billing").get("state").asText());
        assertEquals("COMPLETE", instance("3-10-1", "numbered").get("state").asText());
        assertEquals("carried out", start("together").result());
        assertEquals(2, instance("3-11-2", "billing").get("version").asLong());
        assertEquals("Charge", instance("3-11-2", "billing").get("step").asText());
    }

    @Test
    void anInCopyOverTheInstanceLimitIsAnIncidentAndCallsNoInstance() throws Exception {
        Decision.Limits narrow = Decision.Limits.of(256 * 1024, 60, 2048, 255, 1024 * 1024);
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, "a:" + "x".repeat(60), null), END);
        store.load("billing", 1, CHARGE, END);
        assertEquals("carried out", start("orders", "{\"requestId\":\"r\",\"data\":{\"a\":" + LONG + "}}", narrow).result());
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", caller.get("incident").get("code").asText());
        assertTrue(caller.get("incident").get("reason").asText().contains("60 bytes"), caller.toString());
        assertNull(store.last(3, "rec.3.inst.3-10-2.>"), "no called instance");
    }

    @Test
    void manyCopiesOfOneLargeItemAreAnIncidentWithoutBeingWrittenOut() throws Exception {
        List<Step.Copy> copies = new java.util.ArrayList<>();
        for (int k = 0; k < 12_000; k++) copies.add(new Step.Copy("a", "c" + k));
        String large = "\"a\":" + Walk.text("x".repeat(250_000));
        store.load("orders", 1, Step.call("Pay", "billing", Step.Binding.LATEST, null, copies, List.of()), END);
        store.load("billing", 1, CHECK, END);
        start("orders", "{\"requestId\":\"r\",\"data\":{" + large + "}}", LIMITS);
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", instance("3-10-1", "orders").get("incident").get("code").asText());
        store.load("back", 1, Step.call("Pay", "billing", Step.Binding.LATEST, null, List.of(), copies), END);
        start("back");
        done("3-11-2", "Check", "3-11-2-11", "check", large);
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", instance("3-11-1", "back").get("incident").get("code").asText());
    }

    @Test
    void anOutCopyOverTheLimitIsAnIncidentTheCalledStaysCompleteAndARetryStartsTheCallAgain() throws Exception {
        Decision.Limits narrow = Decision.Limits.of(256 * 1024, 80, 2048, 255, 1024 * 1024);
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "p:" + "y".repeat(60)), END);
        store.load("billing", 1, CHARGE, END);
        start("orders", "{\"requestId\":\"r\",\"data\":{\"a\":" + LONG + "}}", narrow);
        decide("cmd.3.done.worker-1.charge", "{\"instance\":\"3-10-2\",\"step\":\"Charge\",\"job\":\"3-10-2-10\","
                + "\"try\":1,\"data\":{\"p\":" + LONG + "}}", narrow);
        assertEquals("COMPLETE", instance("3-10-2", "billing").get("state").asText());
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", caller.get("incident").get("code").asText());
        assertEquals("{\"a\":" + LONG + "}", caller.get("data").toString(), "nothing copied");
        assertEquals("Pay", caller.get("step").asText());
        // The retry starts the call again: a new called instance, which the call link shows.
        assertEquals("carried out", decide("cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}", narrow).result());
        assertEquals("3-12-1", instance("3-10-1", "orders").get("calledInstance").asText());
        assertEquals("COMPLETE", instance("3-10-2", "billing").get("state").asText());
    }

    @Test
    void aRestrictedCallerTakesTheResultsNowAndAFaultedOneTakesNothing() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "paid:paid"), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        operator("restrict", "3-10-1");
        done("3-10-2", "Charge", "3-10-2-10", "charge", "\"paid\":" + TRUE);
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("RESTRICTED", caller.get("state").asText());
        assertEquals("Pay", caller.get("step").asText(), "it moves on at the lift");
        assertEquals("{\"paid\":" + TRUE + "}", caller.get("data").toString());
        assertEquals("3-10-2", caller.get("calledInstance").asText());
        // A Faulted caller takes nothing.
        start("orders");
        ObjectNode faulted = (ObjectNode) instance("3-13-1", "orders");
        faulted.put("state", "FAULTED");
        store.put("rec.3.inst.3-13-1.orders", bytes(faulted));
        done("3-13-2", "Charge", "3-13-2-13", "charge", "\"paid\":" + TRUE);
        assertEquals("COMPLETE", instance("3-13-2", "billing").get("state").asText());
        assertEquals(faulted.toString(), instance("3-13-1", "orders").toString());
    }

    @Test
    void aCallAtTheFirstStepOfTheCalledWorkflowGoesOnWithAGoOnOneCallADecision() throws Exception {
        store.load("chain", 1, call("Again", "chain", Step.Binding.LATEST, null), END);
        Decision first = start("chain");
        assertEquals("3-10-2", instance("3-10-1", "chain").get("calledInstance").asText());
        JsonNode pending = instance("3-10-2", "chain");
        assertEquals("Again", pending.get("step").asText());
        assertFalse(pending.has("calledInstance") || pending.has("incident"), "its call is not made yet");
        assertEquals(new Decision.GoOn("3-10-2", 10), Walk.goOn(first));
        assertEquals("3-10-2:10", Walk.goOn(first).id());
        Decision next = goOn(Walk.goOn(first));
        assertEquals("carried out", next.result());
        assertEquals(List.of("rec.3.inst.3-10-2.chain", "rec.3.inst.3-11-1.chain", "rec.3.out.n1.11", "rec.3.head"),
                subjects(next));
        assertEquals(new Decision.GoOn("3-11-1", 11), Walk.goOn(next));
    }

    @Test
    void aSecondCallingInstanceTakesTheResultsAtOnceAndItsGoOnNeedsNoFinishedInstance() throws Exception {
        store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null, null, "r:r"), END);
        store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null, null, "r:r"), END);
        store.load("leaf", 1, CHECK, END);
        Decision started = start("root");
        goOn(Walk.goOn(started));
        Decision done = done("3-11-1", "Check", "3-11-1-11", "check", "\"r\":" + LONG);
        assertEquals("COMPLETE", instance("3-11-1", "leaf").get("state").asText());
        assertEquals("COMPLETE", instance("3-10-2", "mid").get("state").asText());
        JsonNode root = instance("3-10-1", "root");
        assertEquals("ACTIVE", root.get("state").asText());
        assertEquals("Mid", root.get("step").asText(), "its move on is the go on's");
        assertEquals("{\"r\":" + LONG + "}", root.get("data").toString(), "it holds the results once mid ends");
        assertEquals(new Decision.GoOn("3-10-1", 12), Walk.goOn(done), "the go on names the root, which has not ended");
        // An outside service removes the finished instances before the go on is decided.
        store.remove("rec.3.inst.3-11-1.leaf");
        store.remove("rec.3.inst.3-10-2.mid");
        assertEquals("carried out", goOn(Walk.goOn(done)).result());
        root = instance("3-10-1", "root");
        assertEquals("COMPLETE", root.get("state").asText());
        assertEquals("{\"r\":" + LONG + "}", root.get("data").toString());
        assertEquals("BUS_INVALID_STATE", outcome(goOn(Walk.goOn(done))).get("code").asText(), "the move on is done");
    }

    @Test
    void aGoOnChangesNothingOnceALaterDecisionChangedItsInstanceAndIsCheckedAsAnyCommand() throws Exception {
        store.load("chain", 1, call("Again", "chain", Step.Binding.LATEST, null), END);
        Decision first = start("chain");
        operator("restrict", "3-10-2");
        Decision late = goOn(Walk.goOn(first));
        assertEquals("refused", late.result());
        assertEquals("BUS_INVALID_STATE", outcome(late).get("code").asText());
        assertEquals("RES_NOT_FOUND", outcome(decide("cmd.3.go-on.n1", "{\"instance\":\"3-99-1\",\"revision\":5}", LIMITS))
                .get("code").asText());
        assertEquals("VAL_ENVELOPE_UNDECODABLE", outcome(decide("cmd.3.go-on.n1", "{\"instance\":\"x\",\"revision\":5}",
                LIMITS)).get("code").asText());
        assertEquals("VAL_REQUIRED_FIELD", outcome(decide("cmd.3.go-on.n1", "{\"instance\":\"3-10-2\"}", LIMITS))
                .get("code").asText());
        assertEquals(new Needs("3-10-2", null, false, true), Decide.needs(3, "cmd.3.go-on.n1",
                bytes(JSON.createObjectNode().put("instance", "3-10-2").put("revision", 10)), LIMITS));
        // A cancel's go on reads only the chain from the first instance below, never the instance it names.
        assertEquals(Needs.more(List.of(), List.of(), List.of(), "3-11-1"), Decide.needs(3, "cmd.3.go-on.n1",
                bytes(JSON.createObjectNode().put("instance", "3-10-2").put("revision", 10).put("below", "3-11-1")),
                LIMITS));
        assertEquals("VAL_ENVELOPE_UNDECODABLE", outcome(decide("cmd.3.go-on.n1",
                "{\"instance\":\"3-10-2\",\"revision\":5,\"below\":\"x\"}", LIMITS)).get("code").asText());
        assertEquals("RES_NOT_FOUND", outcome(decide("cmd.3.go-on.n1",
                "{\"instance\":\"3-10-2\",\"revision\":5,\"below\":\"4-11-1\"}", LIMITS)).get("code").asText());
    }

    @Test
    void aCancelOfARootEndsTheInstancesItCalledDownTheChainWithTheirOpenJobs() throws Exception {
        store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null), END);
        store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null), END);
        store.load("leaf", 1, CHECK, END);
        goOn(Walk.goOn(start("root")));
        assertEquals("BUS_INVALID_STATE", outcome(operator("cancel", "3-10-2")).get("code").asText(), "not a root");
        Decision d = operator("cancel", "3-10-1");
        assertEquals("carried out", d.result());
        assertEquals(List.of("rec.3.inst.3-10-1.root", "rec.3.inst.3-10-2.mid", "rec.3.inst.3-11-1.leaf",
                "rec.3.job.3-11-1.3-11-1-11.check", "rec.3.out.operator-1.13", "rec.3.head"), subjects(d));
        for (String[] i : new String[][] {{"3-10-1", "root"}, {"3-10-2", "mid"}, {"3-11-1", "leaf"}}) {
            assertEquals("TERMINATED", instance(i[0], i[1]).get("state").asText(), i[0]);
        }
        assertEquals("CANCELLED", JSON.readTree(store.get("rec.3.job.3-11-1.3-11-1-11.check")).get("state").asText());
        assertNull(Walk.goOn(d));
    }

    @Test
    void aCancelPastOneAtomicBatchEndsTheRestWithAGoOn() throws Exception {
        String job = chain(1100);
        position = 2000;
        Decision first = operator("cancel", "3-1-1");
        assertEquals(Decision.BATCH_RECORDS, first.records().size(), "the root and 997 below, the outcome and the head");
        assertEquals(new Decision.GoOn("3-998-1", 2000, "3-999-1"), Walk.goOn(first), "the last ended and the first left");
        assertEquals("3-998-1:2000", Walk.goOn(first).id());
        assertEquals("ACTIVE", instance("3-999-1", "chain").get("state").asText());
        Decision rest = goOn(Walk.goOn(first));
        assertEquals("carried out", rest.result());
        for (int k = 1; k <= 1100; k++) {
            assertEquals("TERMINATED", instance("3-" + k + "-1", "chain").get("state").asText(), "3-" + k + "-1");
        }
        assertEquals("CANCELLED", JSON.readTree(store.get(job)).get("state").asText());
        assertNull(Walk.goOn(rest));
        assertEquals("BUS_INVALID_STATE", outcome(goOn(Walk.goOn(first))).get("code").asText(), "nothing left to end");
    }

    @Test
    void aCancelsGoOnEndsTheRestThoughTheInstancesTheCancelEndedWereRemoved() throws Exception {
        String job = chain(1100);
        position = 2000;
        Decision first = operator("cancel", "3-1-1");
        // An outside service removes the Terminated instances before the go on is decided.
        for (int k = 1; k <= 998; k++) store.remove("rec.3.inst.3-" + k + "-1.chain");
        Decision rest = goOn(Walk.goOn(first));
        assertEquals("carried out", rest.result());
        for (int k = 999; k <= 1100; k++) {
            assertEquals("TERMINATED", instance("3-" + k + "-1", "chain").get("state").asText(), "3-" + k + "-1");
        }
        assertEquals("CANCELLED", JSON.readTree(store.get(job)).get("state").asText());
    }

    @Test
    void aCancelsGoOnTheBrokerRefusesForGoodMakesTheFirstInstanceOfItsChainFaulted() throws Exception {
        chain(1100);
        position = 2000;
        Decision.GoOn goOn = Walk.goOn(operator("cancel", "3-1-1"));
        byte[] body = bytes(JSON.createObjectNode().put("instance", goOn.instance()).put("revision", goOn.revision())
                .put("below", goOn.below()));
        Found found = Reads.found(3, Decide.needs(3, "cmd.3.go-on.n1", body, LIMITS), store.versions, store, Store.NO_CLOCK);
        Decision d = Decide.unwritable(3, 2001, "cmd.3.go-on.n1", store.head, LIMITS, found);
        assertEquals("rec.3.inst.3-999-1.chain", d.records().get(0).subject());
        assertEquals("FAULTED", JSON.readTree(d.records().get(0).data()).get("state").asText());
        assertEquals("SYS_FOLD_UNPROCESSABLE", outcome(d).get("code").asText());
    }

    @Test
    void aCalledInstanceFaultedNeverMovesItsCallerAndACancelOfTheRootEndsBothWithItsOpenJob() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        // Faulted by an error the decision did not foresee, it keeps what it was.
        ObjectNode faulted = (ObjectNode) instance("3-10-2", "billing");
        faulted.put("state", "FAULTED").set("fault", JSON.createObjectNode().put("code", "SYS_FOLD_UNPROCESSABLE")
                .put("reason", "The engine met an error it did not foresee"));
        store.put("rec.3.inst.3-10-2.billing", bytes(faulted));
        assertEquals("refused", done("3-10-2", "Charge", "3-10-2-10", "charge", null).result(), "it never ends");
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("ACTIVE", caller.get("state").asText());
        assertEquals("Pay", caller.get("step").asText(), "nothing moves its caller");
        Decision d = operator("cancel", "3-10-1");
        assertEquals("carried out", d.result());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.inst.3-10-2.billing", "rec.3.job.3-10-2.3-10-2-10.charge",
                "rec.3.out.operator-1.12", "rec.3.head"), subjects(d));
        assertEquals("TERMINATED", instance("3-10-1", "orders").get("state").asText());
        assertEquals("TERMINATED", instance("3-10-2", "billing").get("state").asText());
        assertEquals("CANCELLED", JSON.readTree(store.get("rec.3.job.3-10-2.3-10-2-10.charge")).get("state").asText());
        assertNull(Walk.goOn(d));
    }

    @Test
    void aCancelOfARootEndsACalledInstanceWhoseRecordCouldNotBeReadAndReachesNothingItCalled() throws Exception {
        // Faulted from a record it could not read, as the engine writes it: its identity and workflow, which its
        // subject
        // names, and no data, version, step or call; and a record that cannot be read at all.
        String engineWrote = "{\"kind\":\"instance\",\"id\":\"3-10-2\",\"workflow\":\"mid\",\"data\":{},\"state\":\"FAULTED\","
                + "\"revision\":11,\"fault\":{\"code\":\"SYS_FOLD_UNPROCESSABLE\","
                + "\"reason\":\"The engine could not read the instance's record\"}}";
        for (String mid : List.of(engineWrote, "not json")) {
            store();
            store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null), END);
            store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null), END);
            store.load("leaf", 1, CHECK, END);
            goOn(Walk.goOn(start("root")));
            byte[] leafJob = store.get("rec.3.job.3-11-1.3-11-1-11.check");
            store.put("rec.3.inst.3-10-2.mid", mid.getBytes(StandardCharsets.UTF_8));
            Decision d = operator("cancel", "3-10-1");
            assertEquals("carried out", d.result(), mid);
            assertEquals(List.of("rec.3.inst.3-10-1.root", "rec.3.inst.3-10-2.mid", "rec.3.out.operator-1.12", "rec.3.head"),
                    subjects(d), "what it called, which only its record names, is not reached");
            assertEquals("TERMINATED", instance("3-10-1", "root").get("state").asText());
            JsonNode ended = instance("3-10-2", "mid");
            assertEquals("TERMINATED", ended.get("state").asText(), mid);
            assertEquals("3-10-2", ended.get("id").asText());
            assertEquals("mid", ended.get("workflow").asText(), "from what its subject names");
            assertEquals(List.of(), WireContract.errors("Instance", bytes(ended)), mid);
            assertEquals("ACTIVE", instance("3-11-1", "leaf").get("state").asText());
            assertArrayEquals(leafJob, store.get("rec.3.job.3-11-1.3-11-1-11.check"), "its job is not reached");
        }
    }

    @Test
    void aCancelOfARootCancelsTheOpenJobOfACalledInstanceWhoseRecordCouldNotBeRead() throws Exception {
        // Its record names no step, and an instance has at most one open job: that job is its step's. A finished one
        // stays as it is, and so does one whose record cannot be read.
        String engineWrote = "{\"kind\":\"instance\",\"id\":\"3-10-2\",\"workflow\":\"billing\",\"data\":{},"
                + "\"state\":\"FAULTED\",\"revision\":11,\"fault\":{\"code\":\"SYS_FOLD_UNPROCESSABLE\","
                + "\"reason\":\"The engine could not read the instance's record\"}}";
        String subject = "rec.3.job.3-10-2.3-10-2-10.charge";
        for (String called : List.of(engineWrote, "not json")) {
            for (String job : List.of("as it is", "DONE", "not json")) {
                store();
                store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null), END);
                store.load("billing", 1, CHARGE, END);
                start("orders");
                ObjectNode read = (ObjectNode) JSON.readTree(store.get(subject));
                if (job.equals("DONE")) store.put(subject, bytes(read.put("state", "DONE")));
                if (job.equals("not json")) store.put(subject, job.getBytes(StandardCharsets.UTF_8));
                byte[] before = store.get(subject);
                store.put("rec.3.inst.3-10-2.billing", called.getBytes(StandardCharsets.UTF_8));
                Decision d = operator("cancel", "3-10-1");
                String what = called + ", its job " + job;
                assertEquals("carried out", d.result(), what);
                assertEquals("TERMINATED", instance("3-10-2", "billing").get("state").asText(), what);
                if (job.equals("as it is")) {
                    assertEquals("CANCELLED", JSON.readTree(store.get(subject)).get("state").asText(), what);
                } else {
                    assertArrayEquals(before, store.get(subject), what);
                }
            }
        }
    }

    @Test
    void aCancelDownAChainEndsAtAnInstanceWhoseCalledInstanceIsNoInstanceIdentity() throws Exception {
        // The last holds an identity and more: the whole text is held to the form.
        for (String link : List.of("*", ">", "3-11", "3-11-1.*")) {
            store();
            store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null), END);
            store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null), END);
            store.load("leaf", 1, CHECK, END);
            goOn(Walk.goOn(start("root")));
            byte[] leafJob = store.get("rec.3.job.3-11-1.3-11-1-11.check");
            // Written last: a store asked by a subject with a wildcard gives its latest record that matches.
            store.put("rec.3.inst.3-10-2.mid", bytes(((ObjectNode) instance("3-10-2", "mid")).put("calledInstance", link)));
            Decision d = operator("cancel", "3-10-1");
            assertEquals("carried out", d.result(), link);
            assertEquals(List.of("rec.3.inst.3-10-1.root", "rec.3.inst.3-10-2.mid", "rec.3.out.operator-1.12", "rec.3.head"),
                    subjects(d), link + ": nothing is read or written by the text");
            JsonNode ended = instance("3-10-2", "mid");
            assertEquals("TERMINATED", ended.get("state").asText(), link);
            assertFalse(ended.has("step") || ended.has("calledInstance"), link + ": from what its subject names");
            assertEquals("ACTIVE", instance("3-11-1", "leaf").get("state").asText(), link);
            assertArrayEquals(leafJob, store.get("rec.3.job.3-11-1.3-11-1-11.check"), link + ": its job is not reached");
        }
    }

    @Test
    void aCancelDownAChainEndsAtAnInstanceWhoseCallingInstanceIsNoInstanceIdentityAndReachesNothingItCalled()
            throws Exception {
        // Its record names what it called, in its form, and is not read in part: a record not in its form is one the
        // cancel cannot read. The last text holds an identity and more.
        for (String link : List.of("*", "3-10", "3-10-1.*")) {
            store();
            store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null), END);
            store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null), END);
            store.load("leaf", 1, CHECK, END);
            goOn(Walk.goOn(start("root")));
            byte[] leaf = store.get("rec.3.inst.3-11-1.leaf");
            byte[] leafJob = store.get("rec.3.job.3-11-1.3-11-1-11.check");
            store.put("rec.3.inst.3-10-2.mid", bytes(((ObjectNode) instance("3-10-2", "mid")).put("callingInstance", link)));
            Decision d = operator("cancel", "3-10-1");
            assertEquals("carried out", d.result(), link);
            assertEquals(List.of("rec.3.inst.3-10-1.root", "rec.3.inst.3-10-2.mid", "rec.3.out.operator-1.12", "rec.3.head"),
                    subjects(d), link + ": what it called is not reached");
            JsonNode ended = instance("3-10-2", "mid");
            assertEquals("TERMINATED", ended.get("state").asText(), link);
            assertFalse(ended.has("step") || ended.has("calledInstance") || ended.has("callingInstance"),
                    link + ": from what its subject names");
            assertArrayEquals(leaf, store.get("rec.3.inst.3-11-1.leaf"), link + ": the instance it called is as it was");
            assertArrayEquals(leafJob, store.get("rec.3.job.3-11-1.3-11-1-11.check"), link + ": its job is not reached");
        }
    }

    @Test
    void aGoOnForAnInstanceWhoseRecordCannotBeReadMakesItFaulted() throws Exception {
        for (String how : List.of("not json", "a callingInstance that is no instance identity")) {
            store();
            store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null), END);
            store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null), END);
            store.load("leaf", 1, CHECK, END);
            Decision first = start("root");
            assertEquals("3-10-2", Walk.goOn(first).instance(), "the go on names the called instance");
            store.put("rec.3.inst.3-10-2.mid", how.equals("not json") ? how.getBytes(StandardCharsets.UTF_8)
                    : bytes(((ObjectNode) instance("3-10-2", "mid")).put("callingInstance", "3-10")));
            Decision d = goOn(Walk.goOn(first));
            assertEquals("refused", d.result(), how);
            assertEquals("SYS_FOLD_UNPROCESSABLE", outcome(d).get("code").asText(), how);
            JsonNode faulted = instance("3-10-2", "mid");
            assertEquals("FAULTED The engine could not read the instance's record", faulted.get("state").asText() + " "
                    + faulted.path("fault").path("reason").asText(), how);
        }
    }

    @Test
    void aCalledInstancesEndWhoseCallersRecordHoldsALinkThatIsNoInstanceIdentityMakesItFaulted() throws Exception {
        for (String field : List.of("calledInstance", "callingInstance")) {
            for (String link : List.of("*", ">", "3-10")) {
                String what = field + " " + link;
                store();
                store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null), END);
                store.load("billing", 1, CHARGE, END);
                start("orders");
                byte[] caller = bytes(((ObjectNode) instance("3-10-1", "orders")).put(field, link));
                store.put("rec.3.inst.3-10-1.orders", caller);
                Decision d = done("3-10-2", "Charge", "3-10-2-10", "charge", null);
                assertEquals("refused", d.result(), what);
                assertEquals("SYS_FOLD_UNPROCESSABLE", outcome(d).get("code").asText(), what);
                assertEquals("FAULTED", instance("3-10-2", "billing").get("state").asText(), what);
                assertArrayEquals(caller, store.get("rec.3.inst.3-10-1.orders"), what + ": the caller's record is left as it is");
            }
        }
    }

    @Test
    void aRetryAfterANewerVersionOfTheCalledWorkflowWasLoadedCallsTheLatestAndANumberedCallKeepsItsNumber()
            throws Exception {
        Decision.Limits narrow = Decision.Limits.of(256 * 1024, 80, 2048, 255, 1024 * 1024);
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "p:" + "y".repeat(60)), END);
        store.load("pinned", 1, call("Pay", "billing", Step.Binding.NUMBER, 1L, null, "p:" + "y".repeat(60)), END);
        store.load("billing", 1, CHARGE, END);
        String data = "{\"requestId\":\"r\",\"data\":{\"a\":" + LONG + "}}";
        String done = "\",\"step\":\"Charge\",\"try\":1,\"data\":{\"p\":" + LONG + "}}";
        start("orders", data, narrow);
        decide("cmd.3.done.worker-1.charge", "{\"instance\":\"3-10-2\",\"job\":\"3-10-2-10" + done, narrow);
        start("pinned", data, narrow);
        decide("cmd.3.done.worker-1.charge", "{\"instance\":\"3-12-2\",\"job\":\"3-12-2-12" + done, narrow);
        for (String[] caller : new String[][] {{"3-10-1", "orders"}, {"3-12-1", "pinned"}}) {
            assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", instance(caller[0], caller[1]).get("incident").get("code").asText());
        }
        store.load("billing", 2, CHARGE, END);
        // The retry makes the call again, reading the version as every call does.
        assertEquals("carried out", decide("cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}", narrow).result());
        assertEquals("3-14-1", instance("3-10-1", "orders").get("calledInstance").asText());
        assertEquals(2, instance("3-14-1", "billing").get("version").asLong(), "the latest, loaded after the first call");
        assertEquals("carried out", decide("cmd.3.retry.operator-1", "{\"instance\":\"3-12-1\"}", narrow).result());
        assertEquals("3-15-1", instance("3-12-1", "pinned").get("calledInstance").asText());
        assertEquals(1, instance("3-15-1", "billing").get("version").asLong(), "the version its number names");
    }

    @Test
    void aLiftAtACallMovesOnOneWhoseCallEndedMakesACallNotYetMadeAndLeavesAnIncident() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "paid:paid"), END);
        store.load("billing", 1, CHARGE, END);
        start("orders");
        operator("restrict", "3-10-1");
        done("3-10-2", "Charge", "3-10-2-10", "charge", "\"paid\":" + TRUE);
        assertEquals("carried out", operator("lift", "3-10-1").result());
        assertEquals("COMPLETE", instance("3-10-1", "orders").get("state").asText());
        assertEquals("{\"paid\":" + TRUE + "}", instance("3-10-1", "orders").get("data").toString());
        // A call not yet made, whose go on came while its instance was restricted, is made at the lift.
        store.load("chain", 1, call("Again", "chain", Step.Binding.LATEST, null), END);
        Decision chained = start("chain");
        operator("restrict", "3-14-2");
        assertEquals("refused", goOn(Walk.goOn(chained)).result());
        operator("lift", "3-14-2");
        assertEquals("3-17-1", instance("3-14-2", "chain").get("calledInstance").asText());
        // A call step in Incident stays so until a retry.
        store.load("lost", 1, call("Pay", "missing", Step.Binding.LATEST, null), END);
        start("lost");
        operator("restrict", "3-18-1");
        operator("lift", "3-18-1");
        JsonNode lost = instance("3-18-1", "lost");
        assertEquals("ACTIVE", lost.get("state").asText());
        assertEquals("VAL_CALLEE_VERSION_ABSENT", lost.get("incident").get("code").asText());
        assertFalse(lost.has("calledInstance"));
    }

    @Test
    void aRestrictedCallingInstanceHoldsTheResultsAtOnceAndMovesOnAtTheLiftThoughItsCalledInstanceWasRemoved()
            throws Exception {
        store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null, null, "r:r"), END);
        store.load("mid", 1, call("Leaf", "leaf", Step.Binding.LATEST, null, null, "r:r"), END);
        store.load("leaf", 1, CHECK, END);
        goOn(Walk.goOn(start("root")));
        operator("restrict", "3-10-1");
        Decision ended = done("3-11-1", "Check", "3-11-1-11", "check", "\"r\":" + LONG);
        assertNull(Walk.goOn(ended), "a restricted calling instance moves on at the lift");
        JsonNode root = instance("3-10-1", "root");
        assertEquals("RESTRICTED", root.get("state").asText());
        assertEquals("Mid", root.get("step").asText());
        assertEquals("{\"r\":" + LONG + "}", root.get("data").toString(), "it holds the results once mid ends");
        // An outside service removes the finished instances before the lift.
        store.remove("rec.3.inst.3-11-1.leaf");
        store.remove("rec.3.inst.3-10-2.mid");
        operator("lift", "3-10-1");
        root = instance("3-10-1", "root");
        assertEquals("COMPLETE", root.get("state").asText());
        assertEquals("{\"r\":" + LONG + "}", root.get("data").toString());
    }

    // ---- a call and a gateway ------------------------------------------------------------------------------------------

    /** Goes to Charge when {@code paid} is true, to the end when it is false. */
    private static final Step PAID = Step.gateway("Paid", List.of(Walk.path("yes", "Charge", "${paid}"),
            Walk.path("no", "End", null)), "no");

    @Test
    void aCalledWorkflowWhoseFirstStepIsAGatewayMovesOnFromItOrIsIncidentAtItWhileItsCallerWaits() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, "a:paid", null), END);
        store.load("billing", 1, PAID, CHARGE, END);
        start("orders", "{\"requestId\":\"r\",\"data\":{\"a\":" + TRUE + "}}", LIMITS);
        assertEquals("Charge", instance("3-10-2", "billing").get("step").asText());
        start("orders", "{\"requestId\":\"r\",\"data\":{\"a\":" + TRUE.replace("true", "false") + "}}", LIMITS);
        assertEquals("COMPLETE", instance("3-11-2", "billing").get("state").asText());
        assertEquals("COMPLETE", instance("3-11-1", "orders").get("state").asText(), "its end moves the caller on at once");
        start("orders");
        JsonNode called = instance("3-12-2", "billing");
        assertEquals("Paid BUS_CONDITION_NO_VALUE", called.get("step").asText() + " "
                + called.get("incident").get("code").asText());
        JsonNode caller = instance("3-12-1", "orders");
        assertEquals("Pay 3-12-2", caller.get("step").asText() + " " + caller.get("calledInstance").asText());
        assertFalse(caller.has("incident"));
    }

    @Test
    void aCalledInstancesEndMovesItsCallerThroughAGatewayOnTheItemsItGave() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "r:paid"), PAID, CHARGE, END);
        store.load("billing", 1, CHECK, END);
        start("orders");
        done("3-10-2", "Check", "3-10-2-10", "check", "\"r\":" + TRUE);
        JsonNode caller = instance("3-10-1", "orders");
        assertEquals("Charge", caller.get("step").asText());
        assertFalse(caller.has("calledInstance"));
        // An item of another kind: the caller is Incident at the gateway, the call behind it.
        start("orders");
        done("3-12-2", "Check", "3-12-2-12", "check", "\"r\":" + TEXT);
        caller = instance("3-12-1", "orders");
        assertEquals("Paid ACTIVE BUS_CONDITION_NO_VALUE", caller.get("step").asText() + " " + caller.get("state").asText()
                + " " + caller.get("incident").get("code").asText());
        assertFalse(caller.has("calledInstance"));
        assertEquals("COMPLETE", instance("3-12-2", "billing").get("state").asText());
    }

    @Test
    void aLiftAndAGoOnMoveACallingInstanceThroughAGateway() throws Exception {
        store.load("orders", 1, call("Pay", "billing", Step.Binding.LATEST, null, null, "r:paid"), PAID, CHARGE, END);
        store.load("billing", 1, CHECK, END);
        start("orders");
        operator("restrict", "3-10-1");
        done("3-10-2", "Check", "3-10-2-10", "check", "\"r\":" + TRUE);
        assertEquals("Pay", instance("3-10-1", "orders").get("step").asText());
        operator("lift", "3-10-1");
        assertEquals("Charge", instance("3-10-1", "orders").get("step").asText());
        // A second calling instance of one decision moves on with the go on, through its gateway.
        store.load("root", 1, call("Mid", "mid", Step.Binding.LATEST, null, null, "r:paid"), PAID, CHARGE, END);
        store.load("mid", 1, call("Leaf", "billing", Step.Binding.LATEST, null, null, "r:r"), END);
        Decision started = start("root");
        goOn(Walk.goOn(started));
        Decision ended = done("3-15-1", "Check", "3-15-1-15", "check", "\"r\":" + TRUE);
        assertEquals("Mid", instance("3-14-1", "root").get("step").asText());
        goOn(Walk.goOn(ended));
        assertEquals("Charge", instance("3-14-1", "root").get("step").asText());
    }

    // ---- commands --------------------------------------------------------------------------------------------------

    private static final String LONG = "{\"type\":\"Long\",\"value\":5}";
    private static final String TEXT = "{\"type\":\"String\",\"value\":\"x\"}";
    private static final String TRUE = "{\"type\":\"Boolean\",\"value\":true}";

    private Decision decide(String subject, String body, Decision.Limits limits) throws Exception {
        return store.decide(position++, subject, body, limits);
    }

    private Decision start(String workflow) throws Exception {
        return start(workflow, "{\"requestId\":\"r\"}", LIMITS);
    }

    private Decision start(String workflow, String body, Decision.Limits limits) throws Exception {
        return decide("cmd.3.start.caller-1." + workflow, body, limits);
    }

    private Decision done(String instance, String step, String job, String type, String data) throws Exception {
        return decide("cmd.3.done.worker-1." + type, "{\"instance\":\"" + instance + "\",\"step\":\"" + step
                + "\",\"job\":\"" + job + "\",\"try\":1" + (data == null ? "" : ",\"data\":{" + data + "}") + "}", LIMITS);
    }

    private Decision operator(String kind, String instance) throws Exception {
        return decide("cmd.3." + kind + ".operator-1", "{\"instance\":\"" + instance + "\"}", LIMITS);
    }

    private Decision goOn(Decision.GoOn goOn) throws Exception {
        return decide("cmd.3.go-on.n1", "{\"instance\":\"" + goOn.instance() + "\",\"revision\":" + goOn.revision()
                + (goOn.below() == null ? "" : ",\"below\":\"" + goOn.below() + "\"") + "}", LIMITS);
    }

    /**
     * A chain of {@code depth} instances, as a workflow that calls itself makes it, its last at a task with its job
     * Waiting; the subject of that job.
     */
    private String chain(int depth) {
        for (int k = 1; k <= depth; k++) {
            ObjectNode node = ReadsTest.instance("3-" + k + "-1", "chain", "ACTIVE", k < depth ? "3-" + (k + 1) + "-1" : null);
            if (k > 1) node.put("callingInstance", "3-" + (k - 1) + "-1");
            if (k == depth) node.put("step", "Check");
            store.put("rec.3.inst.3-" + k + "-1.chain", bytes(node));
        }
        String job = "rec.3.job.3-" + depth + "-1.3-" + depth + "-1-" + depth + ".check";
        store.put(job, bytes(JSON.createObjectNode().put("kind", "job").put("id", "3-" + depth + "-1-" + depth)
                .put("instance", "3-" + depth + "-1").put("workflow", "chain").put("version", 1).put("step", "Check").put("type", "check").put("try", 1)
                .put("triesLeft", 3).put("state", "WAITING").put("revision", depth).set("data", JSON.createObjectNode())));
        return job;
    }

    // ---- records ---------------------------------------------------------------------------------------------------

    private JsonNode instance(String id, String workflow) throws Exception {
        return JSON.readTree(store.get("rec.3.inst." + id + "." + workflow));
    }

    private static JsonNode outcome(Decision d) throws Exception {
        return JSON.readTree(d.records().get(d.records().size() - 2).data());
    }

    private static List<String> subjects(Decision d) {
        return d.records().stream().map(Record::subject).toList();
    }

    /** A call step; {@code in} and {@code out} are one copy each, {@code source:target}, or null for none. */
    private static Step call(String id, String workflow, Step.Binding binding, Long version, String in, String out) {
        return Step.call(id, workflow, binding, version, copies(in), copies(out));
    }

    private static Step call(String id, String workflow, Step.Binding binding, Long version) {
        return Step.call(id, workflow, binding, version);
    }

    private static List<Step.Copy> copies(String copy) {
        if (copy == null) return List.of();
        String[] names = copy.split(":");
        return List.of(new Step.Copy(names[0], names[1]));
    }
}
