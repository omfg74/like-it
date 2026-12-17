package ru.likeit.link;

import java.net.URI;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import ru.likeit.data.Uploads;
import ru.likeit.web.ApiException;
import ru.likeit.web.HttpLinks;

/** Скачивает страницу и одно фото. В хранилище карточек ничего не пишет. */
@Service
public class LinkPreviewService implements LinkMetadata {

    private static final Logger log = LoggerFactory.getLogger(LinkPreviewService.class);

    private final SafeHttp http;

    public LinkPreviewService(SafeHttp http) {
        this.http = http;
    }

    public LinkPreview preview(String raw) {
        if (raw == null || raw.isBlank()) throw new ApiException(400, "Укажите ссылку");
        String url = HttpLinks.require(raw);
        try {
            LinkPreview preview = read(url, HttpUrls.parse(url));
            log.info("Импорт host={} fetched={} image={}", HttpUrls.parse(url).getHost(), true, preview.imageStatus());
            return preview;
        } catch (LinkFetchException e) {
            log.info("Импорт не удался: {}", e.getMessage());
            return LinkPreview.failed(url, e.getMessage());
        }
    }

    @Override
    public LinkPreview load(String url) {
        return preview(url);
    }

    private LinkPreview read(String originalUrl, URI uri) {
        SafeHttp.GetResult page = http.get(uri, SafeHttp.MAX_HTML_BYTES);
        if (isImage(page)) {
            LinkPreview.ImagePart image = page.truncated()
                    ? LinkPreview.ImagePart.rejected("Изображение слишком большое")
                    : imageFrom(page.body());
            return LinkPreview.page(originalUrl, "", "", image);
        }
        PageMetadata.Extracted meta = PageMetadata.parse(page.body(), page.url());
        LinkPreview.ImagePart image = meta.imageProblem().isBlank()
                ? loadImage(meta.imageUrl())
                : LinkPreview.ImagePart.unavailable(meta.imageProblem());
        return LinkPreview.page(originalUrl, meta.title(), meta.description(), image);
    }

    private LinkPreview.ImagePart loadImage(String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) return LinkPreview.ImagePart.absent();
        try {
            SafeHttp.GetResult got = http.get(HttpUrls.parse(imageUrl), Uploads.MAX_IMAGE_BYTES);
            if (got.truncated()) return LinkPreview.ImagePart.rejected("Изображение слишком большое");
            return imageFrom(got.body());
        } catch (LinkFetchException e) {
            return LinkPreview.ImagePart.unavailable(e.getMessage());
        }
    }

    private static LinkPreview.ImagePart imageFrom(byte[] data) {
        if (data.length > Uploads.MAX_IMAGE_BYTES) {
            return LinkPreview.ImagePart.rejected("Изображение слишком большое");
        }
        String ext = Uploads.imageExtension(data);
        if (ext == null) return LinkPreview.ImagePart.rejected("Файл не похож на изображение");
        return LinkPreview.ImagePart.present(data, ext);
    }

    private static boolean isImage(SafeHttp.GetResult page) {
        String type = page.contentType() == null ? "" : page.contentType().toLowerCase(Locale.ROOT);
        int semi = type.indexOf(';');
        if (semi >= 0) type = type.substring(0, semi).trim();
        if (type.startsWith("text/html") || type.startsWith("application/xhtml")) return false;
        if (type.startsWith("image/")) return true;
        return Uploads.imageExtension(page.body()) != null;
    }
}
