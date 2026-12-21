// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

/** An expression as the product reads it: its operators over the names and the constants it is written with. */
public sealed interface Node {

    /** The data item of that name. */
    record Name(String name) implements Node {
    }

    record Constant(Value value) implements Node {
    }

    record Comparison(Operator operator, Node left, Node right) implements Node {
    }

    record And(Node left, Node right) implements Node {
    }

    record Or(Node left, Node right) implements Node {
    }

    record Not(Node node) implements Node {
    }

    /** Whether what it stands before holds nothing. */
    record Empty(Node node) implements Node {
    }

    enum Operator { EQUAL, NOT_EQUAL, LESS, GREATER, AT_MOST, AT_LEAST }
}
