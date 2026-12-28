// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.threeai.zoumadi.engine.workflow.WorkflowReader;

import java.util.List;

/**
 * What a decision reads before it is made, in this order, each read
 * made only when the one before it found its record: the instance, then either the job named or the instance's
 * latest job, then the version the instance is bound to when the engine has not read it yet. A start and a load read
 * the latest version of their workflows instead, on part one. A decision that finds it needs more — a call's version,
 * the instance that called one, the instances below a cancelled one — asks for it with {@link #more}, and is made
 * again once it is read.
 *
 * @param instance  the instance's identity, or null when the decision reads no instance
 * @param job       the job's identity, or null
 * @param latestJob whether the instance's latest job is read
 * @param version   whether the decision asks the steps of the version the instance is bound to
 * @param latest    the workflows whose latest version is read
 * @param files     a load's files as the workflow reader read them, once, in the order of the load; empty otherwise
 * @param instances further instances of the part, read by identity
 * @param versions  the subjects of further workflow versions, each read once and kept
 * @param below     the first instance of a chain of calls, read with those below it, each with its latest job; or null
 * @param above     an instance above the one an error arose in, read with the version it is bound to; or null
 * @param moment    whether the decision asks the moment it is made at, from which a duration runs
 */
record Needs(String instance, String job, boolean latestJob, boolean version, List<String> latest,
             List<WorkflowReader.Read> files, List<String> instances, List<String> versions, String below,
             String above, boolean moment) {

    static final Needs NOTHING = new Needs(null, null, false);

    Needs {
        latest = List.copyOf(latest);
        files = List.copyOf(files);
        instances = List.copyOf(instances);
        versions = List.copyOf(versions);
    }

    Needs(String instance, String job, boolean latestJob) {
        this(instance, job, latestJob, false);
    }

    Needs(String instance, String job, boolean latestJob, boolean version) {
        this(instance, job, latestJob, version, List.of(), List.of(), List.of(), List.of(), null, null, false);
    }

    /** A start's or a load's reads: the latest version of each workflow, and a load's files as they were read. */
    static Needs latest(List<String> workflows, List<WorkflowReader.Read> files) {
        return new Needs(null, null, false, false, workflows, files, List.of(), List.of(), null, null, false);
    }

    /** What a decision asks for beside what it was given: latest versions, instances, versions, and a chain. */
    static Needs more(List<String> latest, List<String> instances, List<String> versions, String below) {
        return new Needs(null, null, false, false, latest, List.of(), instances, versions, below, null, false);
    }

    /** What an error's search asks for, one call step at a time: the calling instance, with the version it is bound to. */
    static Needs above(String instance) {
        return new Needs(null, null, false, false, List.of(), List.of(), List.of(), List.of(), null, instance,
                false);
    }

    /** What a decision that works a duration out asks for: the moment it is made at. */
    static Needs theMoment() {
        return new Needs(null, null, false, false, List.of(), List.of(), List.of(), List.of(), null, null, true);
    }
}
