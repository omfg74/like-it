package ru.likeit.link;

import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Разбор http(s)-ссылок и поиск одной ссылки в тексте сообщения. */
public final class HttpUrls {

    private static final Pattern ABSOLUTE = Pattern.compile("(?i)^(https?)://([^/\\s]+)(\\S*)$");
    private static final Pattern IN_TEXT = Pattern.compile("(?i)https?://[^\\s<>\"]+");
    private static final int MAX_LOCATION = 2000;

    private HttpUrls() {
    }

    public static List<String> extractUrls(String text) {
        if (text == null || text.isBlank()) return List.of();
        Matcher matcher = IN_TEXT.matcher(text);
        List<String> urls = new ArrayList<>();
        while (matcher.find()) {
            String url = trimTrail(matcher.group());
            if (!url.isBlank()) urls.add(url);
        }
        return List.copyOf(urls);
    }

    public static URI parse(String url) {
        Matcher matcher = ABSOLUTE.matcher(url.trim());
        if (!matcher.matches()) throw new LinkFetchException("Ссылка некорректна");
        String scheme = matcher.group(1).toLowerCase(Locale.ROOT);
        String authority = matcher.group(2);
        if (authority.contains("@")) throw new LinkFetchException("Ссылка некорректна");
        HostPort hostPort = hostPort(authority);
        String path = matcher.group(3) == null ? "" : matcher.group(3);
        String query = null;
        int queryAt = path.indexOf('?');
        if (queryAt >= 0) {
            query = path.substring(queryAt + 1);
            path = path.substring(0, queryAt);
        }
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        if (query != null) {
            int hashQ = query.indexOf('#');
            if (hashQ >= 0) query = query.substring(0, hashQ);
        }
        if (path.isEmpty()) path = "/";
        String asciiHost = hostPort.host().indexOf(':') >= 0 ? hostPort.host() : IDN.toASCII(hostPort.host());
        try {
            return new URI(scheme, null, asciiHost, hostPort.port(), path, query, null);
        } catch (URISyntaxException e) {
            throw new LinkFetchException("Ссылка некорректна");
        }
    }

    public static URI resolve(URI current, String location) {
        if (location == null) throw new LinkFetchException("Сайт переадресовал без адреса");
        String raw = location.trim();
        if (raw.isEmpty() || raw.length() > MAX_LOCATION) {
            throw new LinkFetchException("Сайт переадресовал без адреса");
        }
        if (raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0 || raw.indexOf(' ') >= 0) {
            throw new LinkFetchException("Сайт переадресовал на некорректный адрес");
        }
        URI next;
        try {
            next = current.resolve(raw);
        } catch (IllegalArgumentException e) {
            throw new LinkFetchException("Сайт переадресовал на некорректный адрес");
        }
        return normalize(next);
    }

    public static String domainTitle(String url) {
        Matcher matcher = ABSOLUTE.matcher(url.trim());
        if (!matcher.matches()) throw new LinkFetchException("Ссылка некорректна");
        String name = hostPort(matcher.group(2)).host().toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.startsWith("www.")) name = name.substring("www.".length());
        if (name.isBlank()) throw new LinkFetchException("Ссылка некорректна");
        return name;
    }

    public static int port(URI uri) {
        if (uri.getPort() > 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    public static String requestPath(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();
        if (path.chars().anyMatch(ch -> ch <= ' ' || ch == 0x7f)) {
            throw new LinkFetchException("Ссылка некорректна");
        }
        return path;
    }

    private static URI normalize(URI uri) {
        if (uri.getScheme() == null
                || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))) {
            throw new LinkFetchException("Сайт переадресовал на некорректный адрес");
        }
        if (uri.getUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new LinkFetchException("Сайт переадресовал на некорректный адрес");
        }
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        try {
            return new URI(uri.getScheme().toLowerCase(Locale.ROOT), null,
                    uri.getHost().toLowerCase(Locale.ROOT), uri.getPort(), path, uri.getRawQuery(), null);
        } catch (URISyntaxException e) {
            throw new LinkFetchException("Сайт переадресовал на некорректный адрес");
        }
    }

    private static HostPort hostPort(String authority) {
        if (authority.startsWith("[")) {
            int end = authority.indexOf(']');
            if (end < 0) throw new LinkFetchException("Ссылка некорректна");
            String host = authority.substring(1, end);
            String tail = authority.substring(end + 1);
            int port = -1;
            if (!tail.isEmpty()) {
                if (!tail.startsWith(":")) throw new LinkFetchException("Ссылка некорректна");
                port = parsePort(tail.substring(1));
            }
            return new HostPort(host, port);
        }
        int colon = authority.lastIndexOf(':');
        if (colon >= 0 && authority.indexOf(':') == colon) {
            return new HostPort(authority.substring(0, colon), parsePort(authority.substring(colon + 1)));
        }
        return new HostPort(authority, -1);
    }

    private static int parsePort(String raw) {
        try {
            int port = Integer.parseInt(raw);
            if (port < 1 || port > 65535) throw new LinkFetchException("Ссылка некорректна");
            return port;
        } catch (NumberFormatException e) {
            throw new LinkFetchException("Ссылка некорректна");
        }
    }

    private static String trimTrail(String url) {
        int end = url.length();
        while (end > 0 && ".,);".indexOf(url.charAt(end - 1)) >= 0) end--;
        return url.substring(0, end);
    }

    private record HostPort(String host, int port) {
    }
}
