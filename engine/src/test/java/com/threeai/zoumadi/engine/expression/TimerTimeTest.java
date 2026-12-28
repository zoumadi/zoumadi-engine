// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.threeai.zoumadi.engine.expression.TimerTime.Place;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A timer event's time: which texts are read in each place, and the moment each leads to from a given one. */
class TimerTimeTest {

    private static final String FROM = "2027-03-28T10:00:00Z";

    private final Map<String, Value> data = new HashMap<>();

    @Test
    void aConstantDurationInItsFormIsRead() {
        for (String text : List.of("PT10M", "P1DT12H", "P1Y2M1W3D", "PT0S", "-PT5M", " PT10M ", "\n\tPT10M\n",
                "PT999999999S", "PT0.5S", "PT1.123456789S", "P1W", "P1M", "PT1M", "P999999999Y999999999M", "P9000Y")) {
            assertFalse(read(Place.DURATION, text).expression(), text);
        }
    }

    @Test
    void aConstantDurationInAnotherFormIsRefusedAsOutOfItsForm() {
        // The minus before the five is put to its text here: a check of the published files takes the whole for an id.
        for (String text : List.of("P", "PT", "P1DT", "PT" + "-5M", "+PT5M", "P1.5D", "PT1000000000S", "10m",
                "R3/PT10M", "", " ", "-P", "--PT5M", "PT1.S", "PT.5S", "PT1,5S", "PT1.1234567890S", "PT1.5M", "P1H",
                "PT1D", "P1D2M", "P1W1Y", "PT1S1M", "pt10m", "P 1D", "PT10M PT10M", "P١D",
                "2027-03-01T12:00:00Z")) {
            outOfForm(Place.DURATION, text);
        }
    }

    @Test
    void aConstantDateInItsFormIsReadAndIsTheMomentItNames() {
        date("2027-03-01T12:00:00Z", "2027-03-01T12:00:00Z");
        date("2027-03-01T12:00+02", "2027-03-01T10:00:00Z");
        date("2027-03-01T12:00:00+02:00", "2027-03-01T10:00:00Z");
        date("2027-03-01T12:00Z", "2027-03-01T12:00:00Z");
        date("2027-03-01T12:00:00.123456789+0200", "2027-03-01T10:00:00.123456789Z");
        date("2027-03-01T23:59:59+18:00", "2027-03-01T05:59:59Z");
        date("2027-03-01T00:00:00-18:00", "2027-03-01T18:00:00Z");
        date("2027-03-01T12:00:00-05:30", "2027-03-01T17:30:00Z");
        date(" 2027-03-01T12:00:00Z\n", "2027-03-01T12:00:00Z");
        date("2028-02-29T12:00:00.5Z", "2028-02-29T12:00:00.500Z");
        // One that has passed is read as any other.
        date("1999-01-01T00:00:00Z", "1999-01-01T00:00:00Z");
        date("0000-01-01T00:00:00+01:00", "-0001-12-31T23:00:00Z");
        date("9999-12-31T23:59:59Z", "9999-12-31T23:59:59Z");
        date("9999-12-31T23:59:59.999999999Z", "9999-12-31T23:59:59.999999999Z");
    }

    @Test
    void aConstantDateInAnotherFormIsRefusedAsOutOfItsForm() {
        for (String text : List.of("2027-03-01T12:00:00", "2027-03-01", "2027-02-30T12:00:00Z", "2027-02-29T12:00:00Z",
                "2027-13-01T12:00:00Z", "2027-00-01T12:00:00Z", "2027-03-01T24:00:00Z", "2027-03-01T12:60Z",
                "2027-03-01T12:00:60Z", "2027-03-01T12:00:00+18:01", "2027-03-01T12:00:00+19", "2027-03-01T12:00:00-1801",
                "2027-03-01T12:00:00+01:60", "2027-03-01T12Z", "2027-03-01T12:00:00Z[Europe/Berlin]",
                "2027-03-01T12:00:00[Europe/Berlin]", "2027-03-01T12:00:00+02:00[Europe/Berlin]",
                "2027-03-01T12:00:00+2", "2027-03-01T12:00:00+020", "2027-03-01T12:00:00+02:00:00",
                "2027-03-01T12:00:00.Z", "2027-03-01T12:00:00.1234567890Z", "2027-03-01T12:00:00,5Z",
                "2027-03-01 12:00:00Z", "2027-03-01t12:00:00z", "+10000-01-01T00:00:00Z", "10000-01-01T00:00:00Z",
                "-0001-01-01T00:00:00Z", "27-03-01T12:00:00Z", "20270301T120000Z", "", " ", "tomorrow", "PT10M")) {
            outOfForm(Place.DATE, text);
        }
    }

