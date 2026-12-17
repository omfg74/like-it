package ru.likeit.link;

/** Чтение страницы по ссылке. Редактор и бот вызывают одну реализацию. */
@FunctionalInterface
public interface LinkMetadata {

    LinkPreview load(String url);
}
