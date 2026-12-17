package ru.likeit.vision;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import ru.likeit.data.Store;
import ru.likeit.web.ApiException;

/**
 * Настройки, кэш доступности и вызов модели.
 * Кэш общий на процесс: открытие карточки не ходит к провайдеру, пока результат свежий.
 */
@Component
public class VisionService {

    private static final Duration FORCE_DEBOUNCE = Duration.ofSeconds(1);

    private final Store store;
    private final VisionClient client;
    private final String apiKey;
    private final String apiOrigin;
    private final Duration successTtl;
    private final Duration failureTtl;

    private final Object monitor = new Object();
    private int generation;
    private boolean probing;
    private boolean cachedKnown;
    private boolean cachedAvailable;
    private String cachedFingerprint = "";
    private String cachedReason = "";
    private long cachedAt;

    public VisionService(Store store,
                         VisionClient client,
                         @Value("${app.vision.api-key:}") String apiKey,
                         @Value("${app.vision.api-origin:}") String apiOrigin,
                         @Value("${app.vision.success-ttl:5m}") Duration successTtl,
                         @Value("${app.vision.failure-ttl:30s}") Duration failureTtl) {
        this.store = store;
        this.client = client;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.apiOrigin = apiOrigin == null ? "" : apiOrigin.trim();
        this.successTtl = successTtl;
        this.failureTtl = failureTtl;
    }

    public Map<String, Object> adminView() {
        Settings settings = read();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", settings.enabled());
        out.put("base_url", settings.baseUrl());
        out.put("model", settings.model());
        out.put("key_configured", !apiKey.isBlank());
        out.put("key_applies", keyApplies(settings));
        return out;
    }

    public Map<String, Object> save(boolean enabled, String baseUrl, String model) {
        store.saveVisionSettings(enabled, VisionEndpoint.normalizeBaseUrl(baseUrl), normalizeModel(model));
        synchronized (monitor) {
            generation++;
            cachedKnown = false;
            cachedAvailable = false;
            cachedFingerprint = "";
            cachedReason = "";
        }
        return adminView();
    }

    /**
     * GET {base}/models по сохранённому URL. Модель и включённость не нужны.
     * Кэш доступности не меняется: список не доказывает, что модель принимает изображения.
     */
    public Map<String, Object> listModels() {
        Settings settings = read();
        if (settings.baseUrl().isBlank()) {
            throw new ApiException(400, "Укажите базовый URL API");
        }
        URI endpoint = VisionEndpoint.models(settings.baseUrl());
        String bearer = VisionEndpoint.bearer(apiKey, apiOrigin, endpoint);
        try {
            List<String> ids = client.listModels(endpoint, bearer);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("models", ids);
            return out;
        } catch (VisionFailure failure) {
            throw new ApiException(502, failure.getMessage());
        }
    }

    /** force — кнопка «Проверить подключение». Обычный статус берёт свежий кэш. */
    public Map<String, Object> status(boolean force) {
        Settings settings = read();
        if (!settings.enabled()) {
            return statusMap(false, false, false, "Распознавание выключено", "");
        }
        if (!settings.configured()) {
            return statusMap(true, false, false, "Распознавание не настроено", "");
        }
        Prepared call;
        try {
            call = prepare(settings);
        } catch (ApiException e) {
            return statusMap(true, false, false, "Распознавание не настроено", "");
        }
        Cached cached = waitOrStart(force, call.fingerprint());
        if (cached != null) {
            return statusMap(true, true, cached.available(), cached.reason(), call.service());
        }
        int gen = currentGeneration();
        try {
            client.probe(call.endpoint(), call.model(), call.bearer());
            remember(gen, call.fingerprint(), true, "");
            return statusMap(true, true, true, "", call.service());
        } catch (VisionFailure e) {
            String reason = e.kind() == VisionFailure.Kind.DOWN ? e.getMessage() : "Модель не приняла изображение";
            remember(gen, call.fingerprint(), false, reason);
            return statusMap(true, true, false, reason, call.service());
        } finally {
            finishProbe();
        }
    }

