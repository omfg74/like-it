package ru.likeit.telegram;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import ru.likeit.vision.ImageKind;
import ru.likeit.vision.LabelSuggestion;
import ru.likeit.vision.VisionService;

/** Тот же VisionService, что и кнопка «Распознать» в форме карточки. */
@Component
public class VisionLabelReader implements LabelReader {

    private static final Logger log = LoggerFactory.getLogger(VisionLabelReader.class);

    private final VisionService vision;

    public VisionLabelReader(VisionService vision) {
        this.vision = vision;
    }

    @Override
    public boolean available() {
        try {
            return Boolean.TRUE.equals(vision.status(false).get("available"));
        } catch (RuntimeException e) {
            log.warn("Не удалось проверить распознавание: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public LabelSuggestion recognize(byte[] image, String mediaType) {
        String detected = ImageKind.require(image);
        return vision.recognize(image, detected);
    }
}
