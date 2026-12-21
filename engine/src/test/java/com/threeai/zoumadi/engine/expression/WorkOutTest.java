// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an expression gives on an instance's data: every comparison by the values it meets, and each operator. */
class WorkOutTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final List<String> ORDERINGS = List.of("<", ">", "<=", ">=");

    /** One item of each type with a value, and of each kind of nothing. */
    private final Map<String, Value> data = new HashMap<>(Map.ofEntries(
            item("text", "String", "\"b\""), item("whole", "Long", "2"), item("decimal", "Double", "2.5"),
            item("yes", "Boolean", "true"), item("no", "Boolean", "false"),
            item("date", "Date", "\"2026-12-15T12:00:00.000+0300\""), item("json", "Json", "{\"a\":1}"),
            item("bytes", "Bytes", "\"AQ==\""), item("nothing", "Null", "null"), item("noText", "String", "null"),
            item("noFlag", "Boolean", "null"), item("noJson", "Json", "null")));

    private static final List<String> VALUES = List.of("text", "whole", "decimal", "yes", "date", "json", "bytes");
    private static final List<String> NOTHINGS = List.of("missing", "nothing", "noText", "noFlag", "noJson", "null");

    @Test
    void twoTextsAreEqualOrNotAndOrderedByCodeUnits() {
        equal("text", "'b'");
        different("text", "'B'");
        ordered("'a'", "text");
        ordered("'B'", "'a'");
        ordered("'Z'", "'ä'");
        // A character outside the Basic Multilingual Plane begins with a lower code unit than U+FF5E.
        ordered("'😀'", "'～'");
        ordered("''", "'a'");
    }

    @Test
    void numbersWholeAndDecimalCompareAsTheExactDecimalsTheyWrite() {
        put("tenth", "Double", "0.1");
        put("two", "Double", "2.0");
        put("big", "Long", "9007199254740993");
        put("fine", "Double", "9007199254740993.5");
        equal("tenth", "0.1");
        equal("whole", "two");
        equal("whole", "2.00");
        ordered("whole", "decimal");
        ordered("-1", "0");
        ordered("-2.5", "-1");
        // A double would hold none of these apart.
        different("big", "9007199254740992");
        ordered("big", "fine");
        ordered("9007199254740992", "big");
    }

    @Test
    void trueAndFalseAreEqualOrNotAndHaveNoOrder() {
        equal("yes", "true");
        equal("no", "false");
        different("yes", "no");
        for (String order : ORDERINGS) noValue("yes " + order + " no", "orders", "true or false");
    }

    @Test
    void datesCompareAsInstants() {
        put("same", "Date", "\"2026-12-15T09:00:00.000+0000\"");
        put("later", "Date", "\"2026-12-15T11:59:00.001+0200\"");
        equal("date", "same");
        different("date", "later");
        ordered("date", "later");
    }

    @Test
    void jsonAndBytesHaveNoComparison() {
        for (String name : List.of("json", "bytes")) {
            for (String operator : List.of("==", "!=")) noValue(name + " " + operator + " " + name, "compares");
            for (String order : ORDERINGS) noValue(name + " " + order + " " + name, "orders");
        }
    }

    @Test
    void nothingEqualsNothingOnlyAndHasNoOrder() {
        for (String nothing : NOTHINGS) {
            for (String other : NOTHINGS) {
                equal(nothing, other);
                for (String order : ORDERINGS) noValue(nothing + " " + order + " " + other, "orders");
            }
            for (String value : VALUES) {
                different(nothing, value);
                different(value, nothing);
                for (String order : ORDERINGS) {
                    noValue(nothing + " " + order + " " + value, "orders");
                    noValue(value + " " + order + " " + nothing, "orders");
                }
            }
        }
    }

    @Test
    void twoValuesOfDifferentTypesGiveNoValue() {
        for (String left : VALUES) {
            for (String right : VALUES) {
                if (left.equals(right) || List.of("whole", "decimal").containsAll(List.of(left, right))) continue;
                for (String operator : List.of("==", "!=")) noValue(left + " " + operator + " " + right, "compares");
                for (String order : ORDERINGS) noValue(left + " " + order + " " + right, "orders");
            }
        }
        // Text is never read as a number, nor a number as text.
        put("written", "String", "\"1500\"");
        noValue("written > 1000", "orders", "a text", "a whole number");
        noValue("written == 1500", "compares", "a text", "a whole number");
    }

    @Test
    void andAndOrWorkOutTheRightSideOnlyWhenTheLeftDoesNotDecide() {
        is("yes && yes", true);
        is("yes && no", false);
        is("no && missing < 1", false);
        is("no && text", false);
        is("no || yes", true);
        is("no || no", false);
        is("yes || missing < 1", true);
        is("yes || text", true);
        is("missing != null && missing > 1", false);
        noValue("missing < 1 && no", "orders", "a missing item");
        noValue("yes && missing < 1", "orders", "a missing item");
        noValue("no || missing < 1", "orders", "a missing item");
        noValue("missing < 1 || yes", "orders", "a missing item");
        for (String name : List.of("text", "whole", "decimal", "date", "json", "bytes", "missing", "nothing", "noFlag")) {
            noValue(name + " && yes", "applies `&&`");
            noValue("yes && " + name, "applies `&&`");
            noValue(name + " || yes", "applies `||`");
            noValue("no || " + name, "applies `||`");
            noValue("!" + name, "applies `!`");
        }
        is("!yes", false);
        is("!no", true);
        is("not (whole == 2)", false);
        noValue("!(missing < 1)", "orders");
    }

    @Test
    void emptyIsTrueForNothingAndForAValueThatHoldsNothing() {
        put("emptyText", "String", "\"\"");
        put("emptyBytes", "Bytes", "\"\"");
        put("emptyArray", "Json", "[]");
        put("emptyObject", "Json", "{}");
        put("array", "Json", "[0]");
        put("jsonText", "Json", "\"\"");
        put("zero", "Long", "0");
        for (String nothing : NOTHINGS) is("empty " + nothing, true);
        for (String hollow : List.of("emptyText", "emptyBytes", "emptyArray", "emptyObject")) is("empty " + hollow, true);
        for (String value : VALUES) is("empty " + value, false);
        for (String value : List.of("no", "zero", "array", "jsonText")) is("empty " + value, false);
        noValue("empty (missing < 1)", "orders");
    }

    @Test
    void aNameGivesItsItemAndAConstantItsValue() {
        for (String name : VALUES) assertEquals(data.get(name), work(name));
        assertEquals(data.get("noText"), work("noText"));
        assertEquals(Value.MISSING, work("missing"));
        assertEquals(Value.text("a"), work("'a'"));
        assertEquals(Value.NULL, work("null"));
        // A value carried on is what it was, but a missing item, which is the null with no type.
        assertEquals(Value.NULL, Value.MISSING.carried());
        assertEquals(data.get("noText"), data.get("noText").carried());
        assertEquals(data.get("json"), data.get("json").carried());
    }

    @Test
    void aNoValueNamesTheKindsItMetAndNoValue() {
        put("secret", "String", "\"hunter2\"");
        Map<String, String> kinds = Map.ofEntries(Map.entry("text", "a text"), Map.entry("whole", "a whole number"),
                Map.entry("decimal", "a decimal number"), Map.entry("yes", "true or false"), Map.entry("date", "a date"),
                Map.entry("json", "a JSON value"), Map.entry("bytes", "bytes"), Map.entry("nothing", "null"),
                Map.entry("noText", "null"), Map.entry("missing", "a missing item"));
        kinds.forEach((name, kind) -> noValue("yes && " + name + " < json", "orders " + kind + " and a JSON value"));
        NoValue met = assertInstanceOf(NoValue.class, work("secret > 41"));
        assertEquals("orders a text and a whole number", met.what());
        assertFalse(met.what().contains("hunter2") || met.what().contains("41") || met.what().contains("secret"));
    }

    private void equal(String left, String right) {
        is(left + " == " + right, true);
        is(right + " == " + left, true);
        is(left + " != " + right, false);
    }

    private void different(String left, String right) {
        is(left + " == " + right, false);
        is(left + " != " + right, true);
    }

    /** The first is before the second, by every ordering. */
    private void ordered(String first, String second) {
        is(first + " < " + second, true);
        is(first + " <= " + second, true);
        is(first + " > " + second, false);
        is(first + " >= " + second, false);
        is(second + " > " + first, true);
        is(second + " < " + first, false);
        is(first + " <= " + first, true);
        is(first + " >= " + first, true);
        is(first + " < " + first, false);
        different(first, second);
    }

    private void is(String expression, boolean value) {
        Value given = assertInstanceOf(Value.class, work(expression), expression);
        assertEquals("Boolean", given.type(), expression);
        assertEquals(value, given.value().booleanValue(), expression);
    }

    private void noValue(String expression, String... names) {
        NoValue met = assertInstanceOf(NoValue.class, work(expression), expression);
        for (String name : names) assertTrue(met.what().contains(name), expression + ": " + met.what());
    }

    private Result work(String expression) {
        Expression.Read read = Expression.condition("${" + expression + "}");
        return WorkOut.of(assertInstanceOf(Expression.Accepted.class, read, expression).node(),
                name -> data.getOrDefault(name, Value.MISSING));
    }

    private void put(String name, String type, String json) {
        data.putAll(Map.ofEntries(item(name, type, json)));
    }

    private static Map.Entry<String, Value> item(String name, String type, String json) {
        try {
            JsonNode value = JSON.readTree(json);
            return Map.entry(name, new Value(type, value));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
