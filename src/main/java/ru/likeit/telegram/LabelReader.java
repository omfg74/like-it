package ru.likeit.telegram;

import ru.likeit.vision.LabelSuggestion;

/** Общий сервис распознавания: бот только спрашивает доступность и передаёт фото. */
public interface LabelReader {

    boolean available();

    LabelSuggestion recognize(byte[] image, String mediaType);
}
