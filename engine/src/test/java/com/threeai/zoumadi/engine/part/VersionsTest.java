// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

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
