// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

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
    private static final byte[] RECORD = Version.record(new Workflow("orders.approval", List.of(
            Step.task("Check", "check.credit", 5, Duration.ofSeconds(30)),
            Step.call("Pay", "billing", Step.Binding.LOAD, 4L),
            Step.task("Ship", "ship", 3, Duration.ofSeconds(10)), Step.end("End"))), 2, 9, "<file/>");

    @Test
    void theStepsOfAVersionAreThoseItsRecordHolds() {
        Versions versions = new Versions();
        assertFalse(versions.knows("orders.approval", 2));
        Version read = versions.of(SUBJECT, RECORD);
        assertTrue(versions.knows("orders.approval", 2));
        assertEquals(5, versions.tries("orders.approval", 2, "Check"));
        assertEquals(Duration.ofSeconds(30), versions.wait("orders.approval", 2, "Check"));
        assertEquals(new Steps.Next("Pay", Steps.Next.What.CALL, null, 0), versions.next("orders.approval", 2, "Check"));
        assertEquals(new Steps.Next("Ship", Steps.Next.What.TASK, "ship", 3), versions.next("orders.approval", 2, "Pay"));
        assertEquals(new Steps.Next("End", Steps.Next.What.END, null, 0), versions.next("orders.approval", 2, "Ship"));
        // Kept once read: the same record again is not read again.
        assertSame(read, versions.of(SUBJECT, "not read".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aVersionNotReadOrAStepNotInItIsAnErrorTheDecisionDidNotForesee() {
        Versions versions = new Versions();
        assertThrows(IllegalStateException.class, () -> versions.tries("orders.approval", 2, "Check"));
        versions.of(SUBJECT, RECORD);
        assertThrows(IllegalStateException.class, () -> versions.tries("orders.approval", 2, "Pay"));
        assertThrows(IllegalStateException.class, () -> versions.next("orders.approval", 2, "End"));
        assertThrows(IllegalStateException.class, () -> versions.wait("orders.approval", 1, "Check"));
        assertNull(versions.of("rec.1.ver.orders.approval.3", RECORD), "a record under another number is not in its form");
        assertFalse(versions.knows("orders.approval", 3));
    }
}
