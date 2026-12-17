package ru.likeit.vision;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * POST {base}/chat/completions без привязки к провайдеру.
 * Редиректы не выполняются: ключ не должен уйти на другой origin.
 */
@Component
public class VisionClient {

    private static final Logger log = LoggerFactory.getLogger(VisionClient.class);

    private final ObjectMapper mapper;
    private final Duration timeout;
    private final HttpClient http;

    public VisionClient(ObjectMapper mapper, @Value("${app.vision.request-timeout:20s}") Duration timeout) {
        this.mapper = mapper;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** Vision-запрос с тестовой картинкой. Успешный список моделей сюда не подходит. */
    public void probe(URI endpoint, String model, String bearer) {
        String body = post(endpoint, model, bearer, VisionImages.PROBE_PNG, "image/png", VisionImages.PROBE_PROMPT);
        if (!acceptedCompletion(body)) {
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Модель не приняла изображение");
        }
    }

    public LabelSuggestion recognize(URI endpoint, String model, String bearer, byte[] image, String mediaType) {
        String body = post(endpoint, model, bearer, image, mediaType, VisionImages.RECOGNIZE_PROMPT);
        return LabelTexts.parse(mapper, body);
    }

    /** OpenAI-совместимый GET {base}/models. Пустой или битый ответ — ошибка, не пустой список. */
    public List<String> listModels(URI endpoint, String bearer) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET();
        if (bearer != null && !bearer.isBlank()) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<String> response = send(endpoint, builder.build());
        int code = response.statusCode();
        log.info("Список моделей: host={} код={}", endpoint.getHost(), code);
        requireOk(code);
        return modelIds(response.body());
    }

    private boolean acceptedCompletion(String body) {
        try {
            JsonNode choices = mapper.readTree(body).path("choices");
            return choices.isArray() && !choices.isEmpty() && choices.get(0).has("message");
        } catch (IOException e) {
            return false;
        }
    }

    private String post(URI endpoint, String model, String bearer, byte[] image, String mediaType, String prompt) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson(model, prompt, image, mediaType)));
        if (bearer != null && !bearer.isBlank()) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<String> response = send(endpoint, builder.build());
        int code = response.statusCode();
        log.info("Распознавание: host={} модель={} код={}", endpoint.getHost(), model, code);
        requireOk(code);
        return response.body();
    }

    private static void requireOk(int code) {
        if (code >= 300 && code < 400) {
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Сервис распознавания ответил перенаправлением");
        }
        if (code < 200 || code >= 300) {
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Сервис распознавания недоступен (код " + code + ")");
        }
    }

    private List<String> modelIds(String body) {
        JsonNode data;
        try {
            data = mapper.readTree(body).get("data");
        } catch (IOException e) {
            throw badModelList();
        }
        if (data == null || !data.isArray()) throw badModelList();
        List<String> ids = new ArrayList<>();
        for (JsonNode item : data) {
            JsonNode id = item.get("id");
            if (id == null || !id.isTextual() || id.asText().isBlank()) throw badModelList();
            ids.add(id.asText());
        }
        return List.copyOf(ids);
    }

    private static VisionFailure badModelList() {
        return new VisionFailure(VisionFailure.Kind.BAD_RESPONSE, "Сервис вернул некорректный список моделей");
    }

    private HttpResponse<String> send(URI endpoint, HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            log.warn("Распознавание не ответило вовремя: host={}", endpoint.getHost());
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Сервис распознавания не ответил вовремя");
        } catch (IOException e) {
            log.warn("Распознавание недоступно: host={}", endpoint.getHost());
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Не удалось подключиться к сервису распознавания");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VisionFailure(VisionFailure.Kind.DOWN, "Распознавание прервано");
        }
    }

    private String requestJson(String model, String prompt, byte[] image, String mediaType) {
        ObjectNode imageUrl = mapper.createObjectNode();
        imageUrl.put("url", "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(image));
        ArrayNode content = mapper.createArrayNode();
        content.add(mapper.createObjectNode().put("type", "text").put("text", prompt));
        content.add(mapper.createObjectNode().put("type", "image_url").set("image_url", imageUrl));
        ObjectNode message = mapper.createObjectNode();
        message.put("role", "user");
        message.set("content", content);
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.set("messages", mapper.createArrayNode().add(message));
        try {
            return mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось собрать запрос распознавания", e);
        }
    }
}
