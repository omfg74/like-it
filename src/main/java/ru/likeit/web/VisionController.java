package ru.likeit.web;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.vision.ImageKind;
import ru.likeit.vision.LabelSuggestion;
import ru.likeit.vision.VisionService;

/** Настройки распознавания и предложение названия с тегами. Карточку не меняет. */
@RestController
public class VisionController {

    private final VisionService vision;
    private final Store store;
    private final Uploads uploads;

    public VisionController(VisionService vision, Store store, Uploads uploads) {
        this.vision = vision;
        this.store = store;
        this.uploads = uploads;
    }

    @GetMapping("/api/admin/vision")
    public Map<String, Object> adminGet() {
        return vision.adminView();
    }

    @PutMapping("/api/admin/vision")
    public Map<String, Object> adminSave(@RequestBody Map<String, Object> body) {
        return vision.save(Boolean.TRUE.equals(body.get("enabled")), str(body.get("base_url")), str(body.get("model")));
    }

    @PostMapping("/api/admin/vision/check")
    public Map<String, Object> check() {
        return vision.status(true);
    }

    @PostMapping("/api/admin/vision/models")
    public Map<String, Object> listModels() {
        return vision.listModels();
    }

    @GetMapping("/api/vision/status")
    public Map<String, Object> status() {
        return vision.status(false);
    }

    @PostMapping("/api/items/recognize")
    public Map<String, Object> recognizeUpload(@RequestParam("photo") MultipartFile photo) {
        byte[] data = bytes(photo);
        return suggestion(vision.recognize(data, ImageKind.require(data)));
    }

    @PostMapping("/api/items/{id}/photos/{photoId}/recognize")
    public Map<String, Object> recognizeSaved(HttpServletRequest request,
                                              @PathVariable long id,
                                              @PathVariable long photoId) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() != userId) {
            throw new ApiException(403, "Можно распознавать фото только своей карточки");
        }
        Map<String, Object> photo = store.photoById(photoId, id);
        if (photo == null) throw new ApiException(404, "Фото не найдено");
        byte[] data = uploads.read(str(photo.get("filename")));
        return suggestion(vision.recognize(data, ImageKind.require(data)));
    }

    private static byte[] bytes(MultipartFile photo) {
        if (photo == null || photo.isEmpty()) throw new ApiException(400, "Файл не передан");
        try {
            return photo.getBytes();
        } catch (IOException e) {
            throw new ApiException(400, "Не удалось прочитать файл");
        }
    }

    private static Map<String, Object> suggestion(LabelSuggestion suggestion) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", suggestion.title());
        out.put("tags", suggestion.tags());
        out.put("readable", suggestion.readable());
        return out;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
