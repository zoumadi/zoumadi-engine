// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a decision reads, by identity and from the leader: the latest
 * record under each identity, a read made only when the one before it found its record. A start, a load and a call
 * read the latest version of their workflows on part one; a decision that asks the steps of an
 * instance's version reads that version when the engine has not read it yet. A version read is kept, since none
 * changes, so the engine reads each once. The moment a decision is made at is the clock's when the decision asks for it.
 * The part processor reads from the broker, the tests from what they keep.
 */
final class Reads {

    /** The last record under {@code subjects} in the records of part {@code of}, or null when there is none. */
    interface Last {
        Found.Read last(int of, String subjects) throws InterruptedException;
    }

    private Reads() {
    }

    static Found found(int part, Needs needs, Versions versions, Last reader, Clock clock) throws InterruptedException {
        Map<String, Version> latest = new HashMap<>();
        for (String workflow : needs.latest()) {
            Found.Read read = reader.last(1, "rec.1.ver." + workflow + ".*");
            if (read != null) latest.put(workflow, versions.of(read.subject(), read.data()));
        }
        for (String subject : needs.versions()) {
            Found.Read read = reader.last(1, subject);
            if (read != null) versions.of(read.subject(), read.data());
        }
        Map<String, Found.Read> instances = new HashMap<>();
        for (String id : needs.instances()) instances.put(id, reader.last(part, instance(part, id)));
        Set<String> asked = new HashSet<>(needs.versions());
        if (needs.above() != null) {
            // The instance above an error, and the version it is bound to when the engine has not read it: its record
            // not found, or not in its form, reads no version.
            Found.Read read = reader.last(part, instance(part, needs.above()));
            instances.put(needs.above(), read);
            Instance bound = read == null ? null : Instance.read(read.subject(), read.data());
            if (bound != null && bound.version() > 0 && !versions.knows(bound.workflow(), bound.version())) {
                String subject = Version.subject(bound.workflow(), bound.version());
                Found.Read version = reader.last(1, subject);
                if (version != null) versions.of(version.subject(), version.data());
                asked.add(subject);
            }
        }
        List<Found.Below> below = needs.below() == null ? List.of() : below(part, needs.below(), reader);
        if (needs.instance() == null) {
            return new Found(null, null, latest, needs.files(), Set.copyOf(needs.latest()), instances,
                    asked, needs.below(), below, needs.moment() ? clock.instant() : null);
        }
        Found.Read instance = reader.last(part, instance(part, needs.instance()));
        if (instance == null) return Found.NOTHING;
        String job = needs.job() != null ? "rec." + part + ".job." + Forms.instanceOf(needs.job()) + "." + needs.job() + ".>"
                : needs.latestJob() ? "rec." + part + ".job." + needs.instance() + ".>" : null;
        Instance bound = needs.version() ? Instance.read(instance.subject(), instance.data()) : null;
        if (bound != null && bound.version() > 0 && !versions.knows(bound.workflow(), bound.version())) {
            // A version not found leaves the decision unable to go on: an error it did not foresee.
            Found.Read read = reader.last(1, Version.subject(bound.workflow(), bound.version()));
            if (read != null) versions.of(read.subject(), read.data());
        }
        return new Found(instance, job == null ? null : reader.last(part, job), latest, needs.files(),
                Set.copyOf(needs.latest()), instances, asked, needs.below(), below, null);
    }

    /**
     * The instances of a chain of calls from {@code first} down, each with its latest job: as many as one atomic batch
     * could end, up to one that has ended or whose record cannot be read, which the decision then finds; one not there
     * ends the chain.
     */
    private static List<Found.Below> below(int part, String first, Last reader) throws InterruptedException {
        List<Found.Below> below = new ArrayList<>();
        String next = first;
        while (next != null && below.size() < Decision.BATCH_RECORDS) {
            Found.Read read = reader.last(part, instance(part, next));
            if (read == null) break;
            below.add(new Found.Below(read, reader.last(part, "rec." + part + ".job." + next + ".>")));
            Instance called = Instance.read(read.subject(), read.data());
            if (called == null || called.ended()) break;
            next = called.calledInstance();
        }
        return below;
    }

    /** The subjects an instance's record is under: its identity before its workflow. */
    private static String instance(int part, String id) {
        return "rec." + part + ".inst." + id + ".>";
    }
}