    @Test
    void oneWholeExpressionIsReadInEitherPlaceAndAnyOtherTextThatHoldsOneIsRefusedAsAnExpression() {
        for (Place place : Place.values()) {
            for (String text : List.of("${dueDate}", "${ dueDate }", " ${dueDate}\n", "${'PT1H'}")) {
                assertTrue(read(place, text).expression(), text);
            }
            for (String text : List.of("P${days}D", "${now()}", "#{dueDate}", "P#{days}D", "${a}${b}", "${a + b}",
                    "${a.b}", "${", "\\${dueDate}", "PT1H ${a}")) {
                assertInstanceOf(TimerTime.Unsupported.class, TimerTime.read(place, text), text);
            }
        }
        // Why it is refused quotes nothing of it.
        TimerTime.Unsupported mixed = (TimerTime.Unsupported) TimerTime.read(Place.DURATION, "P${secretDays}D");
        assertFalse((mixed.why().holds() + mixed.why().change()).contains("secret"));
    }

    @Test
    void aDurationRunsOnTheCalendarInUtcFromTheMomentGiven() {
        leads("P1D", FROM, "2027-03-29T10:00:00Z");
        leads("P1M", "2027-01-31T08:15:00Z", "2027-02-28T08:15:00Z");
        leads("P1Y", "2028-02-29T08:15:00Z", "2029-02-28T08:15:00Z");
        // Years and months are added together, then the days.
        leads("P1Y1M", "2028-02-29T08:15:00Z", "2029-03-29T08:15:00Z");
        leads("P1M1D", "2027-01-30T08:15:00Z", "2027-03-01T08:15:00Z");
        leads("P1Y2M1W3D", "2027-01-31T00:00:00Z", "2028-04-10T00:00:00Z");
        // Then the hours, minutes and seconds.
        leads("P1MT24H", "2027-01-31T00:00:00Z", "2027-03-01T00:00:00Z");
        leads("PT1H1M1.5S", FROM, "2027-03-28T11:01:01.500Z");
        leads("PT0.000000001S", FROM, "2027-03-28T10:00:00.000000001Z");
        leads("PT999999999S", "2027-01-01T00:00:00Z",
                Instant.parse("2027-01-01T00:00:00Z").plusSeconds(999_999_999).toString());
        leads("PT10M", "2027-03-28T10:00:00.123456789Z", "2027-03-28T10:10:00.123456789Z");
    }

    @Test
    void aDurationOfZeroOrBelowLeadsToItsMomentOrBeforeIt() {
        leads("PT0S", FROM, FROM);
        leads("-P0D", FROM, FROM);
        leads("-PT1H", FROM, "2027-03-28T09:00:00Z");
        leads("-P1M", "2027-03-31T10:00:00Z", "2027-02-28T10:00:00Z");
        leads("-P1M1DT1H", "2027-03-31T10:00:00Z", "2027-02-27T09:00:00Z");
    }

    @Test
    void anExpressionsTextInTheFormOfItsPlaceIsUsable() {
        data.put("wait", Value.text(" PT2H "));
        data.put("back", Value.text("-PT1H"));
        data.put("due", Value.text("2027-03-01T12:00+02"));
        leads("${wait}", FROM, "2027-03-28T12:00:00Z");
        leads("${back}", FROM, "2027-03-28T09:00:00Z");
        leads("${'P1D'}", FROM, "2027-03-29T10:00:00Z");
        date("${due}", "2027-03-01T10:00:00Z");
    }

    @Test
    void aDateItemIsUsableAsADateOnly() {
        data.put("due", item("Date", "2027-03-01T12:00:00.250+0200"));
        data.put("passed", item("Date", "2001-03-01T12:00:00.000+0000"));
        date("${due}", "2027-03-01T10:00:00.250Z");
        date("${passed}", "2001-03-01T12:00:00Z");
        noValue(Place.DURATION, "${due}", "gave a date");
    }

