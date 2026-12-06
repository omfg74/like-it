package ru.likeit.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.DeleteMapping;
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

/** Карточки «что понравилось» и их фотографии. */
@RestController
public class ItemController {

    private static final List<String> CATEGORIES =
            List.of("чай", "кофе", "вино", "ресторан", "кафе", "продукт", "место", "другое");

    private final Store store;
    private final Uploads uploads;

    public ItemController(Store store, Uploads uploads) {
        this.store = store;
        this.uploads = uploads;
    }

    // --- Мои карточки ---
    @GetMapping("/api/items")
    public Map<String, Object> list(HttpServletRequest request,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(required = false) String category) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();

        StringBuilder sql = new StringBuilder("SELECT * FROM items WHERE user_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (category != null && CATEGORIES.contains(category)) {
            sql.append(" AND category = ?");
            params.add(category);
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim() + "%";
            sql.append(" AND (title LIKE ? OR comment LIKE ? OR place LIKE ?)");
            params.add(like);
            params.add(like);
            params.add(like);
        }
        sql.append(" ORDER BY datetime(created_at) DESC, id DESC LIMIT 500");
        List<Map<String, Object>> items = store.queryForList(sql.toString(), params).stream()
                .map(i -> store.itemDto(i, false))
                .toList();
        return Map.of("items", items);
    }

    @PostMapping("/api/items")
    public Map<String, Object> create(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        Payload v = parsePayload(body);
        long id = store.insert(
                "INSERT INTO items (user_id, title, category, comment, link, place, lat, lng, is_public) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId, v.title(), v.category(), v.comment(), v.link(), v.place(), v.lat(), v.lng(), v.isPublic());
        return Map.of("item", store.itemDto(store.itemById(id), false));
    }

    @GetMapping("/api/items/{id}")
    public Map<String, Object> get(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        boolean isOwner = user != null && ((Number) user.get("id")).longValue() == ((Number) item.get("user_id")).longValue();
        boolean isAdmin = user != null && "admin".equals(user.get("role"));
        if (((Number) item.get("is_public")).intValue() == 0 && !isOwner && !isAdmin) {
            throw new ApiException(403, "Карточка приватная");
        }
        return Map.of(
                "item", store.itemDto(item, !isOwner),
                "is_owner", isOwner);
    }

    @PutMapping("/api/items/{id}")
    public Map<String, Object> update(HttpServletRequest request,
                                      @PathVariable long id,
                                      @RequestBody Map<String, Object> body) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() != userId) {
            throw new ApiException(403, "Можно редактировать только свои карточки");
        }
        Payload v = parsePayload(body);
        store.update("""
                UPDATE items
                SET title = ?, category = ?, comment = ?, link = ?, place = ?, lat = ?, lng = ?, is_public = ?,
                    updated_at = datetime('now')
                WHERE id = ?
                """,
                v.title(), v.category(), v.comment(), v.link(), v.place(), v.lat(), v.lng(), v.isPublic(), id);
        return Map.of("item", store.itemDto(store.itemById(id), false));
    }

    @DeleteMapping("/api/items/{id}")
    public Map<String, Object> delete(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() != userId) {
            throw new ApiException(403, "Можно удалять только свои карточки");
        }
        List<String> filenames = store.itemPhotoFilenames(id);
        store.update("DELETE FROM items WHERE id = ?", id);
        uploads.deleteFiles(filenames);
        return Map.of("ok", true);
    }

    // --- Фотографии ---
    @PostMapping("/api/items/{id}/photos")
    public Map<String, Object> uploadPhotos(HttpServletRequest request,
                                            @PathVariable long id,
                                            @RequestParam(value = "photos", required = false) List<MultipartFile> files) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() != userId) {
            throw new ApiException(403, "Можно загружать фото только к своим карточкам");
        }
        if (files == null || files.stream().allMatch(MultipartFile::isEmpty)) {
            throw new ApiException(400, "Файлы не переданы");
        }
        for (MultipartFile file : files) {
            if (file.isEmpty()) continue;
            String filename = uploads.save(file);
            store.update("INSERT INTO photos (item_id, filename) VALUES (?, ?)", id, filename);
        }
        return Map.of("photos", store.photosDto(id));
    }

    @DeleteMapping("/api/items/{id}/photos/{photoId}")
    public Map<String, Object> deletePhoto(HttpServletRequest request, @PathVariable long id, @PathVariable long photoId) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() != userId) {
            throw new ApiException(403, "Нет доступа");
        }
        Map<String, Object> photo = store.photoById(photoId, id);
        if (photo == null) throw new ApiException(404, "Фото не найдено");
        store.update("DELETE FROM photos WHERE id = ?", photoId);
        uploads.deleteFile((String) photo.get("filename"));
        return Map.of("ok", true);
    }

    // --- Разбор payload ---
    private record Payload(String title, String category, String comment, String link,
                           String place, Double lat, Double lng, int isPublic) {
    }

    private static Payload parsePayload(Map<String, Object> body) {
        String title = str(body.get("title")).trim();
        if (title.isEmpty()) throw new ApiException(400, "Укажите название");
        String category = CATEGORIES.contains(str(body.get("category"))) ? str(body.get("category")) : "другое";
        return new Payload(
                title,
                category,
                str(body.get("comment")),
                str(body.get("link")).trim(),
                str(body.get("place")).trim(),
                coord(body.get("lat")),
                coord(body.get("lng")),
                Boolean.TRUE.equals(body.get("is_public")) ? 1 : 0);
    }

    private static Double coord(Object o) {
        if (o == null) return null;
        if (o instanceof String s && s.isBlank()) return null;
        try {
            double d = Double.parseDouble(String.valueOf(o));
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
