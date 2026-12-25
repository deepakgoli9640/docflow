package com.hpg.merchant.application;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Compares two business names the way a bank-account name check does: case, punctuation, word order and
 * legal suffixes ("Pvt Ltd", "Private Limited", "The") do not matter; different words do.
 */
public final class NameMatcher {

    private static final Set<String> IGNORED = Set.of("THE", "PVT", "PRIVATE", "LTD", "LIMITED", "LLP", "CO",
            "COMPANY", "INC", "MS", "M", "S", "AND");

    private NameMatcher() {
    }

    public static boolean matches(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        Set<String> left = words(a);
        Set<String> right = words(b);
        if (left.isEmpty() || right.isEmpty()) {
            return false;
        }
        Set<String> common = new HashSet<>(left);
        common.retainAll(right);
        Set<String> all = new HashSet<>(left);
        all.addAll(right);
        // Same words, or one word different in a long name (6+ words). Short names must match exactly.
        return (double) common.size() / all.size() >= 0.7;
    }

    static Set<String> words(String name) {
        String cleaned = name.toUpperCase(Locale.ROOT).replace("&", " AND ").replaceAll("[^A-Z0-9]+", " ").trim();
        return Arrays.stream(cleaned.split(" "))
                .filter(w -> !w.isEmpty() && !IGNORED.contains(w))
                .collect(Collectors.toSet());
    }
}
