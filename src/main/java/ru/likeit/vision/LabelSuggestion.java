package ru.likeit.vision;

import java.util.List;

/** Предложение для формы. В карточку само не записывается. */
public record LabelSuggestion(String title, List<String> tags, boolean readable) {
}
