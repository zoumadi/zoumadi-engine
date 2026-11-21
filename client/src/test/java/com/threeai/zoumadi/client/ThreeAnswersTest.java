// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import io.nats.client.Connection;
import io.nats.client.ErrorListener;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The three answers a sender gets on NATS 2.15.3: accepted,
 * with its position; not accepted, with the code that names why — a full room, the broker's permissions, no room for
 * the command's part; and not known, when the answer is lost.
 */
class ThreeAnswersTest {

    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String CALLER = UUID.randomUUID().toString();
    private static final String CONFIG = """
            listen: 0.0.0.0:4222
            jetstream { store_dir: /data }
            authorization {
              users = [
                {user: admin, password: "%s"},
                {user: caller-1, password: "%s", permissions: {
                  publish: {allow: ["cmd.*.start.caller-1.>"]},
                  subscribe: {allow: ["_INBOX_caller-1.>"]}}}
              ]
            }
            """.formatted(ADMIN, CALLER);

    private static GenericContainer<?> nats;

    @BeforeAll
    static void up() throws Exception {
        nats = new GenericContainer<>(DockerImageName.parse("nats:2.15.3-alpine"))
                .withCopyToContainer(Transferable.of(CONFIG), "/etc/nats/nats.conf").withCommand("-c", "/etc/nats/nats.conf")
                .withExposedPorts(4222).waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
        nats.start();
        try (Connection admin = Nats.connect(options().userInfo("admin", ADMIN).build())) {
            // Part one's commands' room takes one command; there is no room for part two's; part three's is the lost
            // answer's, since a command whose answer was lost may still be stored.
            admin.jetStreamManagement().addStream(StreamConfiguration.builder().name("COMMANDS_1").subjects("cmd.1.>")
                    .storageType(StorageType.Memory).maxMessages(1).discardPolicy(DiscardPolicy.New).build());
            admin.jetStreamManagement().addStream(StreamConfiguration.builder().name("COMMANDS_3").subjects("cmd.3.>")
                    .storageType(StorageType.Memory).build());
        }
    }

    @AfterAll
    static void down() {
        nats.stop();
    }

    @Test
    void eachAnswerIsTheOneTheBrokerGave() throws Exception {
        List<String> heard = new CopyOnWriteArrayList<>();
        Options.Builder options = options().userInfo("caller-1", CALLER).errorListener(new ErrorListener() {
            @Override
            public void errorOccurred(Connection conn, String error) {
                heard.add(error);
            }
        });
        try (ZoumadiClient caller = ZoumadiClient.connect(options, "caller-1", 3)) {
            String one = request(caller, 1, "a");
            String next = request(caller, 1, "n");
            String two = request(caller, 2, "b");

            Sent accepted = caller.newStart("w", one).send();
            assertEquals(1, accepted.part());
            assertTrue(accepted.position() > 0);

            NotAccepted full = assertThrows(NotAccepted.class, () -> caller.newStart("w", next).send());
            assertEquals("SYS_COMMAND_LOG_CAPACITY_EXHAUSTED", full.code(), full.getCause().toString());

            NotAccepted noRoom = assertThrows(NotAccepted.class, () -> caller.newStart("w", two).send());
            assertEquals("SYS_COMMAND_LOG_BROKER_REFUSAL_503", noRoom.code(), noRoom.getCause().toString());
        }
        try (ZoumadiClient other = ZoumadiClient.connect(options, "caller-2", 3)) {
            NotAccepted refused = assertThrows(NotAccepted.class, () -> other.newStart("w", "c").send());
            assertEquals("AUTH_PRINCIPAL_NOT_PERMITTED", refused.code(), refused.getCause().toString());
            assertTrue(heard.stream().anyMatch(e -> e.contains("Permissions Violation for Publish to \"cmd.")),
                    "the program's own listener still hears the broker: " + heard);
        }
    }

    @Test
    void anAnswerLostOnTheWayIsNotKnown() throws Exception {
        try (ZoumadiClient caller = ZoumadiClient.connect(options().userInfo("admin", ADMIN), "admin", 3)) {
            String three = request(caller, 3, "lost");
            nats.getDockerClient().pauseContainerCmd(nats.getContainerId()).exec();
            try {
                assertThrows(NotKnown.class, () -> caller.newStart("w", three).send());
            } finally {
                nats.getDockerClient().unpauseContainerCmd(nats.getContainerId()).exec();
            }
        }
    }

    /** A request identity whose start goes to {@code part}. */
    private static String request(ZoumadiClient caller, int part, String prefix) {
        for (int k = 0; ; k++) if (caller.part(prefix + k) == part) return prefix + k;
    }

    private static Options.Builder options() {
        return new Options.Builder().server("nats://" + nats.getHost() + ":" + nats.getMappedPort(4222))
                .connectionTimeout(Duration.ofSeconds(5));
    }
}
