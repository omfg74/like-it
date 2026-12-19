package ru.likeit.data;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Поиск по всем введённым словам; слова могут встречаться в любом порядке. */
record CardSearch(List<String> terms) {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    static CardSearch of(String query) {
        if (query == null) return new CardSearch(List.of());
        return new CardSearch(WHITESPACE.splitAsStream(normalize(query))
                .filter(term -> !term.isEmpty())
                .distinct()
                .toList());
    }

    boolean isEmpty() {
        return terms.isEmpty();
    }

    boolean matches(String text) {
        if (isEmpty()) return true;
        String normalized = normalize(text);
        return terms.stream().allMatch(normalized::contains);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT)
                .replace('ё', 'е');
    }
}
