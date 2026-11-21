// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The schemas of the wire contract, {@code docs/03_architecture/api/asyncapi.yaml}, to check records against. */
final class WireContract {

    private static final JsonNode SPEC = read();

    private WireContract() {
    }

    /** The contract as it is written. */
    static JsonNode spec() {
        return SPEC;
    }

    /**
     * What keeps {@code record} from the form of the schema {@code name}; nothing when it is in that form. The fields
     * {@code notWritten} are left out of the schema's required ones, for a record the skeleton cannot complete yet.
     */
    static List<String> errors(String name, byte[] record, String... notWritten) {
        ObjectNode schemas = SPEC.path("components").path("schemas").deepCopy();
        if (schemas.path(name).path("required") instanceof ArrayNode required) {
            List<String> left = List.of(notWritten);
            for (int i = required.size() - 1; i >= 0; i--) if (left.contains(required.get(i).asText())) required.remove(i);
        }
        String defs = schemas.toString().replace("\"#/components/schemas/", "\"#/$defs/");
        return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema("{\"$defs\":" + defs + ",\"$ref\":\"#/$defs/" + name + "\"}")
                .validate(new String(record, StandardCharsets.UTF_8), InputFormat.JSON).stream()
                .map(Object::toString).toList();
    }

    private static JsonNode read() {
        Path path = Path.of("../docs/03_architecture/api/asyncapi.yaml");
        if (!Files.exists(path)) path = Path.of("docs/03_architecture/api/asyncapi.yaml");
        try {
            return new ObjectMapper(new YAMLFactory()).readTree(Files.readString(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
