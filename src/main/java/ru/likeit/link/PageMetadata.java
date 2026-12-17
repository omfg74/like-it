package ru.likeit.link;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/** Название, описание и адрес фото: Product из JSON-LD, затем Open Graph, Twitter и обычные метаданные. */
public final class PageMetadata {

    public static final int TITLE_MAX = 200;
    public static final int DESCRIPTION_MAX = 500;

    private static final ObjectMapper JSON = new ObjectMapper();

    private PageMetadata() {
    }

    public record Extracted(String title, String description, String imageUrl, String imageProblem) {
    }

    public static Extracted parse(byte[] html, URI base) {
        Document doc;
        try {
            doc = Jsoup.parse(new ByteArrayInputStream(html), null, base.toString());
        } catch (IOException e) {
            throw new LinkFetchException("Не удалось прочитать страницу");
        }
        JsonNode product = firstProduct(doc);
        String title = product == null ? "" : text(product.get("name"));
        String description = product == null ? "" : plain(text(product.get("description")));
        String image = product == null ? "" : imageOf(product.get("image"));
        title = first(title, meta(doc, "property", "og:title"));
        description = first(description, plain(meta(doc, "property", "og:description")));
        image = first(image, meta(doc, "property", "og:image"), meta(doc, "property", "og:image:url"),
                meta(doc, "property", "og:image:secure_url"));
        title = first(title, meta(doc, "name", "twitter:title"), meta(doc, "property", "twitter:title"));
        description = first(description, plain(meta(doc, "name", "twitter:description")),
                plain(meta(doc, "property", "twitter:description")));
        image = first(image, meta(doc, "name", "twitter:image"), meta(doc, "property", "twitter:image"),
                meta(doc, "name", "twitter:image:src"), meta(doc, "property", "twitter:image:src"));
        title = first(title, doc.title());
        description = first(description, plain(meta(doc, "name", "description")));
        image = first(image, linkRel(doc, "image_src"));
        ResolvedImage resolved = resolveImage(base, image);
        return new Extracted(clean(title, TITLE_MAX), clean(description, DESCRIPTION_MAX),
                resolved.url(), resolved.problem());
    }

    private static JsonNode firstProduct(Document doc) {
        for (Element script : doc.select("script")) {
            String type = script.attr("type");
            if (!type.toLowerCase(Locale.ROOT).startsWith("application/ld+json")) continue;
            String raw = script.data();
            if (raw.isBlank()) continue;
            try {
                JsonNode product = findProduct(JSON.readTree(raw));
                if (product != null) return product;
            } catch (IOException e) {
                // Этот блок не JSON. Следующий источник — другой script или мета-теги.
            }
        }
        return null;
    }

    private static JsonNode findProduct(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isArray()) {
            for (JsonNode child : node) {
                JsonNode found = findProduct(child);
                if (found != null) return found;
            }
            return null;
        }
        if (!node.isObject()) return null;
        if (isProduct(node.get("@type"))) return node;
        for (var field : node.properties()) {
            if (!field.getValue().isContainerNode()) continue;
            JsonNode found = findProduct(field.getValue());
            if (found != null) return found;
        }
        return null;
    }

    private static boolean isProduct(JsonNode type) {
        if (type == null || type.isNull()) return false;
        if (type.isTextual()) return productName(type.asText());
        if (!type.isArray()) return false;
        for (JsonNode item : type) {
            if (item.isTextual() && productName(item.asText())) return true;
        }
        return false;
    }

    private static boolean productName(String value) {
        String local = value.trim();
        if (local.endsWith("/")) local = local.substring(0, local.length() - 1);
        int slash = local.lastIndexOf('/');
        if (slash >= 0) local = local.substring(slash + 1);
        return "Product".equals(local);
    }

    private static String imageOf(JsonNode image) {
        if (image == null || image.isNull()) return "";
        if (image.isTextual()) return image.asText();
        if (image.isArray()) {
            for (JsonNode item : image) {
                String url = imageOf(item);
                if (!url.isBlank()) return url;
            }
            return "";
        }
        if (!image.isObject()) return "";
        String url = text(image.get("url"));
        if (!url.isBlank()) return url;
        return text(image.get("contentUrl"));
    }

    private static String text(JsonNode node) {
        if (node == null || !node.isTextual()) return "";
        return node.asText();
    }

    private static String meta(Document doc, String attr, String key) {
        for (Element meta : doc.select("meta")) {
            if (key.equalsIgnoreCase(meta.attr(attr))) return meta.attr("content");
        }
        return "";
    }

    private static String linkRel(Document doc, String rel) {
        for (Element link : doc.select("link")) {
            if (rel.equalsIgnoreCase(link.attr("rel"))) return link.attr("href");
        }
        return "";
    }

    private static String plain(String value) {
        if (value.isBlank() || value.indexOf('<') < 0) return value;
        return Jsoup.parse(value).text();
    }

    private static String first(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private static String clean(String raw, int max) {
        String collapsed = raw.replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= max) return collapsed;
        return collapsed.substring(0, max).trim();
    }

    private static ResolvedImage resolveImage(URI base, String raw) {
        if (raw == null || raw.isBlank()) return new ResolvedImage("", "");
        String trimmed = raw.trim();
        URI resolved;
        try {
            resolved = base.resolve(trimmed);
        } catch (IllegalArgumentException e) {
            return new ResolvedImage("", "Адрес фото не является http(s)");
        }
        String scheme = resolved.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return new ResolvedImage("", "Адрес фото не является http(s)");
        }
        if (resolved.getHost() == null || resolved.getHost().isBlank()) {
            return new ResolvedImage("", "Адрес фото не является http(s)");
        }
        return new ResolvedImage(resolved.toString(), "");
    }

    private record ResolvedImage(String url, String problem) {
    }
}
