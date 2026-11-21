// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

/**
 * A command the broker accepted: the part it went to and the position the broker's answer named, under which, with
 * its sender, its outcome is written.
 */
public record Sent(int part, long position) {
}