    @Test
    void anyOtherValueIsNotUsableAndNamesItsKindAlone() {
        data.put("secret", Value.text("secret-text"));
        data.put("whole", new Value("Long", LongNode.valueOf(5)));
        data.put("decimal", new Value("Double", DecimalNode.valueOf(new BigDecimal("5.5"))));
        data.put("flag", new Value("Boolean", BooleanNode.TRUE));
        data.put("json", new Value("Json", LongNode.valueOf(1)));
        data.put("bytes", item("Bytes", "AQ=="));
        data.put("noDate", new Value("Date", NullNode.getInstance()));
        for (Place place : Place.values()) {
            noValue(place, "${missing}", "gave a missing item");
            noValue(place, "${null}", "gave null");
            noValue(place, "${noDate}", "gave null");
            noValue(place, "${5}", "gave a whole number");
            noValue(place, "${whole}", "gave a whole number");
            noValue(place, "${decimal}", "gave a decimal number");
            noValue(place, "${flag}", "gave true or false");
            noValue(place, "${json}", "gave a JSON value");
            noValue(place, "${bytes}", "gave bytes");
            noValue(place, "${secret}", "gave a text in another form");
            noValue(place, "${'${'}", "gave a text in another form");
            noValue(place, "${secret < 5}", "orders a text and a whole number");
        }
        noValue(Place.DATE, "${'2027-03-01T12:00:00'}", "gave a text in another form");
        noValue(Place.DATE, "${'PT2H'}", "gave a text in another form");
        noValue(Place.DURATION, "${'2027-03-01T12:00:00Z'}", "gave a text in another form");
    }

    @Test
    void aMomentAfterTheYear9999IsNotUsableFromAnyPartThatLeadsPastIt() {
        String past = "leads past the year 9999";
        data.put("late", item("Date", "9999-12-31T23:59:59.999-0100"));
        for (String text : List.of("P9000Y", "P999999999Y", "P999999999Y999999999M", "P999999999M", "P999999999W",
                "P999999999W999999999D", "P999999999D", "P7972Y9M3DT14H")) {
            noValue(Place.DURATION, text, past);
        }
        leads("P7972Y9M3DT13H59M59.999999999S", FROM, "9999-12-31T23:59:59.999999999Z");
        noValue(Place.DURATION, "${'P9000Y'}", past);
        noValue(Place.DATE, "9999-12-31T23:59:59-01:00", past);
        noValue(Place.DATE, "${late}", past);
    }

    @Test
    void aMomentBeforeTheEarliestTheCalendarCountsIsGivenAsThatOne() {
        String earliest = "-999999999-01-01T00:00:00Z";
        for (String text : List.of("-P999999999Y999999999M", "-P999999999Y999999999M999999999DT999999999H",
                "-P999999999Y24327M", "-P999999999Y27M999999999W")) {
            leads(text, FROM, earliest);
        }
        // A month less stays within the calendar.
        leads("-P999999999Y24326M", FROM, "-999999999-01-28T10:00:00Z");
    }

    private static TimerTime read(Place place, String text) {
        TimerTime read = assertInstanceOf(TimerTime.Accepted.class, TimerTime.read(place, text), text).time();
        assertEquals(place, read.place(), text);
        assertEquals(text.strip(), read.text(), text);
        return read;
    }

    private static void outOfForm(Place place, String text) {
        assertInstanceOf(TimerTime.OutOfForm.class, TimerTime.read(place, text), text);
    }

    private void leads(String text, String from, String to) {
        assertEquals(new TimerTime.At(Instant.parse(to)), work(Place.DURATION, text, Instant.parse(from)), text);
    }

    /** A date is worked out with no moment to run from. */
    private void date(String text, String to) {
        assertEquals(new TimerTime.At(Instant.parse(to)), work(Place.DATE, text, null), text);
    }

    private void noValue(Place place, String text, String what) {
        assertEquals(new NoValue(what), work(place, text, place == Place.DURATION ? Instant.parse(FROM) : null), text);
    }

    private TimerTime.Moment work(Place place, String text, Instant from) {
        return read(place, text).from(from, name -> data.getOrDefault(name, Value.MISSING));
    }

    private static Value item(String type, String text) {
        return new Value(type, TextNode.valueOf(text));
    }
}
