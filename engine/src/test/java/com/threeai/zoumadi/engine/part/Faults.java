// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import io.nats.client.JetStreamApiException;
import io.nats.client.api.ApiResponse;
import io.nats.client.support.JsonParser;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * The faults the part processor's tests put between it and a real NATS server: a proxy of one of the Java client's
 * interfaces that answers some calls itself and passes the others on, and the broker's refusal numbered as NATS
 * numbers it.
 */
final class Faults {

    /** What a {@link Handler} returns for a call it passes on to the proxied object. */
    static final Object PASS = new Object();

    private Faults() {
    }

    /** Answers a call of a proxy, or returns {@link #PASS} to pass it on. */
    interface Handler {
        Object handle(Method method, Object[] args) throws Exception;
    }

    /** A {@code type} that gives each call to {@code handler} first, and to {@code target} when it passes it on. */
    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, T target, Handler handler) {
        InvocationHandler invocation = (p, method, args) -> {
            Object handled;
            try {
                handled = handler.handle(method, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (handled != PASS) return handled;
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, invocation);
    }

    /** The broker's refusal numbered {@code code}. */
    static JetStreamApiException refusal(int code) {
        String error = "{\"error\":{\"code\":400,\"err_code\":" + code + ",\"description\":\"refused\"}}";
        return new JetStreamApiException(new ApiResponse<Void>(JsonParser.parseUnchecked(error)) {
        });
    }
}
