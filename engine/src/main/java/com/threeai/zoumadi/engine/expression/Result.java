// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

/** What working out an expression gives: a value, or none. */
public sealed interface Result permits Value, NoValue {
}
