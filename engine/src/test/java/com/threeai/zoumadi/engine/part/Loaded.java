// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.expression.TimerTime;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Workflow versions as part one writes them, and starts decided as the part processor decides them, for the tests. */
final class Loaded {

    private Loaded() {
    }

    /** The steps, each task, call and timer event that says nothing of where it leads leading to the one after it. */
    static List<Step> line(Step... steps) {
        List<Step> line = new java.util.ArrayList<>();
        for (int k = 0; k < steps.length; k++) {
            boolean leads = steps[k].what() == Step.What.TASK || steps[k].what() == Step.What.CALL
                    || steps[k].what() == Step.What.TIMER;
            line.add(leads && steps[k].next() == null ? steps[k].to(steps[k + 1].id()) : steps[k]);
        }
        return line;
    }

    /** A timer event's duration, a constant or an expression. */
    static TimerTime duration(String text) {
        return ((TimerTime.Accepted) TimerTime.read(TimerTime.Place.DURATION, text)).time();
    }

    /** A timer event's date, a constant or an expression. */
    static TimerTime date(String text) {
        return ((TimerTime.Accepted) TimerTime.read(TimerTime.Place.DATE, text)).time();
    }

    /** The version {@code number} of {@code workflow}, with {@code steps}, read back from its record. */
    static Version version(String workflow, long number, Step... steps) {
        return Version.read(Version.subject(workflow, number),
                Version.record(new Workflow(workflow, line(steps)), number, 1, "<file/>"));
    }

    /** A version whose instances stand first at the task {@code Check} of job type {@code check}, then end. */
    static Version task(String workflow) {
        return version(workflow, 1, Step.task("Check", "check", 3, Duration.ofSeconds(10)), Step.end("End"));
    }

    /**
     * Decides the command as the part processor does: what {@link Decide#needs} names is read, each workflow whose
     * latest version is read having the version {@code task} gives it.
     */
    static Decision decide(int part, long position, String subject, String body, Head head, Decision.Limits limits) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Map<String, Version> latest = new HashMap<>();
        for (String workflow : Decide.needs(part, subject, bytes, limits).latest()) latest.put(workflow, task(workflow));
        return Decide.of(part, position, subject, bytes, head, limits, new Found(null, null, latest, List.of()),
                Steps.NONE);
    }

    /** Decides a start with the latest versions {@code latest}, as the part processor read them. */
    static Decision start(int part, long position, String subject, String body, Head head, Decision.Limits limits,
                          Map<String, Version> latest) {
        return Decide.of(part, position, subject, body.getBytes(StandardCharsets.UTF_8), head, limits,
                new Found(null, null, latest, List.of()), Steps.NONE);
    }
}
