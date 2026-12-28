// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.LongNode;
import org.cibseven.bpm.impl.juel.AstBinary;
import org.cibseven.bpm.impl.juel.AstBoolean;
import org.cibseven.bpm.impl.juel.AstChoice;
import org.cibseven.bpm.impl.juel.AstEval;
import org.cibseven.bpm.impl.juel.AstFunction;
import org.cibseven.bpm.impl.juel.AstIdentifier;
import org.cibseven.bpm.impl.juel.AstLiteral;
import org.cibseven.bpm.impl.juel.AstNested;
import org.cibseven.bpm.impl.juel.AstNull;
import org.cibseven.bpm.impl.juel.AstNumber;
import org.cibseven.bpm.impl.juel.AstProperty;
import org.cibseven.bpm.impl.juel.AstString;
import org.cibseven.bpm.impl.juel.AstText;
import org.cibseven.bpm.impl.juel.AstUnary;
import org.cibseven.bpm.impl.juel.Builder;
import org.cibseven.bpm.impl.juel.TreeBuilderException;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Reads the text of one expression. Camunda 7's parser reads it into a tree, and only that tree is used: this class
 * walks it and gives each form the product's language holds its own {@link Node}, and refuses every other. Nothing of
 * the parser's library works an expression out.
 */
public final class Expression {

    /** The levels an expression may have: each parenthesis and each operator inside another counts one. */
    private static final int LEVELS = 64;

    private static final String WRITE = "write it with data names, constants, comparisons, &&, ||, !, parentheses and empty";
    private static final Refused TOO_DEEP = new Refused("more than " + LEVELS + " levels of parentheses and operators",
            "write it with fewer, or choose the path at more than one gateway");
    private static final Refused NUMBER = new Refused("a number a data value does not hold",
            "write a whole number within 64 bits, or a decimal number a double holds");
    private static final Refused ARITHMETIC = new Refused("arithmetic",
            "let a worker work the number out and give it as a data item of its own");

    private static final Map<AstBinary.Operator, Node.Operator> COMPARISONS = Map.of(
            AstBinary.EQ, Node.Operator.EQUAL, AstBinary.NE, Node.Operator.NOT_EQUAL,
            AstBinary.LT, Node.Operator.LESS, AstBinary.GT, Node.Operator.GREATER,
            AstBinary.LE, Node.Operator.AT_MOST, AstBinary.GE, Node.Operator.AT_LEAST);

    private Expression() {
    }

    /** What a text gives: the expression, or why it is refused. */
    public sealed interface Read permits Accepted, Refused {
    }

    public record Accepted(Node node) implements Read {
    }

    /**
     * Why a text is refused, never quoting it.
     *
     * @param holds  what it holds that the language does not
     * @param change what to write instead
     */
    public record Refused(String holds, String change) implements Read {
    }

    /** Reads a condition, or a time that is no constant: one whole <code>${...}</code>. */
    public static Read condition(String text) {
        return read(text, false);
    }

    /** Reads a text, which may be a constant one when {@code constant}. A parser of its own reads each. */
    static Read read(String text, boolean constant) {
        org.cibseven.bpm.impl.juel.Node root;
        try {
            root = new Builder().build(text).getRoot();
        } catch (TreeBuilderException e) {
            return unread(e);
        } catch (StackOverflowError e) {
            // The parser reads nesting by calling itself: what runs it out of stack is far past the levels read.
            return TOO_DEEP;
        }
        if (root instanceof AstText) {
            if (constant) return new Accepted(new Node.Constant(Value.text((String) ((AstText) root).eval(null, null))));
            return new Refused("no ${...}", "write it as one whole ${...}");
        }
        if (!(root instanceof AstEval eval)) {
            return new Refused("text beside ${...}", "write one whole ${...}, with nothing before or after it");
        }
        if (eval.isDeferred()) return new Refused("the form #{...}", "write it as ${...}");
        try {
            return new Accepted(walk(eval.getChild(0), 0));
        } catch (Outside e) {
            return e.refused;
        }
    }

    /** Why the parser did not read a text, by what it met, which its own message quotes. */
    private static Refused unread(TreeBuilderException e) {
        if ("'('".equals(e.getEncountered())) {
            return new Refused("a method call", "let a worker give what it returns as a data item of its own");
        }
        if ("<INTEGER>".equals(e.getExpected()) || "<FLOAT>".equals(e.getExpected())) return NUMBER;
        return new Refused("a form that cannot be read", WRITE);
    }

    /** The product's node for a node of the parser's that {@code levels} parentheses and operators enclose. */
    private static Node walk(org.cibseven.bpm.impl.juel.Node node, int levels) throws Outside {
        if (node instanceof AstIdentifier name) return new Node.Name(name.getName());
        if (node instanceof AstLiteral literal) return new Node.Constant(constant(literal, false));
        if (node instanceof AstUnary minus && minus.getOperator() == AstUnary.NEG) {
            if (minus.getChild(0) instanceof AstNumber number) return new Node.Constant(constant(number, true));
            throw new Outside(ARITHMETIC);
        }
        if (node instanceof AstProperty) {
            throw new Outside(new Refused("a property of an item",
                    "let a worker, or who starts the instance, give it as a data item of its own"));
        }
        if (node instanceof AstFunction) {
            throw new Outside(new Refused("a function call", "let a worker give what it returns as a data item of its own"));
        }
        if (node instanceof AstChoice) {
            throw new Outside(new Refused("a choice with ? and :", "choose the path at an exclusive gateway"));
        }
        if (levels == LEVELS) throw new Outside(TOO_DEEP);
        int inside = levels + 1;
        if (node instanceof AstNested nested) return walk(nested.getChild(0), inside);
        if (node instanceof AstUnary unary) {
            Node of = walk(unary.getChild(0), inside);
            return unary.getOperator() == AstUnary.NOT ? new Node.Not(of) : new Node.Empty(of);
        }
        if (node instanceof AstBinary binary) {
            AstBinary.Operator operator = binary.getOperator();
            boolean and = operator == AstBinary.AND;
            Node.Operator comparison = COMPARISONS.get(operator);
            if (!and && operator != AstBinary.OR && comparison == null) throw new Outside(ARITHMETIC);
            Node left = walk(binary.getChild(0), inside);
            Node right = walk(binary.getChild(1), inside);
            if (comparison != null) return new Node.Comparison(comparison, left, right);
            return and ? new Node.And(left, right) : new Node.Or(left, right);
        }
        throw new Outside(new Refused("a form outside the language", WRITE));
    }

    /** A constant's value, which its node holds: the node is asked for it, and nothing is worked out. */
    private static Value constant(AstLiteral literal, boolean negative) throws Outside {
        if (literal instanceof AstNull) return Value.NULL;
        Object held = literal.eval(null, null);
        if (literal instanceof AstString) return Value.text((String) held);
        if (literal instanceof AstBoolean) return new Value("Boolean", BooleanNode.valueOf((Boolean) held));
        if (held instanceof Long whole) return new Value("Long", LongNode.valueOf(negative ? -whole : whole));
        double decimal = ((Number) held).doubleValue();
        if (Double.isInfinite(decimal)) throw new Outside(NUMBER);
        return new Value("Double", DecimalNode.valueOf(BigDecimal.valueOf(negative ? -decimal : decimal)));
    }

    /** What the walk met that the language does not hold. */
    private static final class Outside extends Exception {

        private static final long serialVersionUID = 1L;

        private final transient Refused refused;

        Outside(Refused refused) {
            super(refused.holds(), null, false, false);
            this.refused = refused;
        }
    }
}
