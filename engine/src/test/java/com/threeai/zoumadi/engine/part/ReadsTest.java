// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static com.threeai.zoumadi.engine.part.Forms.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A decision reads what it names, and what it asks for beside: further instances, further versions, and the instances
 * below one down its chain of calls.
 */
class ReadsTest {

    private static final Head HEAD = new Head("n1", 3L, 6);
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);

    @Test
    void aDecisionReadsTheInstancesAndVersionsItAsksFor() throws Exception {
        Store store = new Store(1, HEAD);
        store.load("billing", 2, Step.task("Pay", "pay", 3, Duration.ofSeconds(10)), Step.end("End"));
        store.load("billing", 3, Step.end("End"));
        ObjectNode a = instance("1-5-1", "orders", "ACTIVE", null);
        store.put("rec.1.inst.1-5-1.orders", bytes(a));
        Found found = Reads.found(1, Needs.more(List.of("billing", "unknown"), List.of("1-5-1", "1-9-1"),
                List.of(Version.subject("billing", 2), Version.subject("billing", 7)), null), store.versions, store, Store.NO_CLOCK);
        assertEquals(3, found.latest().get("billing").number);
        assertFalse(found.latest().containsKey("unknown"), "no version of it is loaded");
        assertEquals(Set.of("billing", "unknown"), found.latestRead());
        assertArrayEquals(bytes(a), found.instances().get("1-5-1").data());
        assertTrue(found.instances().containsKey("1-9-1") && found.instances().get("1-9-1") == null, "asked, not found");
        assertEquals(Set.of(Version.subject("billing", 2), Version.subject("billing", 7)), found.versions());
        assertNotNull(store.versions.version("billing", 2), "a version read is kept");
        assertNull(store.versions.version("billing", 7), "asked, not loaded");
    }

    @Test
    void aCallingInstanceAboveAnErrorIsReadWithTheVersionItIsBoundTo() throws Exception {
        Store store = new Store(1, HEAD);
        store.load("orders", 4, Step.end("End"));
        ObjectNode caller = instance("1-5-1", "orders", "ACTIVE", "1-6-1").put("version", 4);
        store.put("rec.1.inst.1-5-1.orders", bytes(caller));
        Found found = Reads.found(1, Needs.above("1-5-1"), store.versions, store, Store.NO_CLOCK);
        assertArrayEquals(bytes(caller), found.instances().get("1-5-1").data());
        assertNotNull(store.versions.version("orders", 4), "its version, read with it and kept");
        assertEquals(Set.of(Version.subject("orders", 4)), found.versions());
        // One not there is asked and not found, and no version is read for it; nor for one whose record cannot be read.
        Found none = Reads.found(1, Needs.above("1-9-1"), store.versions, store, Store.NO_CLOCK);
        assertTrue(none.instances().containsKey("1-9-1") && none.instances().get("1-9-1") == null);
        assertEquals(Set.of(), none.versions());
        store.put("rec.1.inst.1-7-1.orders", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Found unreadable = Reads.found(1, Needs.above("1-7-1"), store.versions, store, Store.NO_CLOCK);
        assertNotNull(unreadable.instances().get("1-7-1"));
        assertEquals(Set.of(), unreadable.versions());
        // A version not loaded is asked and not found: the decision then finds it cannot go on.
        store.put("rec.1.inst.1-8-1.orders", bytes(instance("1-8-1", "orders", "ACTIVE", null).put("version", 9)));
        assertEquals(Set.of(Version.subject("orders", 9)), Reads.found(1, Needs.above("1-8-1"), store.versions, store, Store.NO_CLOCK)
                .versions());
        assertNull(store.versions.version("orders", 9));
    }

    @Test
    void theMomentOfADecisionIsReadWhenItAsksForItAndStaysTheFirstOneRead() throws Exception {
        Store store = new Store(1, HEAD);
        Instant first = Instant.parse("2027-03-01T12:00:00.123456789Z");
        // What asks for no moment reads no clock: this one refuses to be read.
        Found none = Reads.found(1, Needs.more(List.of(), List.of("1-9-1"), List.of(), null), store.versions, store,
                Store.NO_CLOCK);
        assertNull(none.moment());
        assertNull(Reads.found(1, Needs.NOTHING, store.versions, store, Store.NO_CLOCK).moment());
        Found asked = none.with(Reads.found(1, Needs.theMoment(), store.versions, store, Clock.fixed(first, ZoneOffset.UTC)));
        assertEquals(first, asked.moment());
        assertTrue(asked.instances().containsKey("1-9-1"), "what was read before stays");
        // A later read, of records or of the moment again, leaves it as it was.
        Found later = asked.with(Reads.found(1, Needs.above("1-8-1"), store.versions, store, Store.NO_CLOCK));
        assertEquals(first, later.moment());
        assertEquals(first, later.with(Reads.found(1, Needs.theMoment(), store.versions, store,
                Clock.fixed(first.plusSeconds(5), ZoneOffset.UTC))).moment());
    }

    @Test
    void aChainOfCallsIsReadFromItsFirstInstanceDownToOneThatHasEndedOrIsNotThere() throws Exception {
        Store store = new Store(1, HEAD);
        store.put("rec.1.inst.1-5-1.root", bytes(instance("1-5-1", "root", "ACTIVE", "1-6-1")));
        store.put("rec.1.inst.1-6-1.middle", bytes(instance("1-6-1", "middle", "ACTIVE", "1-7-1")));
        store.put("rec.1.job.1-6-1.1-6-1-6.check", bytes(JSON.createObjectNode().put("kind", "job")));
        store.put("rec.1.inst.1-7-1.leaf", bytes(instance("1-7-1", "leaf", "COMPLETE", "1-8-1")));
        store.put("rec.1.inst.1-8-1.below", bytes(instance("1-8-1", "below", "ACTIVE", null)));
        Found found = Reads.found(1, Needs.more(List.of(), List.of(), List.of(), "1-6-1"), store.versions, store, Store.NO_CLOCK);
        assertEquals("1-6-1", found.belowOf());
        assertEquals(List.of("rec.1.inst.1-6-1.middle", "rec.1.inst.1-7-1.leaf"),
                found.below().stream().map(b -> b.instance().subject()).toList(), "the walk stops at one that has ended");
        assertEquals("rec.1.job.1-6-1.1-6-1-6.check", found.below().get(0).job().subject());
        assertNull(found.below().get(1).job());
        // One an outside service removed ends the chain.
        store.remove("rec.1.inst.1-7-1.leaf");
        assertEquals(List.of("rec.1.inst.1-6-1.middle"), Reads.found(1, Needs.more(List.of(), List.of(), List.of(),
                "1-6-1"), store.versions, store, Store.NO_CLOCK).below().stream().map(b -> b.instance().subject()).toList());
        assertEquals(List.of(), Reads.found(1, Needs.more(List.of(), List.of(), List.of(), "1-7-1"), store.versions,
                store, Store.NO_CLOCK).below());
    }

    @Test
    void theWalkDownAChainEndsAtAnInstanceWhoseCalledInstanceIsNoInstanceIdentityAndReadsNothingByIt() throws Exception {
        // The last holds an identity and more: the whole text is held to the form.
        for (String link : List.of("*", ">", "1-8", "1-8-1.*")) {
            Store store = new Store(1, HEAD);
            store.put("rec.1.inst.1-8-1.below", bytes(instance("1-8-1", "below", "ACTIVE", null)));
            store.put("rec.1.inst.1-6-1.middle", bytes(instance("1-6-1", "middle", "ACTIVE", link)));
            List<String> asked = new java.util.ArrayList<>();
            Found found = Reads.found(1, Needs.more(List.of(), List.of(), List.of(), "1-6-1"), store.versions,
                    (of, subjects) -> {
                        asked.add(subjects);
                        return store.last(of, subjects);
                    }, Store.NO_CLOCK);
            assertEquals(List.of("rec.1.inst.1-6-1.middle"), found.below().stream().map(b -> b.instance().subject())
                    .toList(), link);
            assertEquals(List.of("rec.1.inst.1-6-1.>", "rec.1.job.1-6-1.>"), asked, link + ": nothing is asked by the text");
        }
    }

    @Test
    void whatWasReadIsKeptWithWhatIsReadSince() {
        Found.Read instance = new Found.Read("rec.1.inst.1-5-1.orders", new byte[] {1});
        Found first = new Found(instance, null, Map.of(), List.of());
        Found more = new Found(null, null, Map.of(), List.of(), Set.of("billing"),
                Map.of("1-6-1", new Found.Read("rec.1.inst.1-6-1.billing", new byte[] {2})), Set.of("rec.1.ver.billing.2"),
                null, List.of(), null);
        Found both = first.with(more);
        assertEquals(instance, both.instance());
        assertEquals(Set.of("billing"), both.latestRead());
        assertEquals(Set.of("1-6-1"), both.instances().keySet());
        assertEquals(Set.of("rec.1.ver.billing.2"), both.versions());
    }

    @Test
    void aSubjectWrittenTwiceInOneDecisionIsWrittenOnceWithItsLastValue() {
        Decide.Made made = new Decide.Made(1, 7, "operator-1", HEAD, LIMITS);
        made.write("rec.1.inst.1-5-1.orders", new byte[] {1});
        made.write("rec.1.job.1-5-1.1-5-1-7.check", new byte[] {2});
        made.write("rec.1.inst.1-5-1.orders", new byte[] {3});
        Decision d = made.carriedOut(outcome -> {
        });
        assertEquals(List.of("rec.1.inst.1-5-1.orders", "rec.1.job.1-5-1.1-5-1-7.check", "rec.1.out.operator-1.7",
                "rec.1.head"), d.records().stream().map(Record::subject).toList());
        assertArrayEquals(new byte[] {3}, d.records().get(0).data());
    }

    @Test
    void theBrokersSubjectsMatchAsItMatchesThem() {
        assertTrue(Store.matches("rec.1.ver.billing.*", "rec.1.ver.billing.2"));
        assertFalse(Store.matches("rec.1.ver.billing.*", "rec.1.ver.billing.eu.2"));
        assertTrue(Store.matches("rec.1.inst.1-5-1.>", "rec.1.inst.1-5-1.orders.eu"));
        assertFalse(Store.matches("rec.1.inst.1-5-1.>", "rec.1.inst.1-5-1"));
    }

    /** An instance's record in its form, at step {@code S} of version 1, calling {@code called} when not null. */
    static ObjectNode instance(String id, String workflow, String state, String called) {
        ObjectNode node = JSON.createObjectNode().put("kind", "instance").put("id", id).put("workflow", workflow)
                .put("version", 1).put("step", "S").put("state", state).put("revision", 5);
        node.putObject("data");
        if (called != null) node.put("calledInstance", called);
        return node;
    }
}
