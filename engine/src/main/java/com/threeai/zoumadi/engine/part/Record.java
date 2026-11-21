// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

/** One record of a decision, as it is written to the part's records. */
public record Record(String subject, byte[] data) {
}
