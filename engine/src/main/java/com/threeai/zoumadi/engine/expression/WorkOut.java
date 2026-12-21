// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;

import java.time.Instant;

/**
 * Works an expression out on the data it is given. It reads nothing else: no clock, no broker and no file, so the same
 * expression on the same data gives the same result each time. Values of two types are never turned into one another,
 * and what has no answer gives no value.
 */
public final class WorkOut {

    private static final Value TRUE = new Value("Boolean", BooleanNode.TRUE);
    private static final Value FALSE = new Value("Boolean", BooleanNode.FALSE);

    private WorkOut() {
    }

    /** The data an expression is worked out on. */
    @FunctionalInterface
    public interface Lookup {

        /** The item of that name, {@link Value#MISSING} when the data holds none. */
        Value item(String name);
    }

    public static Result of(Node node, Lookup data) {
        return switch (node) {
            case Node.Name name -> data.item(name.name());
            case Node.Constant constant -> constant.value();
            case Node.Comparison comparison -> compare(comparison, data);
            case Node.And and -> both(and.left(), and.right(), false, "&&", data);
            case Node.Or or -> both(or.left(), or.right(), true, "||", data);
            case Node.Not not -> {
                Result of = flag(of(not.node(), data), "!");
                yield of instanceof Value value ? truth(!value.value().booleanValue()) : of;
            }
            case Node.Empty empty -> {
                Result of = of(empty.node(), data);
                yield of instanceof Value value ? truth(hollow(value)) : of;
            }
        };
    }

    /** {@code &&} and {@code ||}: a left side that is {@code decides} is the answer, and the right is not worked out. */
    private static Result both(Node left, Node right, boolean decides, String operator, Lookup data) {
        Result first = flag(of(left, data), operator);
        if (first instanceof Value value && value.value().booleanValue() != decides) return flag(of(right, data), operator);
        return first;
    }

    /** What an operator on true and false takes: true or false, or no value. */
    private static Result flag(Result given, String operator) {
        if (!(given instanceof Value value) || value.kind() == Value.Kind.TRUE_OR_FALSE) return given;
        return new NoValue("applies `" + operator + "` to " + value.kind().words);
    }

    private static Result compare(Node.Comparison comparison, Lookup data) {
        Result first = of(comparison.left(), data);
        if (!(first instanceof Value left)) return first;
        Result second = of(comparison.right(), data);
        if (!(second instanceof Value right)) return second;
        Node.Operator operator = comparison.operator();
        boolean equality = operator == Node.Operator.EQUAL || operator == Node.Operator.NOT_EQUAL;
        Value.Kind one = left.kind();
        Value.Kind other = right.kind();
        if (equality) {
            boolean wanted = operator == Node.Operator.EQUAL;
            if (one.nothing() || other.nothing()) return truth((one.nothing() && other.nothing()) == wanted);
            if (one == Value.Kind.TRUE_OR_FALSE && other == one) return truth(left.value().equals(right.value()) == wanted);
        }
        Integer order = order(left, one, right, other);
        if (order == null) {
            return new NoValue((equality ? "compares " : "orders ") + one.words + " and " + other.words);
        }
        return truth(switch (operator) {
            case EQUAL -> order == 0;
            case NOT_EQUAL -> order != 0;
            case LESS -> order < 0;
            case GREATER -> order > 0;
            case AT_MOST -> order <= 0;
            case AT_LEAST -> order >= 0;
        });
    }

    /** How two values stand to each other when they are two texts, two numbers or two dates; null for any others. */
    private static Integer order(Value left, Value.Kind one, Value right, Value.Kind other) {
        if (one.number() && other.number()) return left.value().decimalValue().compareTo(right.value().decimalValue());
        if (one != other) return null;
        return switch (one) {
            case TEXT -> left.value().textValue().compareTo(right.value().textValue());
            case DATE -> instant(left).compareTo(instant(right));
            default -> null;
        };
    }

    private static Instant instant(Value date) {
        return Value.date(date.value().textValue());
    }

    private static boolean hollow(Value value) {
        JsonNode held = value.value();
        return switch (value.kind()) {
            case MISSING, NULL -> true;
            case TEXT, BYTES -> held.textValue().isEmpty();
            case JSON -> held.isContainerNode() && held.isEmpty();
            default -> false;
        };
    }

    private static Value truth(boolean is) {
        return is ? TRUE : FALSE;
    }
}
