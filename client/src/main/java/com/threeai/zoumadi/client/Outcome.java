// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.threeai.zoumadi.client.internal.Records;

import java.util.List;

/**
 * A command's outcome ({@code api/asyncapi.yaml}): carried out, or refused with a code
 * and its reason. A code is kept as its text: a release may add codes, and a library of the release before reads them.
 *
 * @param position the command's position, which the broker's answer named
 * @param result   {@code CARRIED_OUT} or {@code REFUSED}
 * @param code     the refusal's code; null when carried out
 * @param reason   the refusal's reason; null when carried out
 * @param instance the instance a carried-out start made; null otherwise
 * @param versions for a load carried out, the version of each workflow it carried; empty otherwise
 * @param refusals for a load refused for its workflows, each workflow it refused, in the order of its files; empty
 *                 otherwise
 */
public record Outcome(long position, String result, String code, String reason, String instance,
                      List<Version> versions, List<Refusal> refusals) {

    public Outcome {
        versions = List.copyOf(versions);
        refusals = List.copyOf(refusals);
    }

    public boolean carriedOut() {
        return "CARRIED_OUT".equals(result);
    }

    /** A workflow's version a load made or found. */
    public record Version(String workflow, int version) {
    }

    /**
     * A workflow a load refused, with the first check it failed.
     *
     * @param workflow the workflow; null when its file names none by the name rule, and the reason then names the file
     *                 by its place in the load
     */
    public record Refusal(String workflow, String code, String reason) {
    }

    /** Reads the outcome record of the command at {@code position}. */
    static Outcome read(long position, byte[] record) {
        return Records.outcome(position, record);
    }
}