    public LabelSuggestion recognize(byte[] image, String mediaType) {
        Settings settings = read();
        if (!settings.enabled()) throw new ApiException(409, "Распознавание выключено");
        if (!settings.configured()) throw new ApiException(409, "Распознавание не настроено");
        Prepared call = prepare(settings);
        int gen = currentGeneration();
        try {
            LabelSuggestion suggestion = client.recognize(
                    call.endpoint(), call.model(), call.bearer(), image, mediaType);
            remember(gen, call.fingerprint(), true, "");
            return suggestion;
        } catch (VisionFailure e) {
            if (e.kind() == VisionFailure.Kind.DOWN) {
                remember(gen, call.fingerprint(), false, e.getMessage());
                throw new ApiException(502, e.getMessage());
            }
            remember(gen, call.fingerprint(), true, "");
            throw new ApiException(502, "Модель вернула некорректный ответ");
        }
    }

    private boolean keyApplies(Settings settings) {
        if (apiKey.isBlank() || settings.baseUrl().isBlank()) return false;
        try {
            return VisionEndpoint.bearer(apiKey, apiOrigin, VisionEndpoint.models(settings.baseUrl())) != null;
        } catch (ApiException e) {
            return false;
        }
    }

    private Prepared prepare(Settings settings) {
        URI endpoint = VisionEndpoint.chatCompletions(settings.baseUrl());
        String bearer = VisionEndpoint.bearer(apiKey, apiOrigin, endpoint);
        return new Prepared(endpoint, settings.model(), bearer, VisionEndpoint.origin(endpoint),
                settings.fingerprint(bearer != null));
    }

    private Settings read() {
        Map<String, Object> row = store.visionSettings();
        Object enabled = row.get("enabled");
        Object baseUrl = row.get("base_url");
        Object model = row.get("model");
        if (!(enabled instanceof Number) || !(baseUrl instanceof String) || !(model instanceof String)) {
            throw new IllegalStateException("Настройки распознавания в базе повреждены");
        }
        return new Settings(((Number) enabled).intValue() != 0, (String) baseUrl, (String) model);
    }

    private static String normalizeModel(String model) {
        String value = model == null ? "" : model.trim();
        if (value.isEmpty()) return "";
        if (value.length() > 200 || value.chars().anyMatch(Character::isWhitespace)) {
            throw new ApiException(400, "Укажите ID модели без пробелов, до 200 символов");
        }
        return value;
    }

    private Cached waitOrStart(boolean force, String fingerprint) {
        synchronized (monitor) {
            Cached fresh = freshCache(force, fingerprint);
            if (fresh != null) return fresh;
            while (probing) {
                try {
                    monitor.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ApiException(500, "Не удалось получить статус распознавания");
                }
                fresh = freshCache(force, fingerprint);
                if (fresh != null) return fresh;
            }
            probing = true;
            return null;
        }
    }

    private Cached freshCache(boolean force, String fingerprint) {
        if (!cachedKnown || !fingerprint.equals(cachedFingerprint)) return null;
        long age = System.currentTimeMillis() - cachedAt;
        if (force) {
            return age < FORCE_DEBOUNCE.toMillis() ? new Cached(cachedAvailable, cachedReason) : null;
        }
        long ttl = cachedAvailable ? successTtl.toMillis() : failureTtl.toMillis();
        return age < ttl ? new Cached(cachedAvailable, cachedReason) : null;
    }

    private void remember(int gen, String fingerprint, boolean available, String reason) {
        synchronized (monitor) {
            if (gen != generation) return;
            cachedKnown = true;
            cachedAvailable = available;
            cachedFingerprint = fingerprint;
            cachedReason = reason == null ? "" : reason;
            cachedAt = System.currentTimeMillis();
        }
    }

    private int currentGeneration() {
        synchronized (monitor) {
            return generation;
        }
    }

    private void finishProbe() {
        synchronized (monitor) {
            probing = false;
            monitor.notifyAll();
        }
    }

    private static Map<String, Object> statusMap(boolean enabled, boolean configured, boolean available,
                                                 String reason, String service) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("configured", configured);
        out.put("available", available);
        out.put("reason", reason);
        out.put("service", service);
        return out;
    }

    private record Settings(boolean enabled, String baseUrl, String model) {
        boolean configured() {
            return !baseUrl.isBlank() && !model.isBlank();
        }

        String fingerprint(boolean keySent) {
            return enabled + "\n" + baseUrl + "\n" + model + "\n" + keySent;
        }
    }

    private record Prepared(URI endpoint, String model, String bearer, String service, String fingerprint) {
    }

    private record Cached(boolean available, String reason) {
    }
}
