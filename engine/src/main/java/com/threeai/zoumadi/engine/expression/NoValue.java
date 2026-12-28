// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

/**
 * An expression gives no value, or a time no moment.
 *
 * @param what the operator that gave none and the kinds of values it met, never a value: "orders a text and a whole
 *             number"
 */
public record NoValue(String what) implements Result, TimerTime.Moment {
}
