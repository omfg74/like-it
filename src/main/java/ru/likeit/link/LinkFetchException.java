package ru.likeit.link;

/** Страницу или картинку прочитать нельзя. Это не пустые метаданные. */
public class LinkFetchException extends RuntimeException {

    public LinkFetchException(String message) {
        super(message);
    }
}
