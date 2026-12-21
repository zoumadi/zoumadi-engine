// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The workflow versions an engine has read: each kept once read,
 * since a version never changes once written, and shared by the engine's part processors. They are
 * the steps every decision asks; a part processor reads a version before the decision that needs it, so that no
 * decision reads the broker. What is kept grows with the versions the engine's instances use, not with the instances.
 */
public final class Versions implements Steps {

    private final Map<String, Version> known = new ConcurrentHashMap<>();

    /** The version whose record is under {@code subject}: the one kept, or the record's, now kept; null when not in form. */
    Version of(String subject, byte[] data) {
        Version kept = known.get(subject);
        if (kept != null) return kept;
        Version read = Version.read(subject, data);
        if (read != null) known.put(subject, read);
        return read;
    }

    /** Whether the version {@code number} of {@code workflow} is kept. */
    boolean knows(String workflow, long number) {
        return known.containsKey(Version.subject(workflow, number));
    }

    @Override
    public Version version(String workflow, long number) {
        return known.get(Version.subject(workflow, number));
    }
}
