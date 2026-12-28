// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.expression.TimerTime;
import com.threeai.zoumadi.engine.expression.Value;
import com.threeai.zoumadi.engine.expression.Node;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The versions an engine has read give every decision its steps: a task's tries and wait and the step after another,
 * from the version an instance is bound to; a version is read once and kept, since it never changes.
 */
class VersionsTest {

    private static final String SUBJECT = "rec.1.ver.orders.approval.2";
    private static final byte[] RECORD = Version.record(new Workflow("orders.approval", Loaded.line(
            Step.task("Check", "check.credit", 5, Duration.ofSeconds(30)),
            Step.call("Pay", "billing", Step.Binding.LOAD, 4L),
            Step.task("Ship", "ship", 3, Duration.ofSeconds(10)), Step.end("End"))), 2, 9, "<file/>");

    @Test
    void theStepsOfAVersionAreThoseItsRecordHolds() {
        Versions versions = new Versions();
        assertFalse(versions.knows("orders.approval", 2));
        Version read = versions.of(SUBJECT, RECORD);
        assertTrue(versions.knows("orders.approval", 2));
        assertSame(read, versions.version("orders.approval", 2));
        assertEquals(5, read.at("Check").tries());
        assertEquals(Duration.ofSeconds(30), read.at("Check").waitTime());
        assertEquals("Check", read.first().id());
        assertEquals("Pay", read.after("Check").id());
        assertEquals("Ship", read.after("Pay").id());
        assertEquals("End", read.after("Ship").id());
        assertNull(read.after("End"), "an end leads nowhere");
        // Kept once read: the same record again is not read again.
        assertSame(read, versions.of(SUBJECT, "not read".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aVersionNotReadOrAStepNotInItIsAnErrorTheDecisionDidNotForesee() {
        Versions versions = new Versions();
        assertThrows(IllegalStateException.class, () -> versions.bound("orders.approval", 2));
        Version read = versions.of(SUBJECT, RECORD);
        assertSame(read, versions.bound("orders.approval", 2));
        assertNull(read.at("Other"));
        assertThrows(IllegalStateException.class, () -> read.node("${other}"));
        assertThrows(IllegalStateException.class, () -> versions.bound("orders.approval", 1));
        assertNull(versions.of("rec.1.ver.orders.approval.3", RECORD), "a record under another number is not in its form");
        assertFalse(versions.knows("orders.approval", 3));
    }

    @Test
    void aVersionsErrorEventsAndErrorEndEventsAreReadBackAndARecordWithNoneGivesStepsWithNone() throws Exception {
        List<Step> steps = List.of(
                Step.task("Check", "check", 3, Duration.ofSeconds(10)).to("End").catching(List.of(
                        new Step.Catch("Refused", "REFUSED", "Lost", "refusal", "text"),
                        new Step.Catch("Any", null, "End", null, null))),
                Step.call("Pay", "billing", Step.Binding.LATEST, null).to("End").catching(List.of(
                        new Step.Catch("Failed", "FAILED", "Gone", null, "why"))),
                Step.end("End"), Step.end("Lost", new Step.EndError("LOST", "A fixed detail")),
                Step.end("Gone", new Step.EndError("GONE", null)));
        byte[] record = Version.record(new Workflow("orders", steps), 1, 9, "<file/>");
        Version read = Version.read("rec.1.ver.orders.1", record);
        assertEquals(steps, read.steps);
        // A record that holds neither gives steps with no error event and end events with no error.
        String plain = new String(RECORD, StandardCharsets.UTF_8);
        assertFalse(plain.contains("catches") || plain.contains("error"), plain);
        Version none = Version.read(SUBJECT, RECORD);
        assertEquals(List.of(), none.at("Check").catches());
        assertEquals(List.of(), none.at("Pay").catches());
        assertNull(none.at("End").error());
        // A record whose error event leads to no step of it, or holds one of these out of its form, is no version.
        String text = new String(record, StandardCharsets.UTF_8);
        for (String[] change : new String[][]{{"\"to\":\"Gone\"", "\"to\":\"Nowhere\""}, {"\"to\":\"Gone\"", "\"to\":7"},
                {"\"code\":\"REFUSED\"", "\"code\":7"}, {"\"code\":\"REFUSED\"", "\"code\":\"\""},
                {"\"event\":\"Any\"", "\"event\":\"\""}, {"\"event\":\"Any\",", ""},
                {"\"codeItem\":\"refusal\"", "\"codeItem\":7"}, {"\"detailItem\":\"why\"", "\"detailItem\":\"\""},
                {"\"code\":\"GONE\"", "\"detail\":\"no code\""}, {"\"code\":\"GONE\"", "\"code\":\"\""},
                {"\"detail\":\"A fixed detail\"", "\"detail\":7"}, {"{\"code\":\"GONE\"}", "\"GONE\""},
                {"[{\"event\":\"Failed\",\"code\":\"FAILED\",\"to\":\"Gone\",\"detailItem\":\"why\"}]", "[]"},
                {"[{\"event\":\"Failed\",\"code\":\"FAILED\",\"to\":\"Gone\",\"detailItem\":\"why\"}]", "{}"}}) {
            assertTrue(text.contains(change[0]), change[0] + " in " + text);
            assertNull(Version.read("rec.1.ver.orders.1", text.replace(change[0], change[1]).getBytes(StandardCharsets.UTF_8)),
                    change[0] + " -> " + change[1]);
        }
    }

    @Test
    void aVersionsTimerEventsAndDeadlinesAreReadBackAndARecordOutOfTheirFormIsNoVersion() {
        TimerTime hour = Loaded.duration("PT1H");
        TimerTime due = Loaded.date("${due}");
        List<Step> steps = List.of(
                Step.task("Check", "check", 3, Duration.ofSeconds(10)).to("Pause")
                        .catching(List.of(new Step.Catch("Any", null, "End", null, null)))
                        .until(List.of(new Step.Deadline("Late", hour, "End"), new Step.Deadline("Later", due, "Check"))),
                Step.timer("Pause", due).to("Pay"),
                Step.call("Pay", "billing", Step.Binding.LATEST, null).to("End")
                        .until(List.of(new Step.Deadline("PayLate", Loaded.duration("PT2H"), "Gone"))),
                Step.end("End"), Step.end("Gone"));
        byte[] record = Version.record(new Workflow("orders", steps), 1, 9, "<file/>");
        assertEquals(List.of(), WireContract.errors("Version", record));
        Version read = Version.read("rec.1.ver.orders.1", record);
        assertEquals(steps, read.steps);
        assertEquals("Pay", read.after("Pause").id());
        assertEquals(List.of("End", "Check", "Gone", "End"), java.util.stream.Stream.of("Late", "Later", "PayLate", "Any")
                .map(event -> read.afterEvent(event).id()).toList(), "where a deadline's or an error event's path leads");
        assertNull(read.afterEvent("Pause"), "a timer event in a path is a step");
        // A record that holds neither gives steps with none.
        String plain = new String(RECORD, StandardCharsets.UTF_8);
        assertFalse(plain.contains("deadlines") || plain.contains("time"), plain);
        assertEquals(List.of(), Version.read(SUBJECT, RECORD).at("Check").deadlines());
        // A record that holds one of them out of its form, or a deadline that leads to no step of it, is no version.
        String text = new String(record, StandardCharsets.UTF_8);
        String late = "{\"event\":\"PayLate\",\"time\":{\"duration\":\"PT2H\"},\"to\":\"Gone\"}";
        String pause = "\"what\":\"TIMER\",\"next\":\"Pay\",\"time\":{\"date\":\"${due}\"}";
        for (String[] change : new String[][]{{"\"to\":\"Gone\"", "\"to\":\"Nowhere\""}, {"\"to\":\"Gone\"", "\"to\":7"},
                {"\"event\":\"PayLate\"", "\"event\":\"\""}, {"\"event\":\"PayLate\",", ""},
                {"{\"duration\":\"PT2H\"}", "{\"duration\":\"2h\"}"}, {"{\"duration\":\"PT2H\"}", "{\"duration\":\"${a.b}\"}"},
                {"{\"duration\":\"PT2H\"}", "{\"date\":\"PT2H\"}"}, {"{\"duration\":\"PT2H\"}", "{\"duration\":7}"},
                {"{\"duration\":\"PT2H\"}", "{}"}, {"{\"duration\":\"PT2H\"}", "\"PT2H\""},
                {"{\"duration\":\"PT2H\"}", "{\"duration\":\"PT2H\",\"date\":\"2027-03-01T12:00Z\"}"},
                {"\"time\":{\"duration\":\"PT2H\"},", ""}, {"[" + late + "]", "[]"}, {"[" + late + "]", late},
                {pause, "\"what\":\"TIMER\",\"next\":\"Pay\""}, {pause, pause.replace("\"next\":\"Pay\",", "")},
                {pause, pause.replace("Pay", "Nowhere")}, {pause, pause.replace("${due}", "tomorrow")}}) {
            assertTrue(text.contains(change[0]), change[0] + " in " + text);
            assertNull(Version.read("rec.1.ver.orders.1", text.replace(change[0], change[1]).getBytes(StandardCharsets.UTF_8)),
                    change[0] + " -> " + change[1]);
        }
    }

    @Test
    void eachConditionAndParameterIsReadOnceWithItsVersionAndOneOutsideTheLanguageIsNoVersion() {
        Version version = Loaded.version("orders", 1, Step.gateway("Gate", List.of(Walk.path("p", "Check", "${a > 1}"),
                Walk.path("q", "End", null)), "q"), Step.task("Check", "check", 3, Duration.ofSeconds(10)).with(
                List.of(new Step.Parameter("i", "text")), List.of(new Step.Parameter("o", "${a}"))), Step.end("End"));
        assertSame(version.node("${a > 1}"), version.node("${a > 1}"));
        assertEquals(new Node.Name("a"), version.node("${a}"));
        assertEquals(new Node.Constant(Value.text("text")), version.node("text"));
        assertNull(Loaded.version("orders", 1, Step.gateway("Gate", List.of(Walk.path("p", "End", "${a.b}")), null),
                Step.end("End")));
    }
}
