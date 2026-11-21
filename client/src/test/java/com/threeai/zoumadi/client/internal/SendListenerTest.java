// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client.internal;

import io.nats.client.ErrorListener;
import io.nats.client.Options;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The library listens on the connection beside the program's own listener, which it keeps:
 * every report the client gives reaches the program's listener as it
 * came, and a program with no listener of its own loses nothing by the library's.
 */
class SendListenerTest {

    @Test
    void everyReportTheLibraryHearsReachesTheProgramsOwnListener() throws Exception {
        List<String> heard = new CopyOnWriteArrayList<>();
        ErrorListener theirs = (ErrorListener) Proxy.newProxyInstance(ErrorListener.class.getClassLoader(),
                new Class<?>[]{ErrorListener.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return method.invoke(this, args);
                    heard.add(method.getName());
                    return method.getReturnType() == String.class ? "" : null;
                });
        Send send = Send.listening(new Options.Builder().errorListener(theirs));

        Set<String> reports = new TreeSet<>();
        for (Method method : reports()) {
            method.invoke(send, arguments(method));
            reports.add(method.getName());
        }
        assertFalse(reports.isEmpty());
        assertEquals(reports, new TreeSet<>(heard), "every report passed on, once each");
        assertEquals(reports.size(), heard.size());
    }

    @Test
    void aProgramWithNoListenerOfItsOwnLosesNothingByTheLibrarys() throws Exception {
        Send send = Send.listening(new Options.Builder());
        for (Method method : reports()) method.invoke(send, arguments(method));
    }

    /** The reports of the client that the library's listener takes. */
    private static List<Method> reports() {
        Set<String> listener = Arrays.stream(ErrorListener.class.getMethods()).map(Method::getName)
                .collect(Collectors.toSet());
        return Arrays.stream(Send.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && listener.contains(m.getName()))
                .toList();
    }

    private static Object[] arguments(Method method) {
        return Arrays.stream(method.getParameterTypes()).map(type -> type == long.class ? (Object) 0L : null)
                .toArray();
    }
}
