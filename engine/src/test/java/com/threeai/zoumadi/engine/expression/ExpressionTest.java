// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.threeai.zoumadi.engine.expression.Node.And;
import com.threeai.zoumadi.engine.expression.Node.Comparison;
import com.threeai.zoumadi.engine.expression.Node.Constant;
import com.threeai.zoumadi.engine.expression.Node.Empty;
import com.threeai.zoumadi.engine.expression.Node.Name;
import com.threeai.zoumadi.engine.expression.Node.Not;
import com.threeai.zoumadi.engine.expression.Node.Operator;
import com.threeai.zoumadi.engine.expression.Node.Or;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the expressions module reads of a condition's and a parameter's text, and what it refuses. */
class ExpressionTest {

    private static final Name X = new Name("x");
    private static final Name Y = new Name("y");

    @Test
    void aNameAndEachConstantAreRead() {
        assertEquals(X, condition("${x}"));
        assertEquals(X, condition("${ x }"));
        assertEquals(text("a"), condition("${'a'}"));
        assertEquals(text("a"), condition("${\"a\"}"));
        assertEquals(whole(1), condition("${1}"));
        assertEquals(whole(Long.MAX_VALUE), condition("${9223372036854775807}"));
        assertEquals(decimal("1.5"), condition("${1.5}"));
        assertEquals(decimal("0.1"), condition("${0.1}"));
        assertEquals(new Constant(new Value("Boolean", BooleanNode.TRUE)), condition("${true}"));
        assertEquals(new Constant(new Value("Boolean", BooleanNode.FALSE)), condition("${false}"));
        assertEquals(new Constant(Value.NULL), condition("${null}"));
    }

    @Test
    void eachOperatorAndItsWordAreReadAsOne() {
        Map<String, Operator> comparisons = Map.ofEntries(Map.entry("==", Operator.EQUAL), Map.entry("eq", Operator.EQUAL),
                Map.entry("!=", Operator.NOT_EQUAL), Map.entry("ne", Operator.NOT_EQUAL),
                Map.entry("<", Operator.LESS), Map.entry("lt", Operator.LESS),
                Map.entry(">", Operator.GREATER), Map.entry("gt", Operator.GREATER),
                Map.entry("<=", Operator.AT_MOST), Map.entry("le", Operator.AT_MOST),
                Map.entry(">=", Operator.AT_LEAST), Map.entry("ge", Operator.AT_LEAST));
        comparisons.forEach((written, operator) ->
                assertEquals(new Comparison(operator, X, whole(1)), condition("${x " + written + " 1}"), written));
        for (String and : new String[]{"&&", "and"}) assertEquals(new And(X, Y), condition("${x " + and + " y}"));
        for (String or : new String[]{"||", "or"}) assertEquals(new Or(X, Y), condition("${x " + or + " y}"));
        for (String not : new String[]{"!", "not "}) assertEquals(new Not(X), condition("${" + not + "x}"));
        assertEquals(new Empty(X), condition("${empty x}"));
        // Each binds as the language's own reader binds it, and parentheses bind first.
        assertEquals(new Or(X, new And(Y, X)), condition("${x || y && x}"));
        assertEquals(new And(new Or(X, Y), X), condition("${(x || y) && x}"));
    }

    @Test
    void aStringsEscapesAreReadAsTheLanguagesOwnReaderReadsThem() {
        assertEquals(text("a'b"), condition("${'a\\'b'}"));
        assertEquals(text("a\\b"), condition("${'a\\\\b'}"));
        assertEquals(text("${x}"), condition("${'${x}'}"));
        assertEquals(text("}"), condition("${'}'}"));
        refusedCondition("${'a\\nb'}", "cannot be read");
    }

    @Test
    void aMinusDirectlyBeforeANumberIsANegativeConstantAndEveryOtherIsArithmetic() {
        assertEquals(whole(-1), condition("${-1}"));
        assertEquals(whole(-1), condition("${- 1}"));
        assertEquals(decimal("-1.5"), condition("${-1.5}"));
        for (String other : new String[]{"${--1}", "${-(1)}", "${-x}", "${x -1}"}) refusedCondition(other, "arithmetic");
    }

    @Test
    void aFormOutsideTheLanguageIsRefusedNamingWhatItIs() {
        refusedCondition("${a.b}", "a property");
        refusedCondition("${a['b']}", "a property");
        refusedCondition("${a[b]}", "a property");
        refusedCondition("${f(x)}", "a function call");
        refusedCondition("${n:f(x)}", "a function call");
        refusedCondition("${a.b(c)}", "a method call");
        refusedCondition("${a.b()}", "a method call");
        for (String arithmetic : new String[]{"x + 1", "x - 1", "x * 2", "x / 2", "x % 2", "x div 2", "x mod 2"}) {
            refusedCondition("${" + arithmetic + "}", "arithmetic");
        }
        refusedCondition("${x ? 1 : 2}", "a choice");
        refusedCondition("${x == 1 && y.z}", "a property");
        refusedCondition("${!(x > y + 1)}", "arithmetic");
        refusedCondition("#{x}", "#{...}");
        refusedCondition("${x}${y}", "text beside");
        refusedCondition("a${x}", "text beside");
        refusedCondition(" ${x}", "text beside");
        refusedCondition("${x}}", "text beside");
        for (String broken : new String[]{"${}", "${", "${x", "${x = 1}", "${x y}", "${'a}", "${eq}", "${x instanceof y}"}) {
            refusedCondition(broken, "cannot be read");
        }
    }

