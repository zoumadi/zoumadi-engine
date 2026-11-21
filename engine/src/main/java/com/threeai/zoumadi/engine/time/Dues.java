// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.time;

import com.threeai.zoumadi.engine.part.Job;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The jobs of the parts held whose wait time or work bound runs, each with the time it passes:
 * a Retry waiting job at its record's time and its wait, an In
 * processing job at its record's time and its type's work bound; a job in any other state at no time. A wait or a bound
 * that would pass after the last time the engine can count does not pass. The latest record
 * of a job replaces its earlier one. It reads neither the broker nor the clock.
 */
final class Dues {

    /**
     * A command the time keeper owes a part.
     *
     * @param part     the job's part
     * @param job      the job's identity
     * @param revision the job's revision when the time keeper read it, the last decision it saw for the job
     * @param kind     the command's kind as its channel names it: {@code wait-passed} or {@code bound-passed}
     * @param at       when it is due
     */
    record Due(int part, String job, long revision, String kind, Instant at) {
    }

    private final Function<String, Duration> workBound;
    private final Map<String, Due> byJob = new HashMap<>();
    private final TreeSet<Due> byTime = new TreeSet<>(Comparator.comparing(Due::at).thenComparing(Due::job));

    /** @param workBound the work bound of a job type */
    Dues(Function<String, Duration> workBound) {
        this.workBound = workBound;
    }

    /**
     * What the time keeper keeps of a job record: no data, so that a reader's records wait to be read in little room.
     *
     * @param stored when the broker stored the record, which is when the decision that wrote it was stored
     */
    record Seen(int part, String job, String state, long revision, String type, Duration waitTime, Instant stored) {
    }

    /** What of a job record of {@code part} the time keeper keeps; null when the record is not in its form. */
    static Seen read(int part, String subject, byte[] data, Instant stored) {
        try {
            Job job = Job.read(subject, data);
            return job == null ? null
                    : new Seen(part, job.id(), job.state(), job.revision(), job.type(), job.waitTime(), stored);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A job record of {@code part} the broker stored at {@code stored}: the job's latest value. */
    void seen(int part, String subject, byte[] data, Instant stored) {
        seen(read(part, subject, data, stored));
    }

    /** The job's latest value; null, a record not in its form, owes no command: a command naming it faults it. */
    void seen(Seen job) {
        if (job == null) return;
        drop(job.job());
        Due due = switch (job.state()) {
            case "RETRY_WAITING" -> job.waitTime() == null ? null
                    : new Due(job.part(), job.job(), job.revision(), "wait-passed", after(job.stored(), job.waitTime()));
            case "IN_PROCESSING" -> new Due(job.part(), job.job(), job.revision(), "bound-passed",
                    after(job.stored(), workBound.apply(job.type())));
            default -> null;
        };
        if (due != null) add(due);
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

    /** The broker took the command: it is owed no more, until a new record of the job. */
    void sent(Due due) {
        if (due.equals(byJob.get(due.job()))) drop(due.job());
    }

    /** The broker did not take the command: it is owed again at {@code at}. */
    void later(Due due, Instant at) {
        if (!due.equals(byJob.get(due.job()))) return;
        drop(due.job());
        add(new Due(due.part(), due.job(), due.revision(), due.kind(), at));
    }

    /** The part is no longer held: no command is owed for its jobs. */
    void forget(int part) {
        byJob.values().stream().filter(d -> d.part() == part).map(Due::job).toList().forEach(this::drop);
    }

    private void add(Due due) {
        byJob.put(due.job(), due);
        byTime.add(due);
    }

    private void drop(String job) {
        Due due = byJob.remove(job);
        if (due != null) byTime.remove(due);
    }
}
