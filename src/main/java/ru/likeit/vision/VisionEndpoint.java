package ru.likeit.vision;

import java.net.URI;
import java.util.Locale;

import ru.likeit.web.ApiException;

/** Базовый URL OpenAI-совместимого API и origin, на который можно отправить ключ. */
public final class VisionEndpoint {

    private VisionEndpoint() {
    }

    public static String normalizeBaseUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.length() > 500) {
            throw new ApiException(400, "Базовый URL распознавания слишком длинный");
        }
        URI uri = parse(trimmed);
        String scheme = schemeOf(uri);
        if (uri.getUserInfo() != null) {
            throw new ApiException(400, "В базовом URL не должно быть логина и пароля");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new ApiException(400, "Базовый URL не должен содержать параметры и якорь");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (path.contains("..")) {
            throw new ApiException(400, "Базовый URL распознавания некорректен");
        }
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        if ("/".equals(path)) path = "";
        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        return scheme + "://" + hostOf(uri) + port + path;
    }

    public static URI chatCompletions(String baseUrl) {
        return resolve(baseUrl, "chat/completions", "Распознавание не настроено");
    }

    /** GET {base}/models. Пустой базовый URL — ошибка, а не пустой список. */
    public static URI models(String baseUrl) {
        return resolve(baseUrl, "models", "Укажите базовый URL API");
    }

    private static URI resolve(String baseUrl, String relative, String emptyMessage) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.isEmpty()) {
            throw new ApiException(400, emptyMessage);
        }
        try {
            return URI.create(normalized + "/").resolve(relative);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "Базовый URL распознавания некорректен");
        }
    }

    /** scheme://host:port. Пустая строка, если адрес нельзя разобрать. Путь отбрасывается. */
    public static String origin(String url) {
        if (url == null || url.isBlank()) return "";
        try {
            return origin(URI.create(url.trim()));
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    public static String origin(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()) return "";
        if (uri.getUserInfo() != null) return "";
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return "";
        int port = uri.getPort();
        if (port == -1) port = scheme.equals("https") ? 443 : 80;
        return scheme + "://" + hostOf(uri) + ":" + port;
    }

    /**
     * Ключ только если origin запроса совпал с явно заданным.
     * Иначе null: запрос уходит без Authorization.
     */
    public static String bearer(String apiKey, String allowedOrigin, URI requestUri) {
        if (apiKey == null || apiKey.isBlank()) return null;
        String allowed = origin(allowedOrigin);
        if (allowed.isEmpty()) return null;
        if (!allowed.equals(origin(requestUri))) return null;
        return apiKey.trim();
    }

    private static URI parse(String raw) {
        try {
            URI uri = URI.create(raw);
            if (!uri.isAbsolute() || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ApiException(400, "Базовый URL должен быть адресом http или https");
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "Базовый URL должен быть адресом http или https");
        }
    }

    private static String schemeOf(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ApiException(400, "Базовый URL должен быть адресом http или https");
        }
        return scheme;
    }

    private static String hostOf(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.contains(":") ? "[" + host + "]" : host;
    }
}