    @Test
    void aNumberAValueCannotHoldIsRefused() {
        refusedCondition("${x > 1e400}", "a number");
        refusedCondition("${-1e400}", "a number");
        refusedCondition("${99999999999999999999}", "a number");
        assertEquals(decimal("1.0E+300"), condition("${1e300}"));
    }

    @Test
    void aConditionIsOneWholeExpression() {
        refusedCondition("", "no ${...}");
        refusedCondition("true", "no ${...}");
        refusedCondition("\\${x}", "no ${...}");
    }

    @Test
    void aParameterIsAConstantTextAnEmptyBodyOrOneWholeExpression() {
        assertEquals(text("a text"), parameter("a text"));
        assertEquals(text(" "), parameter(" "));
        assertEquals(text("${x}"), parameter("\\${x}"));
        assertEquals(text("#{x}"), parameter("\\#{x}"));
        assertEquals(text("$5 {x}"), parameter("$5 {x}"));
        assertEquals(new Constant(Value.NULL), parameter(""));
        assertEquals(X, parameter("${x}"));
        assertEquals(new Empty(X), parameter("${empty x}"));
        refusedParameter("Order ${x}", "text beside");
        refusedParameter("#{x}", "#{...}");
        refusedParameter("${a.b}", "a property");
        refusedParameter("${x", "cannot be read");
    }

    @Test
    void anExpressionIsAtMost64LevelsDeep() {
        // Each parenthesis and each operator inside another counts one; a name and a constant none.
        // Parentheses leave no node of their own.
        assertEquals(X, condition("${" + "(".repeat(64) + "x" + ")".repeat(64) + "}"));
        refusedCondition("${" + "(".repeat(65) + "x" + ")".repeat(65) + "}", "64 levels");
        assertInstanceOf(Not.class, condition("${" + "!".repeat(64) + "x}"));
        refusedCondition("${" + "!".repeat(65) + "x}", "64 levels");
        condition("${x" + " && x".repeat(64) + "}");
        refusedCondition("${x" + " && x".repeat(65) + "}", "64 levels");
        condition("${" + "!".repeat(64) + "-1}");
        refusedCondition("${" + "!(".repeat(33) + "x" + ")".repeat(33) + "}", "64 levels");
        condition("${" + "!(".repeat(32) + "x" + ")".repeat(32) + "}");
    }

    @Test
    void aTextThatWouldRunAReaderOutOfStackIsRefused() {
        refusedCondition("${x" + " && x".repeat(10_000) + "}", "64 levels");
        refusedCondition("${" + "(".repeat(100_000) + "x" + ")".repeat(100_000) + "}", "64 levels");
        refusedCondition("${" + "!".repeat(100_000) + "x}", "64 levels");
    }

    @Test
    void aRefusalNeverQuotesTheText() {
        for (String secret : new String[]{"${secret.part}", "${secret(1)}", "${secret + 1}", "${secret secret}", "secret",
                "secret${x}", "${'secret}", "${secret.part(1)}", "#{secret}", "${secret ? 1 : 2}"}) {
            Expression.Refused refused = assertInstanceOf(Expression.Refused.class, Expression.condition(secret), secret);
            assertFalse((refused.holds() + refused.change()).contains("secret"), refused.toString());
            assertFalse(refused.change().isBlank());
        }
    }

    private static Node condition(String text) {
        return assertInstanceOf(Expression.Accepted.class, Expression.condition(text), text).node();
    }

    private static Node parameter(String body) {
        return assertInstanceOf(Expression.Accepted.class, Parameter.read(body), body).node();
    }

    private static void refusedCondition(String text, String holds) {
        refused(Expression.condition(text), holds);
    }

    private static void refusedParameter(String body, String holds) {
        refused(Parameter.read(body), holds);
    }

    private static void refused(Expression.Read read, String holds) {
        Expression.Refused refused = assertInstanceOf(Expression.Refused.class, read, holds);
        assertTrue(refused.holds().contains(holds), refused.holds());
    }

    private static Constant text(String value) {
        return new Constant(Value.text(value));
    }

    private static Constant whole(long value) {
        return new Constant(new Value("Long", LongNode.valueOf(value)));
    }

    private static Constant decimal(String value) {
        return new Constant(new Value("Double", DecimalNode.valueOf(new BigDecimal(value))));
    }
}
