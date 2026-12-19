package ru.likeit.web;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.CollectionStore;
import ru.likeit.data.CollectionStore.Draft;
import ru.likeit.data.CollectionStore.DraftEntry;

@RestController
@RequestMapping(CollectionController.PATH)
public class CollectionController {
    static final String PATH = "/api/collections";
    static final String UUID_V4 = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final Pattern SHARE_PATH = Pattern.compile(PATH + "/share/" + UUID_V4);

    private static final int MAX_TITLE = 120;
    private static final int MAX_CAPTION = 300;
    private static final int MAX_ENTRIES = 100;

    private final CollectionStore collections;

    public CollectionController(CollectionStore collections) {
        this.collections = collections;
    }

    static boolean isPublicPath(String path) {
        return SHARE_PATH.matcher(path).matches();
    }

    @GetMapping
    public ResponseEntity<List<CollectionStore.Summary>> list(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(collections.list(actor(request)));
    }

    @GetMapping("/cards")
    public ResponseEntity<CollectionStore.Choices> cards(HttpServletRequest request,
            @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int offset) {
        long owner = actor(request);
        if (q.length() > MAX_TITLE || offset < 0) throw new ApiException(400, "Некорректный запрос карточек");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(collections.choices(owner, q, offset));
    }

    @GetMapping("/{id}")
    public ResponseEntity<CollectionStore.EditView> edit(HttpServletRequest request, @PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(collections.editView(actor(request), id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CollectionStore.Summary create(HttpServletRequest request, @RequestBody JsonNode body) {
        return collections.create(actor(request), draft(body));
    }

    @PutMapping("/{id}")
    public CollectionStore.Summary update(HttpServletRequest request, @PathVariable long id,
            @RequestBody JsonNode body) {
        return collections.update(actor(request), id, draft(body));
    }

    @PostMapping("/{id}/rotate")
    public Map<String, String> rotate(HttpServletRequest request, @PathVariable long id) {
        return Map.of("key", collections.rotate(actor(request), id));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(HttpServletRequest request, @PathVariable long id) {
        collections.delete(actor(request), id);
    }

    @GetMapping("/share/{key:" + UUID_V4 + "}")
    public CollectionStore.PublicView shared(@PathVariable String key, HttpServletResponse response) {
        // Запрещаем хранить в кеше и саму подборку, и 404 после отзыва ссылки.
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        return collections.shared(key);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidJson() {
        return Map.of("error", "Некорректные данные подборки");
    }

    static long actor(HttpServletRequest request) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        if (user == null) throw new ApiException(401, "Требуется вход");
        return ((Number) user.get("id")).longValue();
    }

    private static Draft draft(JsonNode body) {
        JsonNode name = body.path("title");
        if (!name.isTextual() || name.textValue().isBlank() || name.textValue().strip().length() > MAX_TITLE) {
            throw new ApiException(400, "Укажите название до 120 символов");
        }
        JsonNode entries = body.path("entries");
        if (!entries.isArray() || entries.size() > MAX_ENTRIES) {
            throw new ApiException(400, "Укажите список из не более чем 100 карточек");
        }
        List<DraftEntry> parsed = new ArrayList<>();
        var seen = new HashSet<Long>();
        for (JsonNode entry : entries) {
            JsonNode itemId = entry.path("itemId");
            if (!itemId.isIntegralNumber() || !itemId.canConvertToLong() || itemId.longValue() <= 0) {
                throw new ApiException(400, "Некорректная карточка в подборке");
            }
            if (!seen.add(itemId.longValue())) throw new ApiException(400, "Карточки в подборке не должны повторяться");
            parsed.add(new DraftEntry(itemId.longValue(), caption(entry)));
        }
        return new Draft(name.textValue().strip(), parsed);
    }

    static String caption(JsonNode entry) {
        JsonNode caption = entry.path("caption");
        if (caption.isMissingNode()) return "";
        if (!caption.isTextual() || caption.textValue().strip().length() > MAX_CAPTION) {
            throw new ApiException(400, "Подпись к карточке не должна быть длиннее 300 символов");
        }
        return caption.textValue().strip();
    }
}
