// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.WorkflowReader;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the part processor read for a decision: the latest record of
 * the instance and of the job, each null when none was found; the latest version of each workflow a start, a load or a
 * call names; a load's files as the workflow reader read them for {@link Decide#needs}; and what a decision asked for
 * beside: further instances, further versions, the instances of a chain of calls with their latest jobs, and the moment
 * it is made at.
 *
 * @param latest     each workflow's latest version, keyed by the workflow; a workflow with no version is absent, and
 * one
 *                   whose latest record is not in its form maps to null
 * @param latestRead the workflows whose latest version was read, found or not
 * @param instances  further instances by identity, each mapping to its latest record, or to null when none was found
 * @param versions   the subjects of the further versions read, found or not; one found is kept by the engine
 * @param belowOf    the first instance of the chain of calls read, or null
 * @param below      the instances from it down the chain, in its order, each with its latest job
 * @param moment     the moment the decision is made at, or null when it has not asked for it
 */
record Found(Read instance, Read job, Map<String, Version> latest, List<WorkflowReader.Read> files,
             Set<String> latestRead, Map<String, Read> instances, Set<String> versions, String belowOf,
             List<Below> below, Instant moment) {

    static final Found NOTHING = new Found(null, null);

    Found {
        latest = Collections.unmodifiableMap(new HashMap<>(latest));
        files = List.copyOf(files);
        latestRead = Set.copyOf(latestRead);
        instances = Collections.unmodifiableMap(new HashMap<>(instances));
        versions = Set.copyOf(versions);
        below = List.copyOf(below);
    }

    Found(Read instance, Read job) {
        this(instance, job, Map.of(), List.of());
    }

    Found(Read instance, Read job, Map<String, Version> latest, List<WorkflowReader.Read> files) {
        this(instance, job, latest, files, latest.keySet(), Map.of(), Set.of(), null, List.of(), null);
    }

    /**
     * What was read for the decision, with what it asked for since: a later read of the same record is kept, and of two
     * moments the first, so that a decision made again is made at the same moment.
     */
    Found with(Found more) {
        Map<String, Version> latest = new HashMap<>(this.latest);
        latest.putAll(more.latest);
        Set<String> latestRead = new HashSet<>(this.latestRead);
        latestRead.addAll(more.latestRead);
        Map<String, Read> instances = new HashMap<>(this.instances);
        instances.putAll(more.instances);
        Set<String> versions = new HashSet<>(this.versions);
        versions.addAll(more.versions);
        boolean chain = more.belowOf != null;
        return new Found(instance, job, latest, files, latestRead, instances, versions,
                chain ? more.belowOf : belowOf, chain ? more.below : below,
                moment != null ? moment : more.moment);
    }

    /** One record as the broker gave it: the subject it is under and its data. */
    record Read(String subject, byte[] data) {
    }

    /** An instance below another in a chain of calls, with its latest job, or null when it has none. */
    record Below(Read instance, Read job) {
    }
}
