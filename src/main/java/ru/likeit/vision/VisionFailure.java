package ru.likeit.vision;

/** Сбой вызова модели. DOWN — сервис недоступен, BAD_RESPONSE — ответ пришёл, но разобрать его нельзя. */
public final class VisionFailure extends RuntimeException {

    public enum Kind { DOWN, BAD_RESPONSE }

    private final Kind kind;

    public VisionFailure(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
