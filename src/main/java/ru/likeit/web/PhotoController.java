package ru.likeit.web;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;

/** Фото карточки. Черновик без карточки по этому адресу не отдаётся. */
@RestController
public class PhotoController {

    private final Store store;
    private final Uploads uploads;
    private final AuthInterceptor auth;

    public PhotoController(Store store, Uploads uploads, AuthInterceptor auth) {
        this.store = store;
        this.uploads = uploads;
        this.auth = auth;
    }

    @GetMapping("/uploads/{filename:[A-Za-z0-9._\\-]+}")
    public ResponseEntity<byte[]> photo(@PathVariable String filename, HttpServletRequest request) {
        Map<String, Object> row = store.photoItemByFilename(filename);
        if (row == null) throw new ApiException(404, "Фото не найдено");
        boolean isPublic = ((Number) row.get("is_public")).intValue() != 0;
        if (!isPublic && !canSee(request, row)) throw new ApiException(403, "Нет доступа к фото");
        int dot = filename.lastIndexOf('.');
        if (dot < 0) throw new ApiException(404, "Фото не найдено");
        byte[] data = uploads.read(filename);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(Uploads.contentType(filename.substring(dot))))
                .body(data);
    }

    private boolean canSee(HttpServletRequest request, Map<String, Object> row) {
        Map<String, Object> user = auth.authenticate(request);
        if (user == null) return false;
        boolean owner = ((Number) user.get("id")).longValue() == ((Number) row.get("user_id")).longValue();
        return owner || "admin".equals(user.get("role"));
    }
}
