// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.time;

import com.threeai.zoumadi.engine.part.Job;
import com.threeai.zoumadi.engine.part.TimeRecord;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * What the time keeper owes the parts held, and when: for a Retry waiting job at its record's time and its wait, for an
 * In processing job at its record's time and its type's work bound, and for a start of a step whose time runs at its
 * due moment; for a job in any other state and a time that has ended, nothing. A wait or a bound that would pass after
 * the last time the engine can count does not pass. The latest value of a record replaces its earlier one. It reads
 * neither the broker nor the clock.
 */
final class Dues {

    /**
     * A command the time keeper owes a part.
     *
     * @param part the part the command is for
     * @param of   the job, or the instance whose step has the time
     * @param last the job's revision when the time keeper read it, the last decision it saw for the job; or the start of
     *             the step
     * @param kind the command's kind as its channel names it: {@code wait-passed}, {@code bound-passed} or
     *             {@code time-passed}
     * @param at   when it is due
     */
    record Due(int part, String of, long last, String kind, Instant at) {

        /** Whether it is owed for a start of a step, and not for a job. */
        boolean ofAStep() {
            return kind.equals("time-passed");
        }

        /** The record it is owed for: a job has one, and each start of a step its own. */
        private String record() {
            return ofAStep() ? start(of, last) : of;
        }
    }

    /**
     * What the time keeper keeps of a record's latest value: no data, so that a reader's records wait to be read in
     * little room.
     *
     * @param record the record, as {@link Due#record()} names it
     * @param due    the command owed for it, or null when none is
     */
    record Seen(String record, Due due) {
    }

    private final Function<String, Duration> workBound;
    private final Map<String, Due> byRecord = new HashMap<>();
    private final TreeSet<Due> byTime = new TreeSet<>(Comparator.comparing(Due::at).thenComparing(Due::record));

    /** @param workBound the work bound of a job type */
    Dues(Function<String, Duration> workBound) {
        this.workBound = workBound;
    }

    /**
     * What the time keeper keeps of a record of {@code part}, a job's or a time's; null when it is not in its form.
     *
     * @param stored when the broker stored the record, which is when the decision that wrote it was stored
     */
    Seen read(int part, String subject, byte[] data, Instant stored) {
        try {
            if (subject.startsWith("rec." + part + ".time.")) {
                TimeRecord time = TimeRecord.read(subject, data);
                return time == null ? null : new Seen(start(time.instance(), time.start()), !time.runs() ? null
                        : new Due(part, time.instance(), time.start(), "time-passed", time.due()));
            }
            Job job = Job.read(subject, data);
            return job == null ? null : new Seen(job.id(), due(part, job, stored));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The command owed for the latest value of {@code job}, or null when it waits for no time. */
    private Due due(int part, Job job, Instant stored) {
        return switch (job.state()) {
            case "RETRY_WAITING" -> job.waitTime() == null ? null
                    : new Due(part, job.id(), job.revision(), "wait-passed", after(stored, job.waitTime()));
            case "IN_PROCESSING" -> new Due(part, job.id(), job.revision(), "bound-passed",
                    after(stored, workBound.apply(job.type())));
            default -> null;
        };
    }

    private static String start(String instance, long start) {
        return instance + "." + start;
    }

    /** A record of {@code part} the broker stored at {@code stored}: the latest value of its job or start. */
    void seen(int part, String subject, byte[] data, Instant stored) {
        seen(read(part, subject, data, stored));
    }

    /**
     * A record's latest value; null, a record not in its form, owes no command: a command naming its job faults it, and
     * nothing else reads a time record.
     */
    void seen(Seen seen) {
        if (seen == null) return;
        drop(seen.record());
        if (seen.due() != null) add(seen.due());
    }

    /**
     * {@code time} after {@code at}; a time past the last the engine can count is that last, {@link Instant#MAX}, which
     * does not pass.
     */
    static Instant after(Instant at, Duration time) {
        return time.compareTo(Duration.between(at, Instant.MAX)) >= 0 ? Instant.MAX : at.plus(time);
    }

    /** The earliest command owed, or null when none is. */
    Due next() {
        return byTime.isEmpty() ? null : byTime.first();
    }

    /** The broker took the command: it is owed no more, until a new value of its record. */
    void sent(Due due) {
        if (due.equals(byRecord.get(due.record()))) drop(due.record());
    }

    /** The broker did not take the command: it is owed again at {@code at}. */
    void later(Due due, Instant at) {
        if (!due.equals(byRecord.get(due.record()))) return;
        drop(due.record());
        add(new Due(due.part(), due.of(), due.last(), due.kind(), at));
    }

    /** The part is no longer held: no command is owed for its jobs and its steps. */
    void forget(int part) {
        byRecord.values().stream().filter(d -> d.part() == part).map(Due::record).toList().forEach(this::drop);
    }

    private void add(Due due) {
        byRecord.put(due.record(), due);
        byTime.add(due);
    }

    private void drop(String record) {
        Due due = byRecord.remove(record);
        if (due != null) byTime.remove(due);
    }
}
