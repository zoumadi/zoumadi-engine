// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

/** A parameter's body: a constant text, an empty body, which is the null with no type, or one whole expression. */
public final class Parameter {

    private Parameter() {
    }

    public static Expression.Read read(String body) {
        return body.isEmpty() ? new Expression.Accepted(new Node.Constant(Value.NULL)) : Expression.read(body, true);
    }
}
