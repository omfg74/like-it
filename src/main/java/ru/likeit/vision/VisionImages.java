package ru.likeit.vision;

import java.util.Base64;

/** Крошечный PNG для проверки, что модель принимает изображение. Не пользовательское фото. */
public final class VisionImages {

    public static final String PROBE_PROMPT =
            "проверка доступности: ответьте одним словом ok. Это не этикетка.";

    public static final String RECOGNIZE_PROMPT = """
            Ты читаешь этикетку на фотографии упаковки. Верни только JSON-объект:
            {"title":"","brand":"","tags":[]}
            title — название продукта так, как оно написано.
            brand — бренд или производитель, если его можно прочитать.
            tags — короткие теги на русском в нижнем регистре, которые прямо следуют из этикетки (тип, вкус, сорт). Не больше 8.
            Если слово неразборчиво, оставь строку пустой или не включай тег. Не додумывай и не переводи наугад.
            """;

    /** 1×1 PNG. */
    public static final byte[] PROBE_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private VisionImages() {
    }
}
