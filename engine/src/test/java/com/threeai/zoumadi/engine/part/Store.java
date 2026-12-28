// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A part's records and part one's versions as the broker keeps them, for the tests: each command is decided as the
 * part processor decides it, with the same reads ({@link Reads}), and what its decision writes is then kept.
 */
final class Store implements Reads.Last {

    /** For a decision that asks no moment: reading it is an error. */
    static final Clock NO_CLOCK = new Clock() {

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            throw new AssertionError("The decision read the clock");
        }
    };

    final int part;
    final Versions versions = new Versions();
    final List<Decision.GoOn> goOns = new ArrayList<>();
    /** The clock a decision's moment is read from; a test that works a duration out sets it. */
    Clock clock = NO_CLOCK;
    Head head;
    private final Map<String, byte[]> latest = new HashMap<>();
    private final Map<String, Long> written = new HashMap<>();
    private long sequence;

    Store(int part, Head head) {
        this.part = part;
        this.head = head;
    }

    /** Keeps a record as the broker would, its latest value under its subject. */
    void put(String subject, byte[] data) {
        latest.put(subject, data);
        written.put(subject, ++sequence);
    }

    /** Removes a record, as an outside service removes a finished one. */
    void remove(String subject) {
        latest.remove(subject);
        written.remove(subject);
    }

    /** Keeps the version {@code number} of a workflow of {@code steps}, as part one writes it. */
    void load(String workflow, long number, Step... steps) {
        put(Version.subject(workflow, number), Version.record(new Workflow(workflow, Loaded.line(steps)), number, 1, "<file/>"));
    }

    /** The latest value under {@code subject}, or null. */
    byte[] get(String subject) {
        return latest.get(subject);
    }

    @Override
    public Found.Read last(int of, String subjects) {
        String found = null;
        long at = -1;
        for (Map.Entry<String, Long> entry : written.entrySet()) {
            if (matches(subjects, entry.getKey()) && entry.getValue() > at) {
                found = entry.getKey();
                at = entry.getValue();
            }
        }
        return found == null ? null : new Found.Read(found, latest.get(found));
    }

    /** Decides the command at {@code position} as the part processor does, and keeps what it writes. */
    Decision decide(long position, String subject, String body, Decision.Limits limits) throws InterruptedException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Found found = Reads.found(part, Decide.needs(part, subject, bytes, limits), versions, this, clock);
        Decision decision = Decide.of(part, position, subject, bytes, head, limits, found, versions);
        for (int rounds = 1; decision.more() != null; rounds++) {
            // An error asks one calling instance at a time, 64 at most, beside what a decision asked before.
            if (rounds > 80) throw new AssertionError("The decision keeps asking for more: " + decision.more());
            found = found.with(Reads.found(part, decision.more(), versions, this, clock));
            decision = Decide.of(part, position, subject, bytes, head, limits, found, versions);
        }
        for (Record record : decision.records()) put(record.subject(), record.data());
        head = decision.head();
        goOns.addAll(decision.goOns());
        return decision;
    }

    /** Whether {@code subject} is one of {@code pattern}'s, as the broker matches them: '*' one token, '>' the rest. */
    static boolean matches(String pattern, String subject) {
        // The reads of a record by its identity: a subject, its last token '>'.
        if (pattern.endsWith(".>") && pattern.indexOf('*') < 0 && pattern.indexOf('>') == pattern.length() - 1) {
            return subject.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        String[] p = pattern.split("\\.");
        String[] s = subject.split("\\.");
        for (int k = 0; k < p.length; k++) {
            if (p[k].equals(">")) return s.length > k;
            if (k >= s.length || !p[k].equals("*") && !p[k].equals(s[k])) return false;
        }
        return p.length == s.length;
    }
}
