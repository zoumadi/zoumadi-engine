// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static com.threeai.zoumadi.engine.part.Forms.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An error's path: which error event of a step catches an error, what a catch writes and where it moves the instance,
 * and what becomes of an error no event catches or whose catch is not made.
 */
class ErrorDecisionTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Step CHECK = Step.task("Check", "check", 3, WAIT).to("End");
    private static final Step RECOVER = Step.task("Recover", "recover", 3, WAIT).to("End");
    private static final Step END = Step.end("End");
    private static final String NULL = "{\"type\":\"Null\",\"value\":null}";

    private static Step.Catch event(String id, String code, String to) {
        return new Step.Catch(id, code, to, null, null);
    }

    private static Step.Parameter parameter(String name, String body) {
        return new Step.Parameter(name, body);
    }

    private static Decision.Limits instanceLimit(int bytes) {
        return Decision.Limits.of(256 * 1024, bytes, 2048, 255, 1024 * 1024);
    }

    // ---- Which event of the job's task catches ---------------------------------------------------------------------

    @Test
    void theEventWithTheErrorsCodeCatchesItAndOtherwiseTheOneThatCatchesEveryCode() throws Exception {
        Step.Catch coded = event("Coded", "REFUSED", "ByCode");
        Step.Catch any = event("Any", null, "ByAny");
        assertEquals("ByCode", after(List.of(any, coded), "REFUSED"));
        assertEquals("ByAny", after(List.of(any, coded), "OTHER"));
        assertEquals("ByCode", after(List.of(coded), "REFUSED"));
        assertEquals("Check BUS_UNHANDLED_BPMN_ERROR", after(List.of(coded), "OTHER"));
        assertEquals("ByAny", after(List.of(any), "OTHER"));
        assertEquals("Check BUS_UNHANDLED_BPMN_ERROR", after(List.of(), "REFUSED"));
        // A code is compared as text, whole.
        assertEquals("Check BUS_UNHANDLED_BPMN_ERROR", after(List.of(coded), "refused"));
        assertEquals("Check BUS_UNHANDLED_BPMN_ERROR", after(List.of(coded), "REFUSED "));
    }

    /** Where an instance stands, and its incident's code when it has one, after its task with {@code events} met the error. */
    private static String after(List<Step.Catch> events, String code) throws Exception {
        Walk walk = new Walk(CHECK.catching(events), Step.task("ByCode", "code", 3, WAIT).to("End"),
                Step.task("ByAny", "any", 3, WAIT).to("End"), END);
        walk.start("");
        walk.error(code, null, null);
        JsonNode instance = walk.instance();
        return instance.get("step").asText() + (instance.has("incident") ? " " + instance.get("incident").get("code").asText()
                : "");
    }

    // ---- The catch is made -----------------------------------------------------------------------------------------

    @Test
    void aCatchOnTheJobsTaskWritesTheWorkersDataTheCodeAndTheDetailThenTheOutputsAndMovesTheInstanceOn() throws Exception {
        Step task = CHECK.with(List.of(parameter("in", "input"), parameter("only", "input")),
                List.of(parameter("seen", "${refusal}"), parameter("fromData", "${extra}"), parameter("later", "${seen}"),
                        parameter("fromWorker", "${in}"), parameter("fromInput", "${only}"), parameter("reason", "${why}")))
                .catching(List.of(new Step.Catch("Refused", "REFUSED", "Recover", "refusal", "why")));
        Walk walk = new Walk(task, RECOVER, END);
        walk.start("\"a\":" + Walk.number(2));
        String caught = walk.job().get("id").asText();
        Decision d = walk.error("REFUSED", "no credit", "\"extra\":" + Walk.number(1) + ",\"in\":" + Walk.text("worker")
                + ",\"refusal\":" + Walk.text("the worker's") + ",\"why\":" + Walk.number(5));
        JsonNode data = walk.instance().get("data");
        assertEquals(Walk.number(2) + " " + Walk.number(1), data.get("a") + " " + data.get("extra"), "the worker's data");
        assertEquals(Walk.text("REFUSED"), data.get("refusal").toString(), "the code over the worker's item of its name");
        assertEquals(Walk.text("no credit"), data.get("why").toString(), "the detail over the worker's item of its name");
        assertEquals(Walk.text("REFUSED"), data.get("seen").toString(), "an output that names the code item reads the code");
        assertEquals(Walk.text("no credit"), data.get("reason").toString());
        assertEquals(Walk.number(1), data.get("fromData").toString(), "the worker's item of a name no input has");
        assertEquals(Walk.text("REFUSED"), data.get("later").toString(), "an output written before it");
        assertEquals(Walk.text("worker"), data.get("fromWorker").toString(), "an input's name, which the worker sent");
        assertEquals(Walk.text("input"), data.get("fromInput").toString(), "an input's name, which the worker did not send");
        assertFalse(data.has("in") || data.has("only"), "an item under an input's name is not the instance's");
        // The instance moved along the event's path, and its job is Error caught with the error, no try spent.
        assertEquals("Recover ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
        assertFalse(walk.instance().has("incident"));
        assertEquals(List.of("recover"), d.issued());
        assertEquals(List.of(), d.raised());
        JsonNode job = walk.job(caught);
        assertEquals("ERROR_CAUGHT 1 3", job.get("state").asText() + " " + job.get("try") + " " + job.get("triesLeft"));
        assertEquals("{\"errorCode\":\"REFUSED\",\"errorDetail\":\"no credit\"}", job.get("error").toString());
        assertFalse(job.has("incident"));
        assertEquals("Recover WAITING", walk.job().get("step").asText() + " " + walk.job().get("state").asText());
    }

    @Test
    void anErrorsCodeDetailAndDataThatReadAsExpressionsAreCarriedAsTheTextTheyAre() throws Exception {
        // Only a workflow's text is an expression. Were an error's code, its detail or an item of its data worked out,
        // it would give the item secret, or true; and a code is compared whole, as the text it is.
        for (String text : List.of("${secret}", "#{secret}", "${secret == 'hidden'}")) {
            Step task = CHECK.with(List.of(), List.of(parameter("fromCode", "${code}"), parameter("fromDetail", "${detail}"),
                            parameter("fromData", "${r}")))
                    .catching(List.of(event("Hidden", "hidden", "Recover"), event("True", "true", "Recover"),
                            new Step.Catch("Named", text, "End", "code", "detail")));
            Walk walk = new Walk(task, RECOVER, END);
            walk.start("\"secret\":" + Walk.text("hidden"));
            walk.error(text, text, "\"r\":" + Walk.text(text));
            JsonNode data = walk.instance().get("data");
            for (String item : List.of("code", "detail", "r", "fromCode", "fromDetail", "fromData")) {
                assertEquals(Walk.text(text), data.get(item).toString(), item + " of " + text);
            }
            assertEquals("End complete", walk.at(), "the event that names the code as its text caught it: " + text);
            assertFalse(walk.instance().has("incident"), text);
        }
    }

    @Test
    void anErrorWithNoDetailWritesTheNullWithNoTypeAndAnEventThatNamesNoItemWritesNeither() throws Exception {
        Walk walk = new Walk(CHECK.catching(List.of(new Step.Catch("Any", null, "End", "code", "detail"))), END);
        walk.start("");
        String caught = walk.job().get("id").asText();
        walk.error("X", null, null);
        assertEquals("{\"code\":" + Walk.text("X") + ",\"detail\":" + NULL + "}", walk.instance().get("data").toString());
        assertEquals("End complete", walk.at());
        assertEquals("{\"errorCode\":\"X\"}", walk.job(caught).get("error").toString());
        Walk bare = new Walk(CHECK.catching(List.of(event("E", "X", "End"))), END);
        bare.start("\"a\":" + Walk.number(1));
        bare.error("X", "d", "\"b\":" + Walk.number(2));
        assertEquals("{\"a\":" + Walk.number(1) + ",\"b\":" + Walk.number(2) + "}", bare.instance().get("data").toString());
    }

    @Test
    void aCodeItemUnderAnInputsNameIsWrittenAndAnOutputThatNamesItReadsAsEveryInputsName() throws Exception {
        Step task = CHECK.with(List.of(parameter("in", "input")), List.of(parameter("o", "${in}")))
                .catching(List.of(new Step.Catch("E", "X", "End", "in", null)));
        Walk sent = new Walk(task, END);
        sent.start("");
        sent.error("X", null, "\"in\":" + Walk.text("worker"));
        assertEquals(Walk.text("X") + " " + Walk.text("worker"), sent.instance().get("data").get("in") + " "
                + sent.instance().get("data").get("o"));
        Walk none = new Walk(task, END);
        none.start("");
        none.error("X", null, null);
        assertEquals(Walk.text("X") + " " + Walk.text("input"), none.instance().get("data").get("in") + " "
                + none.instance().get("data").get("o"));
    }

    // ---- The catch is not made -------------------------------------------------------------------------------------

    @Test
    void anOutputOfACatchThatGivesNoValueIsAnIncidentThatKeepsTheErrorAndWritesNothing() throws Exception {
        Walk walk = new Walk(instanceLimit(200), CHECK.with(List.of(), List.of(parameter("ok", "1"),
                parameter("bad", "${refusal > 1}"))).catching(List.of(new Step.Catch("E", "REFUSED", "End", "refusal", null))),
                END);
        walk.start("\"a\":" + Walk.number(2));
        // Its instance would be over the instance limit too, which is then not checked.
        Decision d = walk.error("REFUSED", "d", "\"more\":" + Walk.text("x".repeat(300)));
        String cause = "{\"code\":\"BUS_PARAMETER_NO_VALUE\",\"output\":\"bad\",\"expression\":\"${refusal > 1}\","
                + "\"errorCode\":\"REFUSED\",\"errorDetail\":\"d\"";
        assertEquals(cause + ",\"job\":\"3-10-1-10\"}", Walk.incident(walk.instance()));
        assertEquals(cause + "}", Walk.incident(walk.job()));
        assertEquals("{\"a\":" + Walk.number(2) + "}", walk.instance().get("data").toString());
        assertEquals("Check INCIDENT 1 3", walk.at() + " " + walk.job().get("state").asText() + " " + walk.job().get("try")
                + " " + walk.job().get("triesLeft"));
        assertFalse(walk.job().has("error"));
        assertEquals(List.of(new Decision.Raised("BUS_PARAMETER_NO_VALUE", "3-10-1", "orders", "check")), d.raised());
        // A retry gives the job to a worker again, on a new try with the workflow's tries; its next report is decided anew.
        walk.operator("retry");
        assertEquals("WAITING 2 3 none", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft") + " " + Walk.incident(walk.instance()));
        walk.error("REFUSED", "d", null);
        assertEquals("INCIDENT 2 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
    }

    @Test
    void aCatchThatWouldTakeTheJobsInstanceOverTheInstanceLimitRefusesTheBusinessError() throws Exception {
        Step task = CHECK.catching(List.of(new Step.Catch("Any", null, "End", "code", null)));
        Walk walk = new Walk(instanceLimit(200), task, END);
        walk.start("\"a\":" + Walk.number(2));
        Decision d = walk.refusableError("X", null, "\"more\":" + Walk.text("x".repeat(300)));
        assertEquals("refused VAL_VARIABLE_MAP_TOO_LARGE", d.result() + " " + d.code());
        assertEquals(2, d.records().size(), "its outcome and the head");
        assertEquals("WAITING 1 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        assertEquals("Check {\"a\":" + Walk.number(2) + "}", walk.at() + " " + walk.instance().get("data"));
        // The code alone may take it over.
        Walk tight = new Walk(instanceLimit(("{\"a\":" + Walk.number(2) + "}").length() + 5), task, END);
        tight.start("\"a\":" + Walk.number(2));
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", tight.refusableError("X", null, null).code());
        // Within the limit the catch is made.
        walk.error("X", null, "\"more\":" + Walk.text("x".repeat(30)));
        assertEquals("End complete", walk.at());
    }

    @Test
    void aBusinessErrorNoEventCatchesIsAnIncidentAtItsJobAndNothingOfItsDataIsWritten() throws Exception {
        Walk walk = new Walk(CHECK.catching(List.of(event("E", "OTHER", "End"))), END);
        walk.start("\"a\":" + Walk.number(2));
        Decision d = walk.error("REFUSED", "d", "\"b\":" + Walk.number(1));
        String cause = "{\"code\":\"BUS_UNHANDLED_BPMN_ERROR\",\"errorCode\":\"REFUSED\",\"errorDetail\":\"d\"";
        assertEquals(cause + ",\"job\":\"3-10-1-10\"}", Walk.incident(walk.instance()));
        assertEquals(cause + "}", Walk.incident(walk.job()));
        assertEquals("Check {\"a\":" + Walk.number(2) + "}", walk.at() + " " + walk.instance().get("data"));
        assertEquals("INCIDENT 1 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        assertEquals(List.of(new Decision.Raised("BUS_UNHANDLED_BPMN_ERROR", "3-10-1", "orders", "check")), d.raised());
        // A retry makes the job Waiting on a new try; an error its event catches is then caught.
        walk.operator("retry");
        assertEquals("WAITING 2 3", walk.job().get("state").asText() + " " + walk.job().get("try") + " "
                + walk.job().get("triesLeft"));
        walk.error("OTHER", null, null);
        assertEquals("End complete", walk.at());
    }

    // ---- The report's own checks -----------------------------------------------------------------------------------

    @Test
    void aBusinessErrorsDataIsCheckedAsADonesBeforeAnyEventIsAsked() throws Exception {
        // No event catches: the data is refused all the same, and the job stays as it was.
        Walk walk = new Walk(CHECK, END);
        walk.start("");
        for (String data : List.of("\"when\":{\"type\":\"Date\",\"value\":\"tomorrow\"}",
                "\"odd\":{\"type\":\"Odd\",\"value\":1}", "\"\":" + Walk.text("a"), "\"a\":7")) {
            Decision done = walk.refusable(data);
            Decision error = walk.refusableError("X", null, data);
            assertEquals("refused " + done.code(), error.result() + " " + error.code(), data);
        }
        String reference = "{\"instance\":\"3-10-1\",\"step\":\"Check\",\"job\":\"3-10-1-10\",\"try\":1,\"errorCode\":\"X\"";
        assertEquals("VAL_ENVELOPE_UNDECODABLE", walk.decide("cmd.3.error.worker-1.check", reference + ",\"data\":[]}").code());
        Walk small = new Walk(Decision.Limits.of(300, 512 * 1024, 2048, 255, 1024 * 1024), CHECK, END);
        small.start("");
        assertEquals("VAL_PAYLOAD_TOO_LARGE", small.refusableError("X", null, "\"a\":" + Walk.text("x".repeat(300))).code());
        assertEquals("WAITING", walk.job().get("state").asText());
    }

    // ---- An error end event, and an error across calls ------------------------------------------------------------

    private static final String UNHANDLED = "{\"code\":\"BUS_UNHANDLED_BPMN_ERROR\",\"errorCode\":";
    private static final Step CHARGE = Step.task("Charge", "charge", 3, WAIT);
    private static final Step LOST = Step.end("Lost", new Step.EndError("LOST", "gone"));
    /** A call of billing whose event Refused catches LOST, writes the code and the detail and leads to Recover. */
    private static final Step PAY = call("Pay", "billing", "r:result")
            .catching(List.of(new Step.Catch("Refused", "LOST", "Recover", "code", "why"))).to("End");

    private Store store = new Store(3, new Head("n1", 1L, 9));
    private long position = 10;
    private Decision.Limits limits = Walk.LIMITS;

    @Test
    void anErrorEndEventsErrorWithNoInstanceAboveIsAnIncidentAtItAndARetryAsksItAgain() throws Exception {
        Walk walk = new Walk(CHECK.to("Lost"), LOST);
        walk.start("");
        Decision d = walk.done("\"a\":" + Walk.number(1));
        assertEquals("Lost ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
        assertEquals(UNHANDLED + "\"LOST\"}", Walk.incident(walk.instance()), "the code, and no job: the step has none");
        assertEquals("DONE", walk.job().get("state").asText());
        assertEquals(List.of(new Decision.Raised("BUS_UNHANDLED_BPMN_ERROR", "3-10-1", "orders", null)), d.raised());
        assertFalse(walk.instance().get("incident").get("reason").asText().contains("LOST"), "a reason echoes no code");
        // A retry asks the error again, and is carried out whatever it finds.
        Decision again = walk.operator("retry");
        assertEquals(UNHANDLED + "\"LOST\"}", Walk.incident(walk.instance()));
        assertEquals(List.of(new Decision.Raised("BUS_UNHANDLED_BPMN_ERROR", "3-10-1", "orders", null)), again.raised());
        assertEquals("DONE", walk.job().get("state").asText(), "the job of the step before stays as it is");
        // A start that reaches one at once: carried out, the instance at the event with its incident.
        Walk first = new Walk(LOST);
        first.start("");
        assertEquals("Lost ACTIVE " + UNHANDLED + "\"LOST\"}", first.at() + " " + first.instance().get("state").asText() + " "
                + Walk.incident(first.instance()));
    }

    @Test
    void anErrorEndEventsErrorIsCaughtOnTheCallStepThatCalledItsInstanceAndAGoOnMovesTheCatchingInstanceOn()
            throws Exception {
        caught();
        // The go on moves the instance along the event's path: its job, and nothing more to do after it.
        Decision on = goOn(store.goOns.get(0));
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.job.3-10-1.3-10-1-12.recover", "rec.3.out.n1.12",
                "rec.3.head"), subjects(on));
        assertEquals("Recover ACTIVE WAITING", at("3-10-1") + " " + job("3-10-1").get("state").asText());
        assertEquals(List.of("recover"), on.issued());
        assertEquals("refused BUS_INVALID_STATE", goOnRefused(store.goOns.get(0)));
    }

    /** A called instance reaches its error end event, and its caller's call step catches: the catch, checked. */
    private void caught() throws Exception {
        store.load("orders", 1, PAY, RECOVER, END);
        store.load("billing", 1, CHARGE, LOST);
        start("orders", "\"a\":" + Walk.number(2));
        Decision d = done("3-10-2", "\"r\":" + Walk.number(1));
        assertEquals(List.of("rec.3.inst.3-10-2.billing", "rec.3.job.3-10-2.3-10-2-10.charge", "rec.3.inst.3-10-1.orders",
                "rec.3.out.worker-1.11", "rec.3.head"), subjects(d));
        // The instance below the call step is Terminated at its error end event, its done's job Done.
        assertEquals("Lost TERMINATED none", at("3-10-2") + " " + Walk.incident(instance("3-10-2")));
        assertEquals("{\"r\":" + Walk.number(1) + "}", instance("3-10-2").get("data").toString());
        assertEquals("DONE", job("3-10-2").get("state").asText());
        // The catching instance stands Active at the error event, with the call's copies, the code and the detail,
        // its call link removed, no job and no incident; a go on names it.
        JsonNode caller = instance("3-10-1");
        assertEquals("Refused ACTIVE none", at("3-10-1") + " " + Walk.incident(caller));
        assertFalse(caller.has("calledInstance"));
        assertEquals("{\"a\":" + Walk.number(2) + ",\"result\":" + Walk.number(1) + ",\"code\":" + Walk.text("LOST")
                + ",\"why\":" + Walk.text("gone") + "}", caller.get("data").toString());
        assertEquals(new Decision.GoOn("3-10-1", 11), Walk.goOn(d));
        assertEquals(List.of(), d.raised());
        assertEquals(List.of(), d.issued(), "the decision moves nothing after the catch");
    }

    @Test
    void anInstanceAtAnErrorEventRefusesARetryStaysThereWhileRestrictedMovesOnAtTheLiftAndEndsWithItsRoot()
            throws Exception {
        caught();
        assertEquals("refused BUS_INVALID_STATE", refused(operator("retry", "3-10-1")), "its step has no incident");
        carriedOut(operator("restrict", "3-10-1"));
        assertEquals("refused BUS_INVALID_STATE", goOnRefused(store.goOns.get(0)), "the go on finds nothing to do");
        assertEquals("Refused RESTRICTED", at("3-10-1"));
        assertEquals("refused RES_INSTANCE_RESTRICTED", refused(operator("retry", "3-10-1")));
        Decision lift = carriedOut(operator("lift", "3-10-1"));
        assertEquals("Recover ACTIVE WAITING", at("3-10-1") + " " + job("3-10-1").get("state").asText());
        assertEquals(List.of("recover"), lift.issued());
        // A cancel of the root ends an instance at an error event as any instance.
        store = new Store(3, new Head("n1", 1L, 9));
        position = 10;
        caught();
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.out.operator-1.12", "rec.3.head"),
                subjects(carriedOut(operator("cancel", "3-10-1"))));
        assertEquals("Refused TERMINATED", at("3-10-1"));
        assertEquals("refused BUS_INVALID_STATE", goOnRefused(store.goOns.get(0)));
    }

    @Test
    void aBusinessErrorIsCaughtTwoCallsUpWithEachCallsCopiesAndEveryInstanceBelowEnds() throws Exception {
        store.load("root", 1, Step.call("Mid", "mid", Step.Binding.LATEST, null, List.of(),
                        List.of(new Step.Copy("m", "rootM"), new Step.Copy("x", "rootX")))
                .catching(List.of(new Step.Catch("Any", null, "Recover", "code", "detail"))).to("End"), RECOVER, END);
        store.load("mid", 1, call("Leaf", "leaf", "l:m"), END);
        // The task's output would give no value: a catch above the task works no output out.
        store.load("leaf", 1, Step.task("Work", "work", 3, WAIT).with(List.of(parameter("in", "input")),
                List.of(parameter("o", "${nope > 1}"))), END);
        carriedOut(start("root", ""));
        carriedOut(goOn(store.goOns.get(0)));
        assertEquals("Work ACTIVE", at("3-11-1"));
        Decision d = error("3-11-1", "E1", null, "\"l\":" + Walk.number(5) + ",\"in\":" + Walk.text("worker"));
        assertEquals(List.of("rec.3.inst.3-11-1.leaf", "rec.3.job.3-11-1.3-11-1-11.work", "rec.3.inst.3-10-2.mid",
                "rec.3.inst.3-10-1.root", "rec.3.out.worker-1.12", "rec.3.head"), subjects(d));
        // The worker's data first, an item under an input's name staying with the step.
        assertEquals("Work TERMINATED {\"l\":" + Walk.number(5) + "}", at("3-11-1") + " " + instance("3-11-1").get("data"));
        JsonNode job = job("3-11-1");
        assertEquals("ERROR_CAUGHT 1 3 {\"errorCode\":\"E1\"}", job.get("state").asText() + " " + job.get("try") + " "
                + job.get("triesLeft") + " " + job.get("error"));
        // Each passed call's copies from the lowest up, then the catching call's, the code and the detail.
        assertEquals("Leaf TERMINATED {\"m\":" + Walk.number(5) + "}", at("3-10-2") + " " + instance("3-10-2").get("data"));
        JsonNode top = instance("3-10-1");
        assertEquals("Any ACTIVE none", at("3-10-1") + " " + Walk.incident(top));
        assertEquals("{\"rootM\":" + Walk.number(5) + ",\"code\":" + Walk.text("E1") + ",\"detail\":" + NULL + "}",
                top.get("data").toString(), "an item a copy names that its source does not hold is not copied");
        assertFalse(top.has("calledInstance"));
        assertEquals(new Decision.GoOn("3-10-1", 12), Walk.goOn(d));
        assertEquals(List.of(), d.raised());
        carriedOut(goOn(Walk.goOn(d)));
        assertEquals("Recover ACTIVE", at("3-10-1"));
    }

    @Test
    void aCatchAboveThatWouldTakeTheJobsInstanceOverTheLimitRefusesAndOneThatWouldTakeAnInstanceAboveOverIsAnIncident()
            throws Exception {
        String pad = "\"pad\":" + Walk.text("p".repeat(170));
        limits = instanceLimit(300);
        store.load("root", 1, call("Pay", "billing", "big:big").catching(List.of(new Step.Catch("Any", null, "End", "code",
                null))), END);
        store.load("billing", 1, CHARGE, END);
        start("root", pad);
        // The job's own instance over the limit, and the one above it too: the report is refused, and nothing changes.
        Decision both = error("3-10-2", "E", "d", "\"big\":" + Walk.text("b".repeat(400)));
        assertEquals("refused VAL_VARIABLE_MAP_TOO_LARGE", refused(both));
        assertEquals(2, both.records().size(), "its outcome and the head");
        assertEquals("WAITING 1 3", state(job("3-10-2")));
        // The job's own instance within it, the instance above over it: an incident where the error arose.
        Decision above = carriedOut(error("3-10-2", "E", "d", "\"big\":" + Walk.text("b".repeat(120))));
        String cause = "{\"code\":\"VAL_VARIABLE_MAP_TOO_LARGE\",\"errorCode\":\"E\",\"errorDetail\":\"d\"";
        assertEquals(cause + "}", Walk.incident(job("3-10-2")));
        assertEquals(cause + ",\"job\":\"3-10-2-10\"}", Walk.incident(instance("3-10-2")));
        assertTrue(job("3-10-2").get("incident").get("reason").asText().contains("300"), "the reason names the limit");
        assertEquals("INCIDENT 1 3", state(job("3-10-2")));
        assertEquals("Charge ACTIVE {}", at("3-10-2") + " " + instance("3-10-2").get("data"), "nothing is written");
        assertEquals("Pay ACTIVE 10 {" + pad + "}", at("3-10-1") + " " + instance("3-10-1").get("revision") + " "
                + instance("3-10-1").get("data"), "nothing ends");
        assertEquals(List.of(new Decision.Raised("VAL_VARIABLE_MAP_TOO_LARGE", "3-10-2", "billing", "charge")), above.raised());
        // A retry makes the job Waiting on a new try with the workflow's tries, and asks no instance above.
        store.put("rec.3.inst.3-10-1.root", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("rec.3.inst.3-10-2.billing", "rec.3.job.3-10-2.3-10-2-10.charge", "rec.3.out.operator-1.13",
                "rec.3.head"), subjects(carriedOut(operator("retry", "3-10-2"))));
        assertEquals("WAITING 2 3 none", state(job("3-10-2")) + " " + Walk.incident(instance("3-10-2")));
    }

    @Test
    void anErrorEndEventWhoseErrorHasNoMessageWritesTheNullUnderTheDetailItem() throws Exception {
        store.load("orders", 1, PAY, RECOVER, END);
        store.load("billing", 1, CHARGE, Step.end("Gone", new Step.EndError("LOST", null)));
        start("orders", "\"a\":" + Walk.number(2));
        carriedOut(done("3-10-2", "\"r\":" + Walk.number(1)));
        assertEquals("Gone TERMINATED none", at("3-10-2") + " " + Walk.incident(instance("3-10-2")));
        assertEquals("Refused ACTIVE none", at("3-10-1") + " " + Walk.incident(instance("3-10-1")));
        assertEquals("{\"a\":" + Walk.number(2) + ",\"result\":" + Walk.number(1) + ",\"code\":" + Walk.text("LOST")
                + ",\"why\":" + NULL + "}", instance("3-10-1").get("data").toString());
    }

    @Test
    void anErrorEndEventsErrorIsCaughtTwoCallsUpPastACallWithNoEvent() throws Exception {
        store.load("root", 1, call("Mid", "mid", null).catching(List.of(new Step.Catch("Up", "LOST", "Recover", "code",
                "why"))).to("End"), RECOVER, END);
        store.load("mid", 1, call("Bill", "billing", null), END);
        store.load("billing", 1, CHARGE, LOST);
        carriedOut(start("root", ""));
        carriedOut(goOn(store.goOns.get(0)));
        assertEquals("Charge ACTIVE", at("3-11-1"));
        Decision d = carriedOut(done("3-11-1", ""));
        assertEquals("Lost TERMINATED", at("3-11-1"));
        assertEquals("Bill TERMINATED", at("3-10-2"));
        assertEquals("Up ACTIVE none", at("3-10-1") + " " + Walk.incident(instance("3-10-1")));
        assertEquals("{\"code\":" + Walk.text("LOST") + ",\"why\":" + Walk.text("gone") + "}",
                instance("3-10-1").get("data").toString());
        carriedOut(goOn(Walk.goOn(d)));
        assertEquals("Recover ACTIVE", at("3-10-1"));
    }

    @Test
    void theCodeAloneMayTakeTheCatchingInstanceOverTheLimitForABusinessErrorAndForAnErrorEndEvent() throws Exception {
        String pad = "\"pad\":" + Walk.text("p".repeat(170));
        limits = instanceLimit(("{" + pad + "}").length() + 10);
        store.load("root", 1, call("Pay", "billing", null).catching(List.of(new Step.Catch("Any", null, "End", "code",
                null))), END);
        store.load("billing", 1, CHARGE, LOST);
        start("root", pad);
        carriedOut(error("3-10-2", "E", null, null));
        assertEquals("{\"code\":\"VAL_VARIABLE_MAP_TOO_LARGE\",\"errorCode\":\"E\"}", Walk.incident(job("3-10-2")));
        assertEquals("Pay ACTIVE 10", at("3-10-1") + " " + instance("3-10-1").get("revision"));
        // The job is tried again and done: its instance reaches the error end event, whose catch is over the limit too.
        carriedOut(operator("retry", "3-10-2"));
        Decision d = carriedOut(done("3-10-2", ""));
        assertEquals("Lost ACTIVE {\"code\":\"VAL_VARIABLE_MAP_TOO_LARGE\",\"errorCode\":\"LOST\"}", at("3-10-2") + " "
                + Walk.incident(instance("3-10-2")));
        assertEquals("DONE", job("3-10-2").get("state").asText());
        assertEquals("Pay ACTIVE 10", at("3-10-1") + " " + instance("3-10-1").get("revision"));
        assertEquals(List.of(new Decision.Raised("VAL_VARIABLE_MAP_TOO_LARGE", "3-10-2", "billing", null)), d.raised());
    }

    @Test
    void theSearchAsksTheSixtyFourthCallStepAndNotTheSixtyFifth() throws Exception {
        // The 64th call step above the error's instance catches: every instance below it ends, 64 of them.
        chain(70, 64);
        store.put("rec.3.inst.3-65-1.plain", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Decision d = carriedOut(error("3-900-1", "E", null, "\"l\":" + Walk.number(1)));
        assertEquals(65 + 1 + 2, d.records().size(), "65 instances, the job, the outcome and the head");
        assertEquals("rec.3.inst.3-900-1.leaf", d.records().get(0).subject());
        assertEquals("rec.3.inst.3-64-1.catching", d.records().get(65).subject());
        assertEquals("Check TERMINATED ERROR_CAUGHT", at("3-900-1") + " " + job("3-900-1").get("state").asText());
        assertEquals("Again TERMINATED", at("3-63-1"));
        assertEquals("Caught ACTIVE {\"code\":" + Walk.text("E") + "}", at("3-64-1") + " " + instance("3-64-1").get("data"));
        assertEquals(new Decision.GoOn("3-64-1", 2000), Walk.goOn(d));
        // The 65th would catch, and is not asked: an incident that names it, and nothing ends.
        store = new Store(3, new Head("n1", 1L, 9));
        chain(66, 65);
        Decision past = carriedOut(error("3-900-1", "E", null, null));
        assertEquals(UNHANDLED + "\"E\",\"notAsked\":\"3-65-1\"}", Walk.incident(job("3-900-1")));
        assertEquals(UNHANDLED + "\"E\",\"notAsked\":\"3-65-1\",\"job\":\"3-900-1-900\"}", Walk.incident(instance("3-900-1")));
        assertEquals(4, past.records().size());
        assertEquals("Again ACTIVE 5", at("3-64-1") + " " + instance("3-64-1").get("revision"));
    }

    @Test
    void aCallingInstanceThatIsRestrictedFaultedEndedOrNotThereIsNotAskedAndTheIncidentNamesIt() throws Exception {
        for (String how : List.of("RESTRICTED", "FAULTED", "TERMINATED", "COMPLETE", "removed", "left")) {
            store = new Store(3, new Head("n1", 1L, 9));
            position = 10;
            store.load("orders", 1, call("Pay", "billing", null).catching(List.of(new Step.Catch("Any", null, "End", "code",
                    null))), END);
            store.load("billing", 1, CHARGE, LOST);
            start("orders", "");
            if (how.equals("removed")) {
                store.remove("rec.3.inst.3-10-1.orders");
            } else if (how.equals("left")) {
                // A deadline of the call ended it, and the chain below it is still to end.
                ObjectNode left = (ObjectNode) instance("3-10-1");
                left.remove("calledInstance");
                store.put("rec.3.inst.3-10-1.orders", bytes(left.put("step", "TooLate")));
            } else {
                store.put("rec.3.inst.3-10-1.orders", bytes(((ObjectNode) instance("3-10-1")).put("state", how)));
            }
            Decision d = carriedOut(error("3-10-2", "E", "d", "\"l\":" + Walk.number(1)));
            String cause = UNHANDLED + "\"E\",\"errorDetail\":\"d\",\"notAsked\":\"3-10-1\"";
            assertEquals(cause + "}", Walk.incident(job("3-10-2")), how);
            assertEquals(cause + ",\"job\":\"3-10-2-10\"}", Walk.incident(instance("3-10-2")), how);
            assertEquals("INCIDENT 1 3 {}", state(job("3-10-2")) + " " + instance("3-10-2").get("data"), how);
            assertTrue(job("3-10-2").get("incident").get("reason").asText().length() <= ("The worker reported a business error"
                    + " that step Charge gives no path for; the calling instance 3-10-1 was not asked: it is more than 64"
                    + " calls above the instance the error arose in").length(), how + ": no longer than the longest reason");
            assertEquals(4, d.records().size(), how + ": the instance, its job, the outcome and the head");
            // A retry makes the job Waiting on a new try; done, its instance reaches the error end event, whose error
            // is not asked there either.
            carriedOut(operator("retry", "3-10-2"));
            assertEquals("WAITING 2 3", state(job("3-10-2")), how);
            carriedOut(done("3-10-2", ""));
            assertEquals("Lost ACTIVE " + UNHANDLED + "\"LOST\",\"notAsked\":\"3-10-1\"}", at("3-10-2") + " "
                    + Walk.incident(instance("3-10-2")), how);
            if (!how.equals("RESTRICTED")) continue;
            // Once the calling instance is Active again, a retry at the error end event asks it, and its step catches.
            store.put("rec.3.inst.3-10-1.orders", bytes(((ObjectNode) instance("3-10-1")).put("state", "ACTIVE")));
            Decision retried = carriedOut(operator("retry", "3-10-2"));
            assertEquals("Lost TERMINATED none", at("3-10-2") + " " + Walk.incident(instance("3-10-2")));
            assertEquals("Any ACTIVE {\"code\":" + Walk.text("LOST") + "}", at("3-10-1") + " " + instance("3-10-1").get("data"));
            assertEquals(new Decision.GoOn("3-10-1", retried.head().decided()), Walk.goOn(retried));
        }
    }

    @Test
    void aCallingInstanceWhoseRecordOrVersionCannotBeReadMakesTheCommandsInstanceFaulted() throws Exception {
        for (String what : List.of("record", "version missing", "version unreadable")) {
            store = new Store(3, new Head("n1", 1L, 9));
            position = 10;
            store.load("orders", 1, call("Pay", "billing", null), END);
            store.load("billing", 1, CHARGE, END);
            start("orders", "");
            if (what.equals("record")) {
                store.put("rec.3.inst.3-10-1.orders", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } else {
                store.put("rec.3.inst.3-10-1.orders", bytes(((ObjectNode) instance("3-10-1")).put("version", 7)));
                if (what.endsWith("unreadable")) {
                    store.put(Version.subject("orders", 7), "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            Decision d = error("3-10-2", "E", null, null);
            assertEquals("refused SYS_FOLD_UNPROCESSABLE", refused(d), what);
            assertEquals("Charge FAULTED", at("3-10-2"), what);
            assertEquals("WAITING 1 3", state(job("3-10-2")), what + ": the job is as it was");
            assertEquals(List.of("rec.3.inst.3-10-2.billing", "rec.3.out.worker-1.11", "rec.3.head"), subjects(d), what);
        }
    }

    @Test
    void anInstanceWhoseCallingInstanceIsNoInstanceIdentityIsARecordNotInItsForm() throws Exception {
        // The last holds an identity and more: the whole text is held to the form.
        for (String link : List.of("*", ">", "3-1", "3-1-1.*")) {
            store = new Store(3, new Head("n1", 1L, 9));
            chain(1, 0);
            store.put("rec.3.inst.3-900-1.leaf", bytes(((ObjectNode) instance("3-900-1")).put("callingInstance", link)));
            Decision d = error("3-900-1", "E", null, null);
            assertEquals("refused SYS_FOLD_UNPROCESSABLE", refused(d), link);
            JsonNode faulted = instance("3-900-1");
            assertEquals("FAULTED The engine could not read the instance's record", faulted.get("state").asText() + " "
                    + faulted.path("fault").path("reason").asText(), link);
            assertFalse(faulted.has("step") || faulted.has("callingInstance"), link + ": written from its subject alone");
            assertEquals("WAITING 1 3", state(job("3-900-1")), link + ": the job is as it was");
        }
    }

    @Test
    void aCallingInstanceWhoseOwnCallingInstanceIsNoInstanceIdentityMakesTheCommandsInstanceFaulted() throws Exception {
        for (String link : List.of("3-1", "*", ">")) {
            store = new Store(3, new Head("n1", 1L, 9));
            chain(2, 0);
            // Written last: a store asked by a subject with a wildcard gives its latest record that matches.
            byte[] calling = bytes(((ObjectNode) instance("3-1-1")).put("callingInstance", link));
            store.put("rec.3.inst.3-1-1.plain", calling);
            Decision d = error("3-900-1", "E", null, null);
            assertEquals("refused SYS_FOLD_UNPROCESSABLE", refused(d), link);
            assertEquals("Check FAULTED", at("3-900-1"), link);
            assertFalse(job("3-900-1").has("incident"), link + ": no incident names the text");
            assertEquals("WAITING 1 3", state(job("3-900-1")), link + ": the job is as it was");
            assertArrayEquals(calling, store.get("rec.3.inst.3-1-1.plain"), link + ": the calling record is left as it is");
        }
    }

    @Test
    void aCallingInstanceIsAskedTheEventsOfTheVersionItIsBoundTo() throws Exception {
        Step plain = call("Pay", "billing", null);
        Step catching = plain.catching(List.of(new Step.Catch("Any", null, "End", null, null)));
        for (boolean first : List.of(true, false)) {
            store = new Store(3, new Head("n1", 1L, 9));
            position = 10;
            store.load("orders", 1, first ? catching : plain, END);
            store.load("billing", 1, CHARGE, END);
            start("orders", "");
            // A later version of the calling workflow, which its instance is not bound to.
            store.load("orders", 2, first ? plain : catching, END);
            carriedOut(error("3-10-2", "E", null, null));
            assertEquals(first ? "Any ACTIVE" : "Pay ACTIVE", at("3-10-1"), "the caller's own version");
            assertEquals(first ? "ERROR_CAUGHT" : "INCIDENT", job("3-10-2").get("state").asText());
        }
    }

    @Test
    void anErrorWhoseCallingInstanceACancelHasEndedIsAnIncidentUntilTheCancelsGoOnEndsItsInstance() throws Exception {
        store.load("orders", 1, call("Pay", "billing", null).catching(List.of(new Step.Catch("Any", null, "End", null,
                null))), END);
        store.load("billing", 1, CHARGE, END);
        start("orders", "");
        // As a cancel that ends its chain in more than one batch leaves it: the root ended, the instance below not yet.
        store.put("rec.3.inst.3-10-1.orders", bytes(((ObjectNode) instance("3-10-1")).put("state", "TERMINATED")));
        carriedOut(error("3-10-2", "E", null, null));
        assertEquals("Charge ACTIVE INCIDENT " + UNHANDLED + "\"E\",\"notAsked\":\"3-10-1\"}", at("3-10-2") + " "
                + job("3-10-2").get("state").asText() + " " + Walk.incident(job("3-10-2")));
        carriedOut(goOn(new Decision.GoOn("3-10-1", 10, "3-10-2")));
        assertEquals("Charge TERMINATED CANCELLED", at("3-10-2") + " " + job("3-10-2").get("state").asText());
    }

    @Test
    void aCatchOnTheJobsOwnTaskReadsNoInstanceAboveAndAnErrorEndEventItsPathReachesIsAskedAboveOnce() throws Exception {
        Step work = Step.task("Work", "work", 3, WAIT).with(List.of(), List.of(parameter("o", "${code}"))).to("End");
        // The event's path leads to a task: the calling instance, whose record cannot be read, is not read.
        store.load("root", 1, call("Pay", "leaf", "code:leafCode").catching(List.of(new Step.Catch("Up", "LOST", "End",
                "upCode", null))), END);
        store.load("leaf", 1, work.catching(List.of(new Step.Catch("Own", "E", "Recover", "code", null))), END, RECOVER);
        start("root", "");
        byte[] caller = store.get("rec.3.inst.3-10-1.root");
        store.put("rec.3.inst.3-10-1.root", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        carriedOut(error("3-10-2", "E", null, null));
        assertEquals("Recover ACTIVE", at("3-10-2"));
        // The event's path leads to an error end event: its error is asked above, and the calling step catches it.
        store = new Store(3, new Head("n1", 1L, 9));
        position = 10;
        store.load("root", 1, call("Pay", "leaf", "code:leafCode").catching(List.of(new Step.Catch("Up", "LOST", "End",
                "upCode", null))), END);
        store.load("leaf", 1, work.catching(List.of(new Step.Catch("Own", "E", "Lost", "code", null))), END, LOST);
        start("root", "");
        Decision d = carriedOut(error("3-10-2", "E", null, "\"w\":" + Walk.number(1)));
        assertEquals(List.of("rec.3.inst.3-10-2.leaf", "rec.3.job.3-10-2.3-10-2-10.work", "rec.3.inst.3-10-1.root",
                "rec.3.out.worker-1.11", "rec.3.head"), subjects(d));
        assertEquals("Lost TERMINATED ERROR_CAUGHT", at("3-10-2") + " " + job("3-10-2").get("state").asText());
        assertEquals("{\"w\":" + Walk.number(1) + ",\"code\":" + Walk.text("E") + ",\"o\":" + Walk.text("E") + "}",
                instance("3-10-2").get("data").toString(), "what the catch on its task wrote");
        assertEquals("Up ACTIVE {\"leafCode\":" + Walk.text("E") + ",\"upCode\":" + Walk.text("LOST") + "}", at("3-10-1")
                + " " + instance("3-10-1").get("data"), "the copy from the instance below as the first catch left it");
        assertEquals(new Decision.GoOn("3-10-1", 11), Walk.goOn(d));
        assertTrue(caller.length > 0);
    }

    @Test
    void aCallingInstanceMovedOnByACalledInstancesEndThatReachesAnErrorEndEventIsAskedAboveInThatDecision() throws Exception {
        store.load("root", 1, call("Mid", "mid", null).catching(List.of(new Step.Catch("Any", null, "End", "code", null))),
                END);
        store.load("mid", 1, call("Leaf", "leaf", "r:r"), LOST);
        store.load("leaf", 1, CHECK, END);
        carriedOut(start("root", ""));
        carriedOut(goOn(store.goOns.get(0)));
        Decision d = carriedOut(done("3-11-1", "\"r\":" + Walk.number(1)));
        assertEquals(List.of("rec.3.inst.3-11-1.leaf", "rec.3.job.3-11-1.3-11-1-11.check", "rec.3.inst.3-10-2.mid",
                "rec.3.inst.3-10-1.root", "rec.3.out.worker-1.12", "rec.3.head"), subjects(d));
        assertEquals("End COMPLETE", at("3-11-1"));
        assertEquals("Lost TERMINATED {\"r\":" + Walk.number(1) + "}", at("3-10-2") + " " + instance("3-10-2").get("data"));
        assertEquals("Any ACTIVE {\"code\":" + Walk.text("LOST") + "}", at("3-10-1") + " " + instance("3-10-1").get("data"));
        assertEquals(new Decision.GoOn("3-10-1", 12), Walk.goOn(d), "the decision's one go on");
    }

    @Test
    void aCalledInstanceThatReachesAnErrorEndEventAtOnceIsCaughtInTheDecisionThatCalledItAndAGoOnOrALiftMayReachOne()
            throws Exception {
        for (boolean lifted : List.of(false, true)) {
            store = new Store(3, new Head("n1", 1L, 9));
            position = 10;
            store.load("orders", 1, call("Pay", "billing", null).catching(List.of(new Step.Catch("Refused", "LOST", "Again",
                    null, null))), END, Step.end("Again", new Step.EndError("AGAIN", null)));
            store.load("billing", 1, LOST);
            Decision d = carriedOut(start("orders", ""));
            assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.inst.3-10-2.billing", "rec.3.out.caller-1.10",
                    "rec.3.head"), subjects(d));
            assertEquals("Lost TERMINATED Refused ACTIVE", at("3-10-2") + " " + at("3-10-1"));
            assertEquals(new Decision.GoOn("3-10-1", 10), Walk.goOn(d));
            // The event's path leads to an error end event, which no instance above catches.
            if (lifted) {
                carriedOut(operator("restrict", "3-10-1"));
                carriedOut(operator("lift", "3-10-1"));
            } else {
                carriedOut(goOn(Walk.goOn(d)));
            }
            assertEquals("Again ACTIVE " + UNHANDLED + "\"AGAIN\"}", at("3-10-1") + " " + Walk.incident(instance("3-10-1")));
            Decision retried = carriedOut(operator("retry", "3-10-1"));
            assertEquals(List.of(new Decision.Raised("BUS_UNHANDLED_BPMN_ERROR", "3-10-1", "orders", null)), retried.raised());
        }
    }

    @Test
    void aCatchWhoseBatchTheBrokerRefusesForGoodMakesTheCommandsInstanceFaultedAndWritesNothingOfIt() throws Exception {
        store.load("orders", 1, call("Pay", "billing", null).catching(List.of(new Step.Catch("Any", null, "End", "code",
                null))), END);
        store.load("billing", 1, CHARGE, END);
        start("orders", "");
        String subject = "cmd.3.error.worker-1.charge";
        byte[] body = ("{\"instance\":\"3-10-2\",\"step\":\"Charge\",\"job\":\"3-10-2-10\",\"try\":1,\"errorCode\":\"E\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Found found = Reads.found(3, Decide.needs(3, subject, body, limits), store.versions, store, Store.NO_CLOCK);
        Decision d = Decide.unwritable(3, 11, subject, store.head, limits, found);
        assertEquals(List.of("rec.3.inst.3-10-2.billing", "rec.3.out.worker-1.11", "rec.3.head"), subjects(d));
        assertEquals("FAULTED", JSON.readTree(d.records().get(0).data()).get("state").asText());
        assertEquals("refused SYS_FOLD_UNPROCESSABLE", refused(d));
    }

    // ---- the commands and the records of the part ------------------------------------------------------------------

    private Decision decide(String subject, String body) throws Exception {
        return store.decide(position++, subject, body, limits);
    }

    private Decision start(String workflow, String data) throws Exception {
        return decide("cmd.3.start.caller-1." + workflow, "{\"requestId\":\"r\",\"data\":{" + data + "}}");
    }

    private Decision report(String kind, String instance, String more) throws Exception {
        JsonNode job = job(instance);
        return decide("cmd.3." + kind + ".worker-1." + job.get("type").asText(), "{\"instance\":\"" + instance
                + "\",\"step\":\"" + job.get("step").asText() + "\",\"job\":\"" + job.get("id").asText() + "\",\"try\":"
                + job.get("try").asInt() + more + "}");
    }

    private Decision done(String instance, String data) throws Exception {
        return report("done", instance, ",\"data\":{" + data + "}");
    }

    private Decision error(String instance, String code, String detail, String data) throws Exception {
        return report("error", instance, ",\"errorCode\":\"" + code + "\"" + (detail == null ? "" : ",\"errorDetail\":\""
                + detail + "\"") + (data == null ? "" : ",\"data\":{" + data + "}"));
    }

    private Decision operator(String kind, String instance) throws Exception {
        return decide("cmd.3." + kind + ".operator-1", "{\"instance\":\"" + instance + "\"}");
    }

    private Decision goOn(Decision.GoOn goOn) throws Exception {
        return decide("cmd.3.go-on.n1", "{\"instance\":\"" + goOn.instance() + "\",\"revision\":" + goOn.revision()
                + (goOn.below() == null ? "" : ",\"below\":\"" + goOn.below() + "\"") + "}");
    }

    private String goOnRefused(Decision.GoOn goOn) throws Exception {
        return refused(goOn(goOn));
    }

    private static Decision carriedOut(Decision d) {
        return Walk.carriedOut(d);
    }

    /** A refused decision's result and code. */
    private static String refused(Decision d) {
        return d.result() + " " + d.code();
    }

    private JsonNode instance(String id) throws Exception {
        return JSON.readTree(store.last(3, "rec.3.inst." + id + ".>").data());
    }

    /** The latest job of the instance {@code id}. */
    private JsonNode job(String id) throws Exception {
        return JSON.readTree(store.last(3, "rec.3.job." + id + ".>").data());
    }

    /** Where the instance {@code id} stands, and its state. */
    private String at(String id) throws Exception {
        return instance(id).get("step").asText() + " " + instance(id).get("state").asText();
    }

    private static String state(JsonNode job) {
        return job.get("state").asText() + " " + job.get("try") + " " + job.get("triesLeft");
    }

    private static List<String> subjects(Decision d) {
        return d.records().stream().map(Record::subject).toList();
    }

    /** A call of the latest version of {@code workflow}; {@code out} is one copy, {@code source:target}, or null. */
    private static Step call(String id, String workflow, String out) {
        return Step.call(id, workflow, Step.Binding.LATEST, null, List.of(), out == null ? List.of()
                : List.of(new Step.Copy(out.split(":")[0], out.split(":")[1])));
    }

    /**
     * A chain of calls as its records: the instance 3-900-1 of workflow leaf at its task Check, its job Waiting, and
     * {@code above} instances above it, 3-1-1 the one that called it, each at its call step Again and Active; the one
     * {@code catching} places above the leaf is of a workflow whose call step catches every code, the others of one
     * whose call step catches none. The next decision is at position 2000.
     */
    private void chain(int above, int catching) throws Exception {
        store.load("leaf", 1, CHECK, END);
        store.load("plain", 1, call("Again", "leaf", null), END);
        store.load("catching", 1, call("Again", "leaf", null).catching(List.of(new Step.Catch("Caught", null, "End",
                "code", null))), END);
        for (int k = 1; k <= above; k++) {
            String workflow = k == catching ? "catching" : "plain";
            ObjectNode node = ReadsTest.instance("3-" + k + "-1", workflow, "ACTIVE", k == 1 ? "3-900-1" : "3-" + (k - 1) + "-1");
            node.put("step", "Again");
            if (k < above) node.put("callingInstance", "3-" + (k + 1) + "-1");
            store.put("rec.3.inst.3-" + k + "-1." + workflow, bytes(node));
        }
        ObjectNode leaf = ReadsTest.instance("3-900-1", "leaf", "ACTIVE", null).put("step", "Check");
        leaf.put("callingInstance", "3-1-1");
        store.put("rec.3.inst.3-900-1.leaf", bytes(leaf));
        ObjectNode job = JSON.createObjectNode().put("kind", "job").put("id", "3-900-1-900").put("instance", "3-900-1")
                .put("workflow", "leaf").put("version", 1).put("step", "Check").put("type", "check").put("try", 1)
                .put("triesLeft", 3).put("state", "WAITING").put("revision", 900);
        job.putObject("data");
        store.put("rec.3.job.3-900-1.3-900-1-900.check", bytes(job));
        position = 2000;
    }
}
