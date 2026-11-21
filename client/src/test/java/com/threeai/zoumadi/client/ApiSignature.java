// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A library's public Java API as lines of text, for its signature file (the libraries' signature files are the
 * check of their public API). It lists every public type of the library's API package, which leaves out its
 * {@code internal} package, and each type's public and protected members. Kept the same in both libraries' tests.
 */
final class ApiSignature {

    private ApiSignature() {
    }

    /** The public API of the classes compiled under {@code classes} in {@code pkg}, one sorted line per member. */
    static List<String> of(Path classes, String pkg) {
        Path dir = classes.resolve(pkg.replace('.', '/'));
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                String name = pkg + "." + file.getFileName().toString().replace(".class", "");
                Class<?> type = Class.forName(name, false, ApiSignature.class.getClassLoader());
                if (!visible(type)) continue;
                lines.add(declaration(type));
                String owner = type.getName();
                for (Constructor<?> c : type.getDeclaredConstructors()) {
                    if (member(c.getModifiers())) lines.add(owner + " " + modifiers(c.getModifiers()) + "<init>" + parameters(c) + exceptions(c));
                }
                for (Method m : type.getDeclaredMethods()) {
                    if (member(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                        lines.add(owner + " " + modifiers(m.getModifiers()) + m.getGenericReturnType().getTypeName() + " "
                                + m.getName() + parameters(m) + exceptions(m));
                    }
                }
                for (Field f : type.getDeclaredFields()) {
                    if (member(f.getModifiers()) && !f.isSynthetic()) {
                        lines.add(owner + " " + modifiers(f.getModifiers()) + f.getGenericType().getTypeName() + " " + f.getName());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
        return lines.stream().sorted().toList();
    }

    /** Compares the API with the file; with {@code -Dsignature.write=true} it writes the file instead. */
    static List<String> differences(List<String> api, Path file) {
        try {
            if (Boolean.getBoolean("signature.write")) {
                Files.writeString(file, String.join("\n", api) + "\n", StandardCharsets.UTF_8);
            }
            if (!Files.exists(file)) return List.of("no signature file " + file);
            List<String> kept = Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
            List<String> differences = new ArrayList<>();
            for (String line : api) if (!kept.contains(line)) differences.add("+ " + line);
            for (String line : kept) if (!api.contains(line)) differences.add("- " + line);
            return differences;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean visible(Class<?> type) {
        for (Class<?> t = type; t != null; t = t.getDeclaringClass()) {
            if (!Modifier.isPublic(t.getModifiers())) return false;
        }
        return !type.isSynthetic() && !type.isAnonymousClass();
    }

    private static boolean member(int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static String declaration(Class<?> type) {
        String kind = type.isRecord() ? "record" : type.isEnum() ? "enum" : type.isInterface() ? "interface" : "class";
        StringBuilder line = new StringBuilder(type.getName() + " " + kind);
        if (type.isRecord()) {
            line.append(Arrays.stream(type.getRecordComponents())
                    .map(c -> c.getGenericType().getTypeName() + " " + c.getName())
                    .collect(Collectors.joining(", ", "(", ")")));
        }
        int modifiers = type.getModifiers() & (Modifier.FINAL | Modifier.ABSTRACT | Modifier.STATIC);
        if (type.isInterface() || type.isRecord() || type.isEnum()) modifiers &= ~(Modifier.ABSTRACT | Modifier.FINAL | Modifier.STATIC);
        if (modifiers != 0) line.append(" ").append(Modifier.toString(modifiers));
        if (type.getSuperclass() != null && type.getSuperclass() != Object.class && type.getSuperclass() != Record.class
                && !type.isEnum()) {
            line.append(" extends ").append(type.getGenericSuperclass().getTypeName());
        }
        if (type.getGenericInterfaces().length > 0) {
            line.append(Arrays.stream(type.getGenericInterfaces()).map(java.lang.reflect.Type::getTypeName)
                    .collect(Collectors.joining(", ", " implements ", "")));
        }
        return line.toString();
    }

    private static String modifiers(int modifiers) {
        String text = Modifier.toString(modifiers & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.STATIC | Modifier.FINAL
                | Modifier.ABSTRACT));
        return text.isEmpty() ? "" : text + " ";
    }

    private static String parameters(Executable e) {
        return Arrays.stream(e.getGenericParameterTypes()).map(java.lang.reflect.Type::getTypeName)
                .collect(Collectors.joining(", ", "(", ")"));
    }

    private static String exceptions(Executable e) {
        if (e.getGenericExceptionTypes().length == 0) return "";
        return Arrays.stream(e.getGenericExceptionTypes()).map(java.lang.reflect.Type::getTypeName)
                .collect(Collectors.joining(", ", " throws ", ""));
    }
}
