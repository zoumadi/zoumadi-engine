// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.expression.TimerTime;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A step with a time: what is decided before its times, the time that is kept, the incident of the first that is not
 * usable, and the time record of each start of the step, running until the step ends in any way; and what the time does
 * when it comes.
 */
class TimeDecisionTest {

    private static final Instant NOW = Instant.parse("2027-03-01T12:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Step CHECK = Step.task("Check", "check", 3, WAIT);
    private static final Step LATE = Step.task("Late", "late", 3, WAIT).to("End");
    private static final Step END = Step.end("End");
    private static final String TIME = "rec.3.time.3-10-1.10";

    private static Step.Deadline after(String event, String duration) {
        return new Step.Deadline(event, Loaded.duration(duration), "Late");
    }

    private static Step.Deadline at(String event, String date) {
        return new Step.Deadline(event, Loaded.date(date), "Late");
    }

    /** A walk whose decisions are made at {@link #NOW}. */
    private static Walk walk(Step... steps) {
        Walk walk = new Walk(steps);
        walk.store.clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return walk;
    }

    private static Walk withDeadlines(Step.Deadline... deadlines) {
        return walk(CHECK.until(List.of(deadlines)).to("End"), LATE, END);
    }

    private static String time(String event, String due, long start) {
        return "{\"event\":\"" + event + "\",\"due\":\"" + due + "\",\"start\":" + start + "}";
    }

    /** The time record under {@code subject}: its event, due moment and state; null when there is none. */
    private static String record(Walk walk, String subject) throws Exception {
        byte[] data = walk.store.get(subject);
        if (data == null) return null;
        JsonNode record = JSON.readTree(data);
        return record.get("event").asText() + " " + record.get("due").asText() + " " + record.get("state").asText();
    }

    private static List<String> subjects(Decision d) {
        return d.records().stream().map(Record::subject).toList();
    }

    // ---- A step with a time starts ---------------------------------------------------------------------------------

    @Test
    void anInstanceStandsAtATimerEventWithItsTimeAndNoJob() throws Exception {
        Walk walk = walk(Step.timer("Pause", Loaded.duration("PT2H")), CHECK, END);
        Decision d = walk.start("");
        assertEquals("Pause ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
        assertEquals(time("Pause", "2027-03-01T14:00:00Z", 10), walk.instance().get("time").toString());
        assertEquals("Pause 2027-03-01T14:00:00Z RUNNING", record(walk, TIME));
        assertEquals(List.of(), d.issued());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", TIME, "rec.3.out.caller-1.10", "rec.3.head"), subjects(d));
        refused(walk, "BUS_INVALID_STATE", walk.decide("cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}"));
        assertEquals("Pause", walk.at(), "it waits for a time, not for an operator");
    }

    @Test
    void aTaskWithDeadlinesIsIssuedAndTheEarliestRunsAndOfEqualOnesTheFirstInTheFile() throws Exception {
        Walk earliest = withDeadlines(after("Day", "P1D"), at("Date", "2027-03-01T13:00:00Z"), after("Hours", "PT3H"));
        Decision d = earliest.start("");
        assertEquals("WAITING", earliest.job().get("state").asText());
        assertEquals(time("Date", "2027-03-01T13:00:00Z", 10), earliest.instance().get("time").toString());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.job.3-10-1.3-10-1-10.check", TIME,
                "rec.3.out.caller-1.10", "rec.3.head"), subjects(d), "after the instance and its job, before the outcome");
        Walk equal = withDeadlines(after("Day", "P1D"), after("First", "PT1H"), at("Second", "2027-03-01T13:00:00Z"));
        equal.start("");
        assertEquals("First", equal.instance().get("time").get("event").asText());
    }

    @Test
    void aTasksDeadlineReadsAnInputBeforeTheInstancesItem() throws Exception {
        Walk walk = walk(CHECK.with(List.of(new Step.Parameter("limit", "PT5M")), List.of())
                .until(List.of(after("TooLate", "${limit}"))).to("End"), LATE, END);
        walk.start("\"limit\":" + Walk.text("PT9H"));
        assertEquals(time("TooLate", "2027-03-01T12:05:00Z", 10), walk.instance().get("time").toString());
    }

    @Test
    void aStepWithOnlyADateReadsNoClock() throws Exception {
        Walk walk = new Walk(Step.timer("Pause", Loaded.date("2027-03-01T13:00:00Z")), END);
        walk.start("");
        assertEquals("Pause 2027-03-01T13:00:00Z RUNNING", record(walk, TIME));
    }

    // ---- A time that is not usable ---------------------------------------------------------------------------------

    @Test
    void theFirstTimeNotUsableMakesTheInstanceIncidentWithNoJobAndNoTime() throws Exception {
        Walk walk = withDeadlines(after("Good", "PT1H"), after("Bad", "${secret}"), after("Worse", "${missing}"));
        Decision d = walk.start("\"secret\":" + Walk.number(4711));
        JsonNode incident = walk.instance().get("incident");
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"Bad\",\"expression\":\"${secret}\"}",
                Walk.incident(walk.instance()));
        assertEquals("The timer event Bad gave no usable time; its expression gave a whole number",
                incident.get("reason").asText(), "the kind of the value, never the value");
        assertEquals("Check ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
        assertFalse(walk.instance().has("time"));
        assertNull(record(walk, TIME));
        assertEquals(List.of(), d.issued());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.out.caller-1.10", "rec.3.head"), subjects(d));
    }

