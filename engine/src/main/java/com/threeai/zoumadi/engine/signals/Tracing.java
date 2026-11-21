// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.signals;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The engine's spans, sent over OTLP to the collector the deployment names. Spans are sent in batches from a
 * thread of their own: a collector that is slow or down holds up no decision, and what does not fit in the batches'
 * queue is dropped.
 */
final class Tracing implements AutoCloseable {

    private static final TextMapGetter<Map<String, String>> FROM = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private final SdkTracerProvider provider;
    private final Tracer tracer;

    /** @param address the collector's OTLP/HTTP address; its spans go to {@code /v1/traces} under it */
    Tracing(String address, String version) {
        provider = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(Attributes.of(
                        AttributeKey.stringKey("service.name"), "zoumadi-engine",
                        AttributeKey.stringKey("service.version"), version))))
                .addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                        .setEndpoint(address.replaceAll("/+$", "") + "/v1/traces").build()).build())
                .build();
        tracer = provider.get("com.threeai.zoumadi.engine");
    }

    /** The span of a command's decision, in the trace its W3C headers, {@code incoming}, name, or a new one. */
    Span start(int part, String kind, Map<String, String> incoming) {
        Context parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), incoming, FROM);
        return tracer.spanBuilder("decide " + kind).setParent(parent).setSpanKind(SpanKind.CONSUMER)
                .setAttribute("zoumadi.part", part).setAttribute("zoumadi.command.kind", kind).startSpan();
    }

    /** The W3C headers that carry {@code span}'s trace on. */
    static Map<String, String> carried(Span span) {
        Map<String, String> headers = new LinkedHashMap<>();
        W3CTraceContextPropagator.getInstance().inject(Context.root().with(span), headers, Map::put);
        return headers;
    }

    /** Sends what is left and stops. */
    @Override
    public void close() {
        provider.close();
    }
}
