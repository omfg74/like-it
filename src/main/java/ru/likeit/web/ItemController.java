package ru.likeit.web;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import ru.likeit.data.RecommendationThanksStore;
import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.link.LinkPreviewService;

/** Карточки «что понравилось», их фотографии и want-it. */
@RestController
public class ItemController {

    private final Store store;
    private final RecommendationThanksStore thanks;
    private final Uploads uploads;
    private final LinkPreviewService links;
    private final TransactionTemplate transactions;

    public ItemController(Store store, RecommendationThanksStore thanks, Uploads uploads, LinkPreviewService links,
                          PlatformTransactionManager transactions) {
        this.store = store;
        this.thanks = thanks;
        this.uploads = uploads;
        this.links = links;
        this.transactions = new TransactionTemplate(transactions);
    }

    // --- Мои карточки ---
    @GetMapping("/api/items")
    public Map<String, Object> list(HttpServletRequest request,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(required = false) String tag) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();

        List<Map<String, Object>> items = store.ownItems(userId, q, tag).stream()
                .map(i -> store.itemDto(i, false, userId))
                .toList();
        return Map.of("items", items);
    }

    @PostMapping("/api/items")
    public Map<String, Object> create(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        Payload v = parsePayload(body);
        long id = store.createItem(userId, v.title(), v.comment(), v.link(), v.place(), v.lat(), v.lng(), v.isPublic());
        attachTags(id, v.tags());
        return Map.of("item", store.itemDto(store.itemById(id), false, userId));
    }

    @GetMapping("/api/items/{id}")
    public Map<String, Object> get(HttpServletRequest request, HttpServletResponse response, @PathVariable long id) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        boolean isOwner = user != null && ((Number) user.get("id")).longValue() == ((Number) item.get("user_id")).longValue();
        boolean isAdmin = user != null && "admin".equals(user.get("role"));
        if (((Number) item.get("is_public")).intValue() == 0 && !isOwner && !isAdmin) {
            throw new ApiException(403, "Карточка приватная");
        }
        Long viewerId = user == null ? null : ((Number) user.get("id")).longValue();
        Map<String, Object> dto = store.itemDto(item, !isOwner, viewerId);
        List<Map<String, Object>> originals = store.queryForList("""
                SELECT source.id FROM want_trials trial
                JOIN items source ON source.id = trial.source_item_id AND source.is_public = 1
                WHERE trial.item_id = ?
                """, List.of(id));
        if (!originals.isEmpty()) dto.put("original_item_id", originals.getFirst().get("id"));
        if (isOwner) {
            long count = thanks.countForOwner(id, viewerId);
            if (count > 0) dto.put("recommendation_thanks_count", count);
            thanks.sentState(id, viewerId).ifPresent(sent -> dto.put("recommendation_thanked", sent));
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return Map.of("item", dto, "is_owner", isOwner);
    }

    @PutMapping(value = "/api/items/{id}/recommendation-thanks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> setRecommendationThanks(HttpServletRequest request, HttpServletResponse response,
                                                      @PathVariable long id, @RequestBody Map<String, Object> body) {
        long senderId = authenticatedUserId(request);
        if (!(body.get("thanked") instanceof Boolean thanked)) {
            throw new ApiException(400, "Укажите, отправить или отозвать благодарность");
        }
        boolean available = thanks.setSent(id, senderId, thanked);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return Map.of("thanked", thanked, "available", available);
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
        store.detachAllTags(id);
        store.update("""
                UPDATE items
                SET title = ?, comment = ?, link = ?, place = ?, lat = ?, lng = ?, is_public = ?,
                    updated_at = datetime('now')
                WHERE id = ?
                """,
                v.title(), v.comment(), v.link(), v.place(), v.lat(), v.lng(), v.isPublic(), id);
        attachTags(id, v.tags());
        return Map.of("item", store.itemDto(store.itemById(id), false, userId));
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

    // --- Want-it ---
    /** Переключает want-it текущего пользователя на публичную карточку другого пользователя. */
    @PostMapping("/api/items/{id}/want")
    public Map<String, Object> toggleWant(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> item = store.itemById(id);
        if (item == null) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        if (((Number) item.get("user_id")).longValue() == userId) {
            throw new ApiException(400, "Нельзя добавлять в want-it свою карточку");
        }
        if (((Number) item.get("is_public")).intValue() == 0) {
            throw new ApiException(403, "Карточка приватная");
        }
        boolean wanted = store.isWanted(userId, id);
        if (wanted) {
            store.update("DELETE FROM wants WHERE user_id = ? AND item_id = ?", userId, id);
        } else {
            store.update("INSERT OR IGNORE INTO wants (user_id, item_id) VALUES (?, ?)", userId, id);
        }
        return Map.of("wanted", !wanted, "count", store.wantsCount(id));
    }

    /** Данные для новой формы или id своей карточки, уже созданной этой попыткой. */
    @GetMapping("/api/items/{id}/tried")
    public Map<String, Object> triedSeed(HttpServletRequest request, HttpServletResponse response,
                                        @PathVariable long id, @RequestParam String attempt) {
        long userId = authenticatedUserId(request);
        validateAttempt(attempt);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return transactions.execute(status -> {
            Long savedId = savedTrial(userId, id, attempt);
            if (savedId != null) return Map.of("item_id", savedId);
            return Map.of("title", requireWantedSource(userId, id).get("title"));
        });
    }

    @PostMapping(value = "/api/items/{id}/tried", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> saveTried(HttpServletRequest request, @PathVariable long id,
                                       @RequestParam String attempt, @RequestPart("item") Map<String, Object> body,
                                       @RequestParam(value = "photos", required = false) List<MultipartFile> photos) {
        long userId = authenticatedUserId(request);
        validateAttempt(attempt);
        return transactions.execute(status -> {
            Long savedId = savedTrial(userId, id, attempt);
            if (savedId != null) return Map.of("item_id", savedId, "replayed", true);
            requireWantedSource(userId, id);
            Payload v = parsePayload(body);
            List<MultipartFile> files = photos == null ? List.of() : photos;
            checkPhotoCapacity(0, files.size());
            long newId = store.createItem(userId, v.title(), v.comment(), v.link(), v.place(),
                    v.lat(), v.lng(), v.isPublic());
            attachTags(newId, v.tags());
            saveTrialPhotos(newId, files);
            store.update("INSERT INTO want_trials (item_id, user_id, source_item_id, attempt) VALUES (?, ?, ?, ?)",
                    newId, userId, id, attempt);
            if (store.update("DELETE FROM wants WHERE user_id = ? AND item_id = ?", userId, id) != 1) {
                throw new ApiException(409, "Карточки больше нет в вашем want-it");
            }
            return Map.of("item_id", newId, "replayed", false);
        });
    }

    private Map<String, Object> requireWantedSource(long userId, long sourceId) {
        List<Map<String, Object>> rows = store.queryForList("""
                SELECT i.title, i.user_id, i.is_public,
                       EXISTS (SELECT 1 FROM wants w WHERE w.item_id = i.id AND w.user_id = ?) AS wanted
                FROM items i WHERE i.id = ?
                """, List.of(userId, sourceId));
        if (rows.isEmpty()) throw new ApiException(404, "Карточка не найдена");
        Map<String, Object> source = rows.getFirst();
        if (((Number) source.get("user_id")).longValue() == userId) {
            throw new ApiException(400, "Действие «Попробовал» доступно только для чужих карточек");
        }
        if (((Number) source.get("is_public")).intValue() != 1) {
            throw new ApiException(403, "Карточка приватная");
        }
        if (((Number) source.get("wanted")).intValue() != 1) {
            throw new ApiException(409, "Карточки больше нет в вашем want-it");
        }
        return source;
    }

    private Long savedTrial(long userId, long sourceId, String attempt) {
        List<Map<String, Object>> rows = store.queryForList("""
                SELECT item_id, source_item_id FROM want_trials WHERE user_id = ? AND attempt = ?
                """, List.of(userId, attempt));
        if (rows.isEmpty()) return null;
        Map<String, Object> saved = rows.getFirst();
        if (((Number) saved.get("source_item_id")).longValue() != sourceId) {
            throw new ApiException(409, "Эта попытка относится к другой карточке");
        }
        return ((Number) saved.get("item_id")).longValue();
    }

    private void saveTrialPhotos(long itemId, List<MultipartFile> files) {
        if (files.isEmpty()) return;
        for (MultipartFile file : files) uploads.assertImage(file);
        List<String> written = new ArrayList<>();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) uploads.deleteFiles(written);
            }
        });
        for (MultipartFile file : files) {
            String filename = uploads.save(file);
            written.add(filename);
            store.update("INSERT INTO photos (item_id, filename) VALUES (?, ?)", itemId, filename);
        }
    }

    private static long authenticatedUserId(HttpServletRequest request) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        if (user == null) throw new ApiException(401, "Требуется вход");
        return ((Number) user.get("id")).longValue();
    }

    private static void validateAttempt(String attempt) {
        if (!attempt.matches("[0-9a-f]{32}")) {
            throw new ApiException(400, "Некорректный идентификатор попытки");
        }
    }

    /**
     * Превью страницы для редактора. Карточку не создаёт и фото в хранилище не пишет:
     * картинка возвращается байтами, браузер не ходит по внешнему адресу.
     */
    @PostMapping("/api/items/link-preview")
    public Map<String, Object> linkPreview(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        if (AuthInterceptor.currentUser(request) == null) throw new ApiException(401, "Требуется вход");
        String url = str(body.get("url"));
        if (url.isBlank()) url = str(body.get("link"));
        return links.preview(url).toMap();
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
        List<MultipartFile> incoming = files.stream().filter(f -> !f.isEmpty()).toList();
        checkPhotoCapacity(store.photoCount(id), incoming.size());
        for (MultipartFile file : incoming) uploads.assertImage(file);
        for (MultipartFile file : incoming) {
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

    /** Не больше 10 фото на карточку — то же ограничение, что в форме. */
    static final int MAX_PHOTOS = 10;

    static void checkPhotoCapacity(int existing, int incoming) {
        if (existing + incoming > MAX_PHOTOS) {
            throw new ApiException(400, "Не больше 10 фотографий на карточку");
        }
    }

    // --- Разбор payload ---
    private record Payload(String title, List<String> tags, String comment, String link,
                           String place, Double lat, Double lng, int isPublic) {
    }

    private static Payload parsePayload(Map<String, Object> body) {
        String title = str(body.get("title")).trim();
        if (title.isEmpty()) throw new ApiException(400, "Укажите название");
        List<String> tags = parseTags(body.get("tags"));
        if (tags.isEmpty()) {
            // Совместимость: старое поле category превращаем в тег
            Object category = body.get("category");
            tags = parseTags(category == null ? List.of() : List.of(category));
        }
        return new Payload(
                title,
                tags,
                str(body.get("comment")),
                HttpLinks.require(str(body.get("link"))),
                str(body.get("place")).trim(),
                coord(body.get("lat")),
                coord(body.get("lng")),
                Boolean.TRUE.equals(body.get("is_public")) ? 1 : 0);
    }

    /** Нормализация тегов: нижний регистр, схлопывание пробелов, дедуп, максимум 10 по 30 символов. */
    private static List<String> parseTags(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            String tag = str(o).trim().toLowerCase().replaceAll("\\s+", " ");
            if (tag.isEmpty() || tag.length() > 30) continue;
            out.add(tag);
            if (out.size() >= 10) break;
        }
        return List.copyOf(out);
    }

    private void attachTags(long itemId, List<String> tags) {
        for (String name : tags) {
            store.attachTag(itemId, store.tagIdByName(name));
        }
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