    @Test
    void aTextThatReadsAsAnExpressionIsNoTimeAndIsNeverWorkedOut() throws Exception {
        // Worked out, each would be the usable time the item beside it holds.
        for (Step.Deadline deadline : List.of(after("TooLate", "${text}"), at("TooLate", "${text}"))) {
            String usable = deadline.time().place() == TimerTime.Place.DATE ? "2027-03-01T13:00:00Z" : "PT1H";
            for (String text : List.of("${usable}", "#{usable}", "${'" + usable + "'}")) {
                Walk walk = withDeadlines(deadline);
                walk.start("\"usable\":" + Walk.text(usable) + ",\"text\":" + Walk.text(text));
                assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${text}\"}",
                        Walk.incident(walk.instance()), text);
                assertEquals("The timer event TooLate gave no usable time; its expression gave a text in another form",
                        walk.instance().get("incident").get("reason").asText());
                assertFalse(walk.instance().has("time"), text);
            }
        }
    }

    @Test
    void asManyDeadlinesAsALoadHoldsOnATextAsLargeAsACommandHoldsAreWorkedOutInTimeWithTheirSizes() throws Exception {
        // More deadlines than a file of the command limit holds, 131 bytes to each, and each reads one text whole: a
        // duration with as much space around it, which a time leaves out, as a command holds.
        int count = 2_000;
        List<Step.Deadline> deadlines = new java.util.ArrayList<>();
        for (int k = 0; k < count; k++) deadlines.add(after("Late" + k, "${wait}"));
        Walk walk = withDeadlines(deadlines.toArray(Step.Deadline[]::new));
        String space = " ".repeat(120_000);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> walk.start("\"wait\":" + Walk.text(space + "PT1H" + space)));
        assertEquals(time("Late0", "2027-03-01T13:00:00Z", 10), walk.instance().get("time").toString());
    }

    @Test
    void aConstantPastTheLastYearIsNamedWithNoExpression() throws Exception {
        Walk walk = walk(Step.timer("Pause", Loaded.duration("P9000Y")), END);
        walk.start("");
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"Pause\"}", Walk.incident(walk.instance()));
        assertEquals("The timer event Pause gave no usable time; it leads past the year 9999",
                walk.instance().get("incident").get("reason").asText());
    }

    @Test
    void aTimePastTheLastYearStartsNeitherATaskNorACall() throws Exception {
        String past = "leads past the year 9999";
        Walk task = withDeadlines(after("TooLate", "${far}"));
        assertEquals(List.of(), task.start("\"far\":" + Walk.text("P9000Y")).issued());
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${far}\"}",
                Walk.incident(task.instance()));
        assertEquals("The timer event TooLate gave no usable time; its expression " + past,
                task.instance().get("incident").get("reason").asText());
        assertNull(task.store.last(3, "rec.3.job.3-10-1.>"), "no job");
        Walk call = calling("P9000Y", List.of());
        call.start("");
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\"}", Walk.incident(call.instance()));
        assertEquals("The timer event TooLate gave no usable time; it " + past,
                call.instance().get("incident").get("reason").asText());
        for (Walk walk : List.of(task, call)) {
            assertFalse(walk.instance().has("time") || walk.instance().has("calledInstance"));
            assertNull(record(walk, TIME));
        }
        assertNull(call.store.last(3, "rec.3.inst.3-10-2.>"), "no called instance");
    }

    // ---- The step ends ---------------------------------------------------------------------------------------------

    @Test
    void aDoneEndsTheTimeAndTheNextStepHasItsOwn() throws Exception {
        Walk walk = walk(CHECK.until(List.of(after("TooLate", "PT1H"))).to("Pause"),
                Step.timer("Pause", Loaded.duration("PT2H")).to("End"), LATE, END);
        walk.start("");
        Decision d = walk.done("");
        assertEquals(time("Pause", "2027-03-01T14:00:00Z", 11), walk.instance().get("time").toString());
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME), "as the instance carried it");
        assertEquals("Pause 2027-03-01T14:00:00Z RUNNING", record(walk, "rec.3.time.3-10-1.11"));
        assertEquals(1, subjects(d).stream().filter(TIME::equals).count());
    }

    @Test
    void aDoneWhoseNextStepHasNoTimeLeavesTheInstanceWithNone() throws Exception {
        Walk walk = walk(CHECK.until(List.of(after("TooLate", "PT1H"))).to("Next"),
                Step.task("Next", "next", 3, WAIT).to("End"), LATE, END);
        walk.start("");
        walk.done("");
        assertEquals("Next", walk.at());
        assertFalse(walk.instance().has("time"), "the time was the step's that ended");
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
        assertNull(record(walk, "rec.3.time.3-10-1.11"));
    }

    @Test
    void aTimeStaysAsItIsThroughARestrictALiftAndAFailureAndACancelEndsIt() throws Exception {
        Walk walk = withDeadlines(after("TooLate", "PT1H"));
        walk.start("");
        String running = walk.instance().get("time").toString();
        // Later decisions run at a later moment: none of them works the time out again.
        walk.store.clock = Clock.fixed(NOW.plusSeconds(600), ZoneOffset.UTC);
        for (String kind : List.of("restrict", "lift", "failure")) {
            Decision d = !kind.equals("failure") ? walk.operator(kind)
                    : Walk.carriedOut(walk.decide("cmd.3.failure.worker-1.check", "{\"instance\":\"3-10-1\","
                    + "\"step\":\"Check\",\"job\":\"3-10-1-10\",\"try\":1}"));
            assertEquals(running, walk.instance().get("time").toString(), kind);
            assertFalse(subjects(d).contains(TIME), kind);
        }
        assertEquals("RETRY_WAITING", walk.job().get("state").asText());
        walk.operator("cancel");
        assertFalse(walk.instance().has("time"));
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
    }

    // ---- A call with a deadline ------------------------------------------------------------------------------------

    private static final Step CHARGE = Step.task("Charge", "charge", 3, WAIT);

    /** A walk whose workflow calls {@code billing} at once, with a deadline, billing standing at a task. */
    private static Walk calling(String duration, List<Step.Copy> out) {
        Walk walk = walk(Step.call("Pay", "billing", Step.Binding.LATEST, null, List.of(), out)
                .until(List.of(after("TooLate", duration))).to("End"), LATE, END);
        walk.store.load("billing", 1, CHARGE, END);
        return walk;
    }

    private static Decision charged(Walk walk, String data) throws Exception {
        return Walk.carriedOut(walk.decide("cmd.3.done.worker-1.charge", "{\"instance\":\"3-10-2\",\"step\":\"Charge\","
                + "\"job\":\"3-10-2-10\",\"try\":1,\"data\":{" + data + "}}"));
    }

    private static Decision goOn(Walk walk, Decision.GoOn goOn) throws Exception {
        return Walk.carriedOut(walk.decide("cmd.3.go-on.n1", "{\"instance\":\"" + goOn.instance() + "\",\"revision\":"
                + goOn.revision() + "}"));
    }

    @Test
    void aCallsDeadlineRunsFromTheDecisionThatMakesTheCallAndItsEndEndsIt() throws Exception {
        Walk walk = calling("PT1H", List.of());
        Decision d = walk.start("");
        assertEquals(time("TooLate", "2027-03-01T13:00:00Z", 10), walk.instance().get("time").toString());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.inst.3-10-2.billing",
                "rec.3.job.3-10-2.3-10-2-10.charge", TIME, "rec.3.out.caller-1.10", "rec.3.head"), subjects(d));
        charged(walk, "");
        assertEquals("End complete", walk.at());
        assertFalse(walk.instance().has("time"));
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
    }

    @Test
    void aCalledInstancesEndEndsTheTimeOfARestrictedCallerToo() throws Exception {
        Walk walk = calling("PT1H", List.of());
        walk.start("");
        walk.operator("restrict");
        charged(walk, "");
        assertEquals("Pay RESTRICTED", walk.at() + " " + walk.instance().get("state").asText());
        assertFalse(walk.instance().has("time"), "the call has ended, though the instance moves on at the lift");
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
    }

    @Test
    void aCallsDeadlineNotUsableCallsNothingAndAVersionNotLoadedComesBeforeIt() throws Exception {
        Walk walk = calling("${missing}", List.of());
        Decision d = walk.start("");
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${missing}\"}",
                Walk.incident(walk.instance()));
        assertFalse(walk.instance().has("calledInstance") || walk.instance().has("time"));
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.out.caller-1.10", "rec.3.head"), subjects(d));
        Walk absent = walk(Step.call("Pay", "nowhere", Step.Binding.LATEST, null)
                .until(List.of(after("TooLate", "${missing}"))).to("End"), LATE, END);
        absent.start("");
        assertEquals("{\"code\":\"VAL_CALLEE_VERSION_ABSENT\"}", Walk.incident(absent.instance()));
    }

    @Test
    void aCallLeftToAGoOnOrToALiftHasNoTimeUntilItIsMade() throws Exception {
        for (boolean lifted : new boolean[] {false, true}) {
            Walk walk = walk(Step.call("Mid", "mid", Step.Binding.LATEST, null).to("End"), END);
            walk.store.load("mid", 1, Step.call("Leaf", "leaf", Step.Binding.LATEST, null)
                    .until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
            walk.store.load("leaf", 1, CHECK, END);
            Decision started = walk.start("");
            String mid = "rec.3.inst.3-10-2.mid";
            assertFalse(JSON.readTree(walk.store.get(mid)).has("time"));
            assertNull(record(walk, "rec.3.time.3-10-2.10"));
            long made = 11;
            if (lifted) {
                for (String kind : List.of("restrict", "lift")) {
                    Walk.carriedOut(walk.decide("cmd.3." + kind + ".operator-1", "{\"instance\":\"3-10-2\"}"));
                }
                made = 12;
            } else {
                goOn(walk, Walk.goOn(started));
            }
            assertEquals(time("TooLate", "2027-03-01T13:00:00Z", made),
                    JSON.readTree(walk.store.get(mid)).get("time").toString());
            assertEquals("TooLate 2027-03-01T13:00:00Z RUNNING", record(walk, "rec.3.time.3-10-2." + made));
        }
    }

    // ---- A retry ---------------------------------------------------------------------------------------------------

    @Test
    void aRetryOfAStepNotStartedDecidesItFromItsBeginning() throws Exception {
        Walk pause = walk(Step.timer("Pause", Loaded.duration("${wait}")), END);
        pause.start("");
        pause.set("wait", Walk.text("PT1H"));
        pause.operator("retry");
        assertFalse(pause.instance().has("incident"));
        assertEquals(time("Pause", "2027-03-01T13:00:00Z", 11), pause.instance().get("time").toString());
        // A task whose job was never issued: the retry issues it.
        Walk task = withDeadlines(after("TooLate", "${wait}"));
        task.start("");
        task.set("wait", Walk.text("PT1H"));
        assertEquals(List.of("check"), task.operator("retry").issued());
        assertEquals("3-10-1-11 WAITING", task.job().get("id").asText() + " " + task.job().get("state").asText());
        assertEquals(time("TooLate", "2027-03-01T13:00:00Z", 11), task.instance().get("time").toString());
    }

    @Test
    void aRetryOnTheSameDataLeavesATaskAndACallNotStarted() throws Exception {
        for (Walk walk : List.of(withDeadlines(after("TooLate", "${missing}")), calling("${missing}", List.of()))) {
            walk.start("");
            String step = walk.at();
            for (int retry = 0; retry < 2; retry++) {
                assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${missing}\"}",
                        Walk.incident(walk.instance()));
                assertEquals(step + " ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
                assertFalse(walk.instance().has("time") || walk.instance().has("calledInstance"));
                assertNull(walk.store.last(3, "rec.3.job.>"), "no job");
                assertNull(walk.store.last(3, "rec.3.time.>"), "no time");
                assertEquals(List.of(), walk.operator("retry").issued());
            }
            walk.operator("cancel");
            assertEquals("TERMINATED", walk.instance().get("state").asText());
        }
    }

    @Test
    void aCallNotMadeForItsVersionHasNoTimeUntilTheRetryThatMakesIt() throws Exception {
        Walk walk = walk(Step.call("Pay", "later", Step.Binding.LATEST, null)
                .until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
        walk.start("");
        notMadeUntilTheRetry(walk, "VAL_CALLEE_VERSION_ABSENT");
    }

    @Test
    void aCallNotMadeForItsCopyHasNoTimeUntilTheRetryThatMakesIt() throws Exception {
        Step pay = Step.call("Pay", "later", Step.Binding.LATEST, null, List.of(new Step.Copy("a", "x".repeat(60))), List.of())
                .until(List.of(after("TooLate", "PT1H"))).to("End");
        Walk walk = walk(pay, LATE, END);
        walk.store.load("later", 1, CHARGE, END);
        Walk.carriedOut(walk.store.decide(10, "cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":"
                + Walk.text("x") + "}}", Decision.Limits.of(256 * 1024, 60, 2048, 255, 1024 * 1024)));
        notMadeUntilTheRetry(walk, "VAL_VARIABLE_MAP_TOO_LARGE");
    }

    /** The call, Incident by {@code code}, is made by a retry two hours later: its deadline of an hour runs from then. */
    private static void notMadeUntilTheRetry(Walk walk, String code) throws Exception {
        assertEquals(code, walk.instance().get("incident").get("code").asText());
        assertFalse(walk.instance().has("time") || walk.instance().has("calledInstance"));
        assertNull(walk.store.last(3, "rec.3.time.>"), "no deadline runs");
        walk.store.load("later", 1, CHARGE, END);
        walk.store.clock = Clock.fixed(NOW.plusSeconds(7200), ZoneOffset.UTC);
        Walk.carriedOut(walk.store.decide(11, "cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}", Walk.LIMITS));
        assertFalse(walk.instance().has("incident"));
        assertTrue(walk.instance().has("calledInstance"));
        assertEquals(time("TooLate", "2027-03-01T15:00:00Z", 11), walk.instance().get("time").toString());
        assertEquals("TooLate 2027-03-01T15:00:00Z RUNNING", record(walk, "rec.3.time.3-10-1.11"));
    }

    @Test
    void aJobWhoseInputWasOverTheLimitStaysIncidentByItsDeadlineOnceTheLimitIsRaised() throws Exception {
        Walk walk = walk(CHECK.with(List.of(new Step.Parameter("in", "${a}")), List.of())
                .until(List.of(after("TooLate", "${missing}"))).to("End"), LATE, END);
        Walk.carriedOut(walk.store.decide(10, "cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":"
                + Walk.text("x".repeat(60)) + "}}", Decision.Limits.of(256 * 1024, 120, 2048, 255, 1024 * 1024)));
        assertEquals("{\"code\":\"VAL_VARIABLE_MAP_TOO_LARGE\",\"input\":\"in\"}", Walk.incident(walk.job()));
        Walk.carriedOut(walk.store.decide(11, "cmd.3.retry.operator-1", "{\"instance\":\"3-10-1\"}", Walk.LIMITS));
        assertEquals("3-10-1-10 INCIDENT", walk.job().get("id").asText() + " " + walk.job().get("state").asText());
        assertEquals("{\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${missing}\"}",
                Walk.incident(walk.job()));
        assertFalse(walk.instance().has("time"));
    }

    @Test
    void aJobIssuedBeforeStaysIncidentByItsDeadlineAndWaitsOnceTheDeadlineHolds() throws Exception {
        Walk walk = walk(CHECK.with(List.of(new Step.Parameter("in", "${a > 10}")), List.of())
                .until(List.of(after("TooLate", "${wait}"))).to("End"), LATE, END);
        walk.start("");
        assertEquals("BUS_PARAMETER_NO_VALUE", walk.job().get("incident").get("code").asText());
        walk.set("a", Walk.number(11));
        walk.operator("retry");
        String incident = "\"code\":\"BUS_TIMER_NO_VALUE\",\"timer\":\"TooLate\",\"expression\":\"${wait}\"";
        assertEquals("{" + incident + "}", Walk.incident(walk.job()));
        assertEquals("{" + incident + ",\"job\":\"3-10-1-10\"}", Walk.incident(walk.instance()));
        assertFalse(walk.instance().has("time"));
        walk.set("wait", Walk.text("PT1H"));
        walk.operator("retry");
        JsonNode job = walk.job();
        assertEquals("3-10-1-10 WAITING 3", job.get("id").asText() + " " + job.get("state").asText() + " "
                + job.get("triesLeft"));
        assertFalse(job.has("incident") || walk.instance().has("incident"));
        assertEquals(time("TooLate", "2027-03-01T13:00:00Z", 12), walk.instance().get("time").toString());
    }

    @Test
    void aRetryWithinTheStepLeavesItsTimeAlone() throws Exception {
        Walk walk = withDeadlines(after("TooLate", "PT1H"));
        walk.start("");
        String running = walk.instance().get("time").toString();
        walk.error("REFUSED", null, null);
        assertEquals("INCIDENT", walk.job().get("state").asText());
        assertEquals(running, walk.instance().get("time").toString(), "an incident of a step that has started");
        walk.store.clock = Clock.fixed(NOW.plusSeconds(600), ZoneOffset.UTC);
        Decision d = walk.operator("retry");
        assertEquals("WAITING", walk.job().get("state").asText());
        assertEquals(running, walk.instance().get("time").toString());
        assertFalse(subjects(d).contains(TIME));
    }

    // ---- A time that cannot be read --------------------------------------------------------------------------------

    @Test
    void aTimeOutOfItsFormOrOfAnEventItsStepDoesNotHaveMakesTheInstanceFaulted() throws Exception {
        for (String time : List.of("5", "{\"event\":\"TooLate\",\"due\":\"soon\",\"start\":10}",
                "{\"event\":\"TooLate\",\"due\":\"2027-03-01T13:00:00Z\"}", time("Other", "2027-03-01T13:00:00Z", 10))) {
            Walk walk = withDeadlines(after("TooLate", "PT1H"));
            walk.start("");
            ObjectNode instance = (ObjectNode) walk.instance();
            instance.set("time", JSON.readTree(time));
            walk.store.put("rec.3.inst.3-10-1.orders", Forms.bytes(instance));
            Decision d = walk.refusable("");
            assertEquals("SYS_FOLD_UNPROCESSABLE", d.code(), time);
            assertEquals("FAULTED", walk.instance().get("state").asText(), time);
            assertEquals("TooLate 2027-03-01T13:00:00Z RUNNING", record(walk, TIME), time);
            // What could be read of it stays, and a cancel ends it; of a record not read, nothing says its start.
            boolean read = time.contains("Other");
            assertEquals(read ? time : "", walk.instance().path("time").toString(), time);
            assertEquals("carried out", walk.decide("cmd.3.cancel.operator-1", "{\"instance\":\"3-10-1\"}").result());
            assertFalse(walk.instance().has("time"), time);
            assertEquals(read ? "Other 2027-03-01T13:00:00Z ENDED" : "TooLate 2027-03-01T13:00:00Z RUNNING",
                    record(walk, TIME), time);
        }
    }

    // ---- Other ways a step ends ------------------------------------------------------------------------------------

    private static final Step.Catch REFUSED = new Step.Catch("Refused", "REFUSED", "Late", null, null);

    @Test
    void anErrorCaughtOnTheTaskOrOnTheCallEndsItsTime() throws Exception {
        Walk task = walk(CHECK.catching(List.of(REFUSED)).until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
        task.start("");
        task.error("REFUSED", null, null);
        assertEquals("Late", task.at());
        assertFalse(task.instance().has("time"));
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(task, TIME));
        // On a call, from a task with a deadline of its own: both end, and the instance at the event has none.
        Walk call = walk(Step.call("Pay", "billing", Step.Binding.LATEST, null).catching(List.of(REFUSED))
                .until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
        call.store.load("billing", 1, CHARGE.until(List.of(after("Slow", "PT2H"))).to("End"), LATE, END);
        call.start("");
        Decision d = Walk.carriedOut(call.decide("cmd.3.error.worker-1.charge", "{\"instance\":\"3-10-2\",\"step\":\"Charge\","
                + "\"job\":\"3-10-2-10\",\"try\":1,\"errorCode\":\"REFUSED\"}"));
        assertEquals("Refused ACTIVE", call.at() + " " + call.instance().get("state").asText());
        assertFalse(call.instance().has("time"));
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(call, TIME));
        assertEquals("Slow 2027-03-01T14:00:00Z ENDED", record(call, "rec.3.time.3-10-2.10"));
        assertEquals(List.of("rec.3.inst.3-10-2.billing", "rec.3.job.3-10-2.3-10-2-10.charge", "rec.3.inst.3-10-1.orders",
                "rec.3.time.3-10-2.10", TIME, "rec.3.out.worker-1.11", "rec.3.head"), subjects(d));
    }

    @Test
    void aStepThatStartsAndEndsInOneDecisionWritesNoTimeRecord() throws Exception {
        Walk walk = calling("PT1H", List.of());
        walk.store.load("billing", 2, END);
        Decision d = walk.start("");
        assertEquals("End complete", walk.at());
        assertFalse(walk.instance().has("time"));
        assertEquals(List.of(), subjects(d).stream().filter(subject -> subject.contains(".time.")).toList());
    }

    @Test
    void aCallerLeftToAGoOnHasNoTimeWhileItWaitsForIt() throws Exception {
        Walk walk = walk(Step.call("Mid", "mid", Step.Binding.LATEST, null).until(List.of(after("TooLate", "PT1H")))
                .to("End"), LATE, END);
        walk.store.load("mid", 1, Step.call("Leaf", "leaf", Step.Binding.LATEST, null), END);
        walk.store.load("leaf", 1, CHECK, END);
        goOn(walk, Walk.goOn(walk.start("")));
        Decision done = Walk.carriedOut(walk.decide("cmd.3.done.worker-1.check", "{\"instance\":\"3-11-1\",\"step\":\"Check\","
                + "\"job\":\"3-11-1-11\",\"try\":1}"));
        assertEquals("Mid", walk.at(), "its move on is the go on's");
        assertFalse(walk.instance().has("time"));
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
        goOn(walk, Walk.goOn(done));
        assertEquals("End complete", walk.at());
    }

    @Test
    void aCopyBackOverTheLimitLeavesTheTimeAndTheCallMadeAgainKeepsIt() throws Exception {
        Walk walk = new Walk(Decision.Limits.of(256 * 1024, 80, 2048, 255, 1024 * 1024),
                Step.call("Pay", "billing", Step.Binding.LATEST, null, List.of(), List.of(new Step.Copy("p", "y".repeat(60))))
                        .until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
        walk.store.clock = Clock.fixed(NOW, ZoneOffset.UTC);
        walk.store.load("billing", 1, CHARGE, END);
        walk.start("");
        String running = walk.instance().get("time").toString();
        charged(walk, "\"p\":" + Walk.number(5));
        assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", walk.instance().get("incident").get("code").asText());
        assertEquals(running, walk.instance().get("time").toString());
        walk.store.clock = Clock.fixed(NOW.plusSeconds(600), ZoneOffset.UTC);
        Decision d = walk.operator("retry");
        assertEquals("3-12-1", walk.instance().get("calledInstance").asText());
        assertEquals(running, walk.instance().get("time").toString(), "the time the step started with");
        assertFalse(subjects(d).contains(TIME));
    }

    @Test
    void theTimesOfADecisionMadeAgainWithMoreReadsRunFromOneMoment() throws Exception {
        Walk walk = walk(Step.call("Pay", "billing", Step.Binding.LATEST, null).until(List.of(after("TooLate", "PT1H")))
                .to("End"), LATE, END);
        walk.store.load("billing", 1, Step.timer("Pause", Loaded.duration("PT1H")), END);
        int[] read = {0};
        walk.store.clock = new Clock() {

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return NOW.plusSeconds(read[0]++);
            }
        };
        walk.start("");
        assertEquals(1, read[0]);
        assertEquals("TooLate 2027-03-01T13:00:00Z RUNNING", record(walk, TIME));
        assertEquals("Pause 2027-03-01T13:00:00Z RUNNING", record(walk, "rec.3.time.3-10-2.10"));
    }

    @Test
    void aCancelCountsTheTimeRecordsInItsBatchAndItsGoOnTakesTheRest() throws Exception {
        Walk walk = walk(END);
        int depth = 700;
        for (int k = 1; k <= depth; k++) {
            ObjectNode node = ReadsTest.instance("3-" + k + "-1", "chain", "ACTIVE", k < depth ? "3-" + (k + 1) + "-1" : null);
            if (k > 1) node.put("callingInstance", "3-" + (k - 1) + "-1");
            node.set("time", JSON.readTree(time("TooLate", "2027-03-01T13:00:00Z", k)));
            walk.store.put("rec.3.inst.3-" + k + "-1.chain", Forms.bytes(node));
        }
        Decision first = walk.decide("cmd.3.cancel.operator-1", "{\"instance\":\"3-1-1\"}");
        assertEquals("carried out", first.result());
        assertEquals(Decision.BATCH_RECORDS, first.records().size(), "499 instances, each with its time record");
        assertEquals(new Decision.GoOn("3-499-1", 10, "3-500-1"), Walk.goOn(first));
        Decision rest = walk.decide("cmd.3.go-on.n1",
                "{\"instance\":\"3-499-1\",\"revision\":10,\"below\":\"3-500-1\"}");
        assertEquals("carried out", rest.result());
        for (int k = 1; k <= depth; k++) {
            assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, "rec.3.time.3-" + k + "-1." + k), "3-" + k + "-1");
        }
    }

    @Test
    void anInstanceWithAJobAndATimeThatDoesNotFitInTheBatchByOneRecordIsLeftToTheGoOn() throws Exception {
        Walk walk = walk(END);
        // 498 instances of two records each, then one of three: with the outcome and the head, 1001 records.
        int depth = 499;
        for (int k = 1; k <= depth; k++) {
            ObjectNode node = ReadsTest.instance("3-" + k + "-1", "chain", "ACTIVE", k < depth ? "3-" + (k + 1) + "-1" : null);
            if (k > 1) node.put("callingInstance", "3-" + (k - 1) + "-1");
            node.set("time", JSON.readTree(time("TooLate", "2027-03-01T13:00:00Z", k)));
            walk.store.put("rec.3.inst.3-" + k + "-1.chain", Forms.bytes(node));
        }
        String job = "rec.3.job.3-499-1.3-499-1-5.check";
        walk.store.put(job, Forms.bytes(JSON.readTree("{\"kind\":\"job\",\"id\":\"3-499-1-5\",\"instance\":\"3-499-1\","
                + "\"workflow\":\"chain\",\"version\":1,\"step\":\"S\",\"type\":\"check\",\"try\":1,\"triesLeft\":3,"
                + "\"state\":\"WAITING\",\"revision\":5,\"data\":{}}")));
        Decision first = walk.decide("cmd.3.cancel.operator-1", "{\"instance\":\"3-1-1\"}");
        assertEquals(Decision.BATCH_RECORDS - 2, first.records().size());
        assertEquals(new Decision.GoOn("3-498-1", 10, "3-499-1"), Walk.goOn(first));
        assertEquals("WAITING", JSON.readTree(walk.store.get(job)).get("state").asText());
        Walk.carriedOut(walk.decide("cmd.3.go-on.n1", "{\"instance\":\"3-498-1\",\"revision\":10,\"below\":\"3-499-1\"}"));
        assertEquals("CANCELLED", JSON.readTree(walk.store.get(job)).get("state").asText());
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, "rec.3.time.3-499-1.499"));
    }

    // ---- A time comes ----------------------------------------------------------------------------------------------

    /** The command that says the time of the instance's step that started at {@code start} has come. */
    private static Decision comes(Walk walk, long start) throws Exception {
        return walk.decide("cmd.3.time-passed.n1", "{\"instance\":\"3-10-1\",\"start\":" + start + "}");
    }

    private static void refused(Walk walk, String code, Decision d) throws Exception {
        assertEquals("refused " + code, d.result() + " " + d.code());
        assertEquals(2, d.records().size(), "only the outcome and the head");
    }

    @Test
    void aTimeThatComesAtATimerEventMovesTheInstanceAlongItsPathOnce() throws Exception {
        Walk walk = walk(Step.timer("Pause", Loaded.duration("PT2H")), CHECK, END);
        walk.start("\"a\":" + Walk.number(1));
        Decision d = Walk.carriedOut(comes(walk, 10));
        assertEquals("Check ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
        assertFalse(walk.instance().has("time"));
        assertEquals("{\"a\":" + Walk.number(1) + "}", walk.instance().get("data").toString());
        assertEquals(List.of("check"), d.issued());
        assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.job.3-10-1.3-10-1-11.check", TIME, "rec.3.out.n1.11",
                "rec.3.head"), subjects(d));
        assertEquals("Pause 2027-03-01T14:00:00Z ENDED", record(walk, TIME));
        refused(walk, "BUS_INVALID_STATE", comes(walk, 10));
    }

    @Test
    void aTimeThatComesAtATaskCancelsItsJobInAnyStateAndTakesTheDeadlinesPath() throws Exception {
        for (String state : List.of("WAITING", "IN_PROCESSING", "RETRY_WAITING", "INCIDENT")) {
            Walk walk = withDeadlines(after("Later", "PT2H"), after("TooLate", "PT1H"));
            walk.start("\"a\":" + Walk.number(1));
            String reference = "{\"instance\":\"3-10-1\",\"step\":\"Check\",\"job\":\"3-10-1-10\"";
            switch (state) {
                case "IN_PROCESSING" -> Walk.carriedOut(walk.decide("cmd.3.take.worker-1.check", reference + "}"));
                case "RETRY_WAITING" ->
                        Walk.carriedOut(walk.decide("cmd.3.failure.worker-1.check", reference + ",\"try\":1}"));
                case "INCIDENT" -> walk.error("REFUSED", null, null);
                default -> {
                }
            }
            assertEquals(state, walk.job("3-10-1-10").get("state").asText());
            Decision d = Walk.carriedOut(comes(walk, 10));
            assertEquals("CANCELLED", walk.job("3-10-1-10").get("state").asText(), state);
            assertFalse(walk.job("3-10-1-10").has("incident"), state);
            assertEquals("Late ACTIVE", walk.at() + " " + walk.instance().get("state").asText(), state);
            assertFalse(walk.instance().has("incident") || walk.instance().has("time"), state);
            assertEquals("{\"a\":" + Walk.number(1) + "}", walk.instance().get("data").toString(), state);
            assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME), state);
            assertEquals(List.of("late"), d.issued(), state);
            assertEquals(1, d.messages().size(), "the new job's alone: " + state);
            // The worker's report for the Cancelled job comes after the deadline.
            refused(walk, "BUS_INVALID_STATE", walk.decide("cmd.3.done.worker-1.check", reference + ",\"try\":1}"));
        }
    }

    @Test
    void aTimeOfAnotherStartOrOfAStepLeftChangesNothing() throws Exception {
        Walk walk = withDeadlines(after("TooLate", "PT1H"));
        walk.start("");
        String before = walk.instance().toString();
        refused(walk, "BUS_INVALID_STATE", comes(walk, 9));
        assertEquals(before, walk.instance().toString());
        walk.done("");
        refused(walk, "BUS_INVALID_STATE", comes(walk, 10));
        Walk faulted = withDeadlines(after("TooLate", "PT1H"));
        faulted.start("");
        ObjectNode instance = (ObjectNode) faulted.instance();
        faulted.store.put("rec.3.inst.3-10-1.orders", Forms.bytes(instance.put("state", "FAULTED")));
        refused(faulted, "BUS_INVALID_STATE", comes(faulted, 10));
        assertEquals(time("TooLate", "2027-03-01T13:00:00Z", 10), faulted.instance().get("time").toString());
        faulted.operator("cancel");
        assertEquals("TERMINATED", faulted.instance().get("state").asText());
        refused(faulted, "BUS_INVALID_STATE", comes(faulted, 10));
    }

    @Test
    void aTimePassedIsCheckedAsAnyCommandOfTheEngine() throws Exception {
        Walk walk = withDeadlines(after("TooLate", "PT1H"));
        walk.start("");
        for (String body : List.of("no json", "{\"instance\":\"x\",\"start\":10}", "{\"instance\":\"3-10-1\",\"start\":0}",
                "{\"instance\":\"3-10-1\",\"start\":\"10\"}")) {
            refused(walk, "VAL_ENVELOPE_UNDECODABLE", walk.decide("cmd.3.time-passed.n1", body));
        }
        refused(walk, "VAL_COMMAND_CARRIER_MISMATCH",
                walk.decide("cmd.3.time-passed.n1.more", "{\"instance\":\"3-10-1\",\"start\":10}"));
        for (String body : List.of("{\"instance\":\"3-10-1\"}", "{\"start\":10}")) {
            refused(walk, "VAL_REQUIRED_FIELD", walk.decide("cmd.3.time-passed.n1", body));
        }
        for (String id : List.of("3-99-1", "4-10-1")) {
            refused(walk, "RES_NOT_FOUND",
                    walk.decide("cmd.3.time-passed.n1", "{\"instance\":\"" + id + "\",\"start\":10}"));
        }
        refused(walk, "VAL_PAYLOAD_TOO_LARGE", walk.store.decide(90, "cmd.3.time-passed.n1",
                "{\"instance\":\"3-10-1\",\"start\":10}", Decision.Limits.of(10, 512 * 1024, 2048, 255, 1024 * 1024)));
        assertEquals("Check", walk.at());
        assertEquals(new Needs("3-10-1", null, true, true), Decide.needs(3, "cmd.3.time-passed.n1",
                "{\"instance\":\"3-10-1\",\"start\":10}".getBytes(java.nio.charset.StandardCharsets.UTF_8), Walk.LIMITS));
    }

    @Test
    void aTimeThatComesWhileTheInstanceIsRestrictedIsNotedAndTheLiftDoesWhatItWouldHaveDone() throws Exception {
        for (boolean incident : new boolean[] {false, true}) {
            Walk walk = withDeadlines(after("TooLate", "PT1H"));
            walk.start("");
            if (incident) walk.error("REFUSED", null, null);
            walk.operator("restrict");
            String job = walk.job().toString();
            Decision noted = Walk.carriedOut(comes(walk, 10));
            assertEquals(List.of("rec.3.inst.3-10-1.orders"), subjects(noted).subList(0, noted.records().size() - 2));
            assertEquals("Check RESTRICTED", walk.at() + " " + walk.instance().get("state").asText());
            assertTrue(walk.instance().get("time").get("come").asBoolean());
            assertEquals(job, walk.job().toString(), "its job stays as it is");
            assertEquals("TooLate 2027-03-01T13:00:00Z RUNNING", record(walk, TIME));
            refused(walk, "BUS_INVALID_STATE", comes(walk, 10));
            if (!incident) refused(walk, "RES_INSTANCE_RESTRICTED", walk.refusable(""));
            Decision lifted = walk.operator("lift");
            assertEquals("Late ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
            assertFalse(walk.instance().has("incident") || walk.instance().has("time"));
            assertEquals("CANCELLED", walk.job("3-10-1-10").get("state").asText());
            assertEquals(List.of("late"), lifted.issued());
            assertEquals(1, lifted.messages().size(), "the Cancelled job is written to no channel");
            assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
        }
        Walk pause = walk(Step.timer("Pause", Loaded.duration("PT2H")), CHECK, END);
        pause.start("");
        pause.operator("restrict");
        Walk.carriedOut(comes(pause, 10));
        assertEquals("Pause", pause.at());
        pause.operator("lift");
        assertEquals("Check", pause.at());
    }

    @Test
    void aDeadlinesPathBackToItsStepStartsItAnewWithItsOwnTime() throws Exception {
        Walk walk = walk(CHECK.until(List.of(new Step.Deadline("TooLate", Loaded.duration("PT1H"), "Check"))).to("End"), END);
        walk.start("");
        Walk.carriedOut(comes(walk, 10));
        assertEquals("Check", walk.at());
        assertEquals("CANCELLED", walk.job("3-10-1-10").get("state").asText());
        assertEquals("3-10-1-11 WAITING", walk.job().get("id").asText() + " " + walk.job().get("state").asText());
        assertEquals(time("TooLate", "2027-03-01T13:00:00Z", 11), walk.instance().get("time").toString());
        assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
        assertEquals("TooLate 2027-03-01T13:00:00Z RUNNING", record(walk, "rec.3.time.3-10-1.11"));
        refused(walk, "BUS_INVALID_STATE", comes(walk, 10));
    }

    @Test
    void theDecisionOfATimeGoesOnToTheNextPlaceTheInstanceWaitsAt() throws Exception {
        Step pause = Step.timer("Pause", Loaded.duration("PT1H"));
        Walk gateway = walk(pause, Step.gateway("Gate", List.of(Walk.path("p", "Late", "${a == 1}")), null), LATE, END);
        gateway.start("\"a\":" + Walk.number(1));
        Walk.carriedOut(comes(gateway, 10));
        assertEquals("Late", gateway.at());
        Walk second = walk(pause, Step.timer("Again", Loaded.duration("PT3H")), END);
        second.start("");
        Walk.carriedOut(comes(second, 10));
        assertEquals(time("Again", "2027-03-01T15:00:00Z", 11), second.instance().get("time").toString());
        Walk call = walk(pause, Step.call("Pay", "billing", Step.Binding.LATEST, null), END);
        call.store.load("billing", 1, CHARGE, END);
        call.start("");
        Walk.carriedOut(comes(call, 10));
        assertEquals("Pay 3-11-1", call.at() + " " + call.instance().get("calledInstance").asText());
        Walk end = walk(pause, END);
        end.start("");
        Walk.carriedOut(comes(end, 10));
        assertEquals("End complete", end.at());
        Walk error = walk(pause, Step.end("Lost", new Step.EndError("LOST", null)));
        error.start("");
        Walk.carriedOut(comes(error, 10));
        assertEquals("Lost BUS_UNHANDLED_BPMN_ERROR", error.at() + " "
                + error.instance().get("incident").get("code").asText());
    }

    // ---- A call's deadline -----------------------------------------------------------------------------------------

    private static JsonNode instance(Walk walk, String id, String workflow) throws Exception {
        return JSON.readTree(walk.store.get("rec.3.inst." + id + "." + workflow));
    }

    /** A walk at a call with a deadline whose called instance calls another, which stands at a task with a deadline. */
    private static Walk chain() throws Exception {
        Walk walk = walk(Step.call("Mid", "mid", Step.Binding.LATEST, null, List.of(), List.of(new Step.Copy("r", "r")))
                .catching(List.of(REFUSED)).until(List.of(after("TooLate", "PT1H"))).to("End"), LATE, END);
        walk.store.load("mid", 1, Step.call("Leaf", "leaf", Step.Binding.LATEST, null), END);
        walk.store.load("leaf", 1, CHECK.until(List.of(after("Slow", "PT2H"))).to("End"), LATE, END);
        goOn(walk, Walk.goOn(walk.start("")));
        return walk;
    }

    private static String leaf(String kind, String more) {
        return "{\"instance\":\"3-11-1\",\"step\":\"Check\",\"job\":\"3-11-1-11\",\"try\":1" + more + "}";
    }

    @Test
    void aCallsDeadlineEndsTheChainBelowAndItsGoOnMovesTheInstanceAlongThePath() throws Exception {
        for (String state : List.of("ACTIVE", "RESTRICTED", "FAULTED")) {
            Walk walk = chain();
            // The job below is Incident in the last run.
            if (state.equals("FAULTED")) {
                Walk.carriedOut(walk.decide("cmd.3.failure.worker-1.check", leaf("failure", ",\"triesLeft\":0")));
                assertTrue(JSON.readTree(walk.store.get("rec.3.job.3-11-1.3-11-1-11.check")).has("incident"));
            }
            ObjectNode mid = (ObjectNode) instance(walk, "3-10-2", "mid");
            walk.store.put("rec.3.inst.3-10-2.mid", Forms.bytes(mid.put("state", state)));
            Decision d = Walk.carriedOut(comes(walk, 10));
            long at = d.head().decided();
            assertEquals(List.of("rec.3.inst.3-10-1.orders", "rec.3.inst.3-10-2.mid", "rec.3.inst.3-11-1.leaf",
                    "rec.3.job.3-11-1.3-11-1-11.check", TIME, "rec.3.time.3-11-1.11", "rec.3.out.n1." + at, "rec.3.head"),
                    subjects(d), state);
            assertEquals("TooLate ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
            assertFalse(walk.instance().has("time") || walk.instance().has("calledInstance") || walk.instance().has("incident"));
            assertEquals("{}", walk.instance().get("data").toString(), "nothing is copied");
            assertEquals("TERMINATED", instance(walk, "3-10-2", "mid").get("state").asText(), state);
            assertEquals("TERMINATED", instance(walk, "3-11-1", "leaf").get("state").asText(), state);
            JsonNode job = JSON.readTree(walk.store.get("rec.3.job.3-11-1.3-11-1-11.check"));
            assertEquals("CANCELLED false", job.get("state").asText() + " " + job.has("incident"), state);
            assertEquals("TooLate 2027-03-01T13:00:00Z ENDED", record(walk, TIME));
            assertEquals("Slow 2027-03-01T14:00:00Z ENDED", record(walk, "rec.3.time.3-11-1.11"));
            assertEquals(new Decision.GoOn("3-10-1", at), Walk.goOn(d));
            goOn(walk, Walk.goOn(d));
            assertEquals("Late", walk.at());
            refused(walk, "BUS_INVALID_STATE",
                    walk.decide("cmd.3.go-on.n1", "{\"instance\":\"3-10-1\",\"revision\":" + at + "}"));
        }
    }

    @Test
    void aCallStepInIncidentAfterItsCallWasMadeEndsByItsDeadlineToo() throws Exception {
        // By a copy back over the limit, its called instance Complete; and then by a version no longer there.
        for (boolean retried : new boolean[] {false, true}) {
            Walk walk = new Walk(Decision.Limits.of(256 * 1024, 80, 2048, 255, 1024 * 1024),
                    Step.call("Pay", "billing", Step.Binding.LATEST, null, List.of(),
                            List.of(new Step.Copy("p", "y".repeat(60)))).until(List.of(after("TooLate", "PT1H"))).to("End"),
                    LATE, END);
            walk.store.clock = Clock.fixed(NOW, ZoneOffset.UTC);
            walk.store.load("billing", 1, CHARGE, END);
            walk.start("");
            charged(walk, "\"p\":" + Walk.number(5));
            if (retried) {
                walk.store.remove("rec.1.ver.billing.1");
                walk.operator("retry");
            }
            assertEquals(retried ? "VAL_CALLEE_VERSION_ABSENT" : "VAL_VARIABLE_MAP_TOO_LARGE",
                    walk.instance().get("incident").get("code").asText());
            Decision d = Walk.carriedOut(comes(walk, 10));
            assertEquals("TooLate ACTIVE", walk.at() + " " + walk.instance().get("state").asText());
            assertFalse(walk.instance().has("incident") || walk.instance().has("calledInstance"));
            assertEquals("COMPLETE", instance(walk, "3-10-2", "billing").get("state").asText());
            goOn(walk, Walk.goOn(d));
            assertEquals("Late", walk.at());
        }
    }

    @Test
    void ofACalledInstancesEndACatchAndADeadlineTheFirstDecidedEndsTheStep() throws Exception {
        Walk ended = calling("PT1H", List.of());
        ended.start("");
        charged(ended, "");
        refused(ended, "BUS_INVALID_STATE", comes(ended, 10));
        Walk caught = chain();
        Walk.carriedOut(caught.decide("cmd.3.error.worker-1.check", leaf("error", ",\"errorCode\":\"REFUSED\"")));
        assertEquals("Refused", caught.at());
        refused(caught, "BUS_INVALID_STATE", comes(caught, 10));
        Walk late = chain();
        Walk.carriedOut(comes(late, 10));
        refused(late, "BUS_INVALID_STATE", late.decide("cmd.3.done.worker-1.check", leaf("done", "")));
        refused(late, "BUS_INVALID_STATE",
                late.decide("cmd.3.error.worker-1.check", leaf("error", ",\"errorCode\":\"REFUSED\"")));
        assertEquals("TooLate", late.at());
    }

    @Test
    void anInstanceRestrictedAfterOrBeforeItsCallsDeadlineLeavesAtItsLift() throws Exception {
        Walk after = chain();
        Decision deadline = Walk.carriedOut(comes(after, 10));
        after.operator("restrict");
        refused(after, "BUS_INVALID_STATE", after.decide("cmd.3.go-on.n1", "{\"instance\":\"3-10-1\",\"revision\":12}"));
        assertEquals("TooLate RESTRICTED", after.at() + " " + after.instance().get("state").asText());
        assertEquals(List.of("late"), after.operator("lift").issued());
        assertEquals("Late", after.at());
        assertEquals(new Decision.GoOn("3-10-1", 12), Walk.goOn(deadline));
        Walk before = chain();
        before.operator("restrict");
        Walk.carriedOut(comes(before, 10));
        assertEquals("Mid", before.at());
        assertEquals("ACTIVE", instance(before, "3-11-1", "leaf").get("state").asText(), "nothing ends until the lift");
        Decision lifted = before.operator("lift");
        assertEquals("TooLate ACTIVE", before.at() + " " + before.instance().get("state").asText());
        assertEquals("TERMINATED", instance(before, "3-11-1", "leaf").get("state").asText());
        goOn(before, Walk.goOn(lifted));
        assertEquals("Late", before.at());
    }

    /** A walk at a call with a deadline whose chain below holds {@code depth} instances, as many as no batch holds. */
    private static Walk longChain(int depth) throws Exception {
        Walk walk = walk(Step.call("Mid", "chain", Step.Binding.LATEST, null).until(List.of(after("TooLate", "PT1H")))
                .to("End"), LATE, END);
        walk.store.load("chain", 1, Step.call("Again", "chain", Step.Binding.LATEST, null), CHECK, END);
        ObjectNode root = ReadsTest.instance("3-10-1", "orders", "ACTIVE", "3-101-1").put("version", 1).put("step", "Mid");
        root.set("time", JSON.readTree(time("TooLate", "2027-03-01T13:00:00Z", 10)));
        walk.store.put("rec.3.inst.3-10-1.orders", Forms.bytes(root));
        for (int k = 1; k <= depth; k++) {
            ObjectNode node = ReadsTest.instance("3-" + (100 + k) + "-1", "chain", "ACTIVE",
                    k < depth ? "3-" + (101 + k) + "-1" : null).put("version", 1).put("step", k < depth ? "Again" : "Check");
            node.put("callingInstance", k == 1 ? "3-10-1" : "3-" + (99 + k) + "-1");
            walk.store.put("rec.3.inst.3-" + (100 + k) + "-1.chain", Forms.bytes(node));
        }
        return walk;
    }

    @Test
    void aChainLongerThanABatchIsEndedByASecondGoOnInEitherOrder() throws Exception {
        for (int order = 0; order < 3; order++) {
            Walk walk = longChain(1500);
            Decision d = walk.store.decide(3000, "cmd.3.time-passed.n1", "{\"instance\":\"3-10-1\",\"start\":10}", Walk.LIMITS);
            assertEquals("carried out", d.result());
            assertEquals(Decision.BATCH_RECORDS, d.records().size(), "the instance, its time record and 996 below");
            assertEquals(List.of(new Decision.GoOn("3-10-1", 3000), new Decision.GoOn("3-1096-1", 3000, "3-1097-1")), d.goOns());
            assertEquals(2, d.goOns().stream().map(Decision.GoOn::id).distinct().count());
            String move = "{\"instance\":\"3-10-1\",\"revision\":3000}";
            String rest = "{\"instance\":\"3-1096-1\",\"revision\":3000,\"below\":\"3-1097-1\"}";
            // The move first; the rest first; and the instance restricted before either, which leaves at its lift.
            long at = 3001;
            if (order == 2) {
                Walk.carriedOut(walk.store.decide(at++, "cmd.3.restrict.operator-1", "{\"instance\":\"3-10-1\"}", Walk.LIMITS));
            }
            for (String body : order == 0 ? List.of(move, rest) : List.of(rest, move)) {
                Decision next = walk.store.decide(at++, "cmd.3.go-on.n1", body, Walk.LIMITS);
                assertEquals(order == 2 && body.equals(move) ? "refused" : "carried out", next.result(), order + body);
            }
            if (order == 2) {
                assertEquals("TooLate", walk.at());
                Walk.carriedOut(walk.store.decide(at++, "cmd.3.lift.operator-1", "{\"instance\":\"3-10-1\"}", Walk.LIMITS));
            }
            assertEquals("Late", walk.at(), "order " + order);
            for (int k = 1; k <= 1500; k++) {
                assertEquals("TERMINATED", instance(walk, "3-" + (100 + k) + "-1", "chain").get("state").asText());
            }
            for (String body : List.of(move, rest)) {
                assertEquals("refused", walk.store.decide(at++, "cmd.3.go-on.n1", body, Walk.LIMITS).result());
            }
        }
    }

    @Test
    void anInstanceBelowACallThatWasLeftIsDecidedByItsOwnState() throws Exception {
        for (boolean error : new boolean[] {false, true}) {
            // The instance of the call has left it by the deadline, and the chain's go on has not come to the one below.
            Walk walk = calling("PT1H", List.of(new Step.Copy("r", "r")));
            walk.start("");
            ObjectNode left = (ObjectNode) walk.instance();
            left.remove(List.of("calledInstance", "time"));
            walk.store.put("rec.3.inst.3-10-1.orders", Forms.bytes(left.put("step", "TooLate")));
            String before = walk.instance().toString();
            if (!error) {
                Decision d = charged(walk, "\"r\":" + Walk.number(5));
                assertEquals("COMPLETE", instance(walk, "3-10-2", "billing").get("state").asText());
                assertEquals(List.of(), d.goOns());
            } else {
                Walk.carriedOut(walk.decide("cmd.3.error.worker-1.charge", "{\"instance\":\"3-10-2\",\"step\":\"Charge\","
                        + "\"job\":\"3-10-2-10\",\"try\":1,\"errorCode\":\"REFUSED\"}"));
                JsonNode incident = instance(walk, "3-10-2", "billing").get("incident");
                assertEquals("BUS_UNHANDLED_BPMN_ERROR 3-10-1", incident.get("code").asText() + " "
                        + incident.get("notAsked").asText());
                assertTrue(incident.get("reason").asText().endsWith(
                        "; the calling instance 3-10-1 was not asked: it has left the call"), incident.toString());
            }
            assertEquals(before, walk.instance().toString(), "the instance of the call is not changed");
        }
    }
}
