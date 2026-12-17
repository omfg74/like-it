package ru.likeit.link;

import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLHandshakeException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * GET по публичному HTTP(S). DNS проверяется до соединения, сокет открывается
 * на уже проверенный адрес, а TLS сверяет исходное имя хоста. Cookie и заголовки
 * сессии не отправляются и не сохраняются.
 */
@Component
public class SafeHttp {

    static final Logger log = LoggerFactory.getLogger(SafeHttp.class);

    public static final int MAX_REDIRECTS = 5;
    public static final int MAX_CONCURRENCY = 4;
    public static final int MAX_HTML_BYTES = 1024 * 1024;
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(20);
    public static final Duration ACQUIRE_TIMEOUT = Duration.ofSeconds(5);

    private final Lookup lookup;
    private final Exchange exchange;
    private final Semaphore permits;
    private final Duration acquireTimeout;

    @Autowired
    public SafeHttp(Lookup lookup, Exchange exchange) {
        this(lookup, exchange, new Semaphore(MAX_CONCURRENCY), ACQUIRE_TIMEOUT);
    }

    SafeHttp(Lookup lookup, Exchange exchange, Semaphore permits, Duration acquireTimeout) {
        this.lookup = lookup;
        this.exchange = exchange;
        this.permits = permits;
        this.acquireTimeout = acquireTimeout;
    }

    public GetResult get(URI start, int maxBytes) {
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LinkFetchException("Загрузка прервана");
        }
        if (!acquired) throw new LinkFetchException("Слишком много одновременных загрузок");
        try {
            return fetch(start, maxBytes, Instant.now().plus(TOTAL_TIMEOUT));
        } finally {
            permits.release();
        }
    }

    private GetResult fetch(URI start, int maxBytes, Instant deadline) {
        URI current = HttpUrls.resolve(start, start.toString());
        Set<String> seen = new HashSet<>();
        for (int hop = 0; ; hop++) {
            if (Instant.now().isAfter(deadline)) throw new LinkFetchException("Сайт не ответил вовремя");
            String hopKey = current.getScheme() + "://" + current.getHost() + ":" + HttpUrls.port(current)
                    + HttpUrls.requestPath(current);
            if (!seen.add(hopKey)) throw new LinkFetchException("Слишком много переадресаций");
            RemoteRequest request = pin(current, maxBytes);
            Response response = send(request);
            if (isRedirect(response.status())) {
                if (hop == MAX_REDIRECTS) throw new LinkFetchException("Слишком много переадресаций");
                current = HttpUrls.resolve(current, response.location());
                continue;
            }
            if (response.status() < 200 || response.status() >= 300) {
                throw new LinkFetchException("Сайт ответил ошибкой " + response.status());
            }
            byte[] body = response.body() == null ? new byte[0] : response.body();
            return new GetResult(current, response.contentType(), body, response.truncated());
        }
    }

    private Response send(RemoteRequest request) {
        try {
            return exchange.send(request);
        } catch (SSLHandshakeException e) {
            log.warn("TLS {} не сошёлся", request.hostname());
            throw new LinkFetchException("Не удалось проверить сертификат сайта");
        } catch (SocketTimeoutException e) {
            throw new LinkFetchException("Сайт не ответил вовремя");
        } catch (IOException e) {
            log.warn("Загрузка {} не удалась: {}", request.hostname(), e.getClass().getSimpleName());
            if ("Сжатие ответа не поддерживается".equals(e.getMessage())) {
                throw new LinkFetchException("Сайт прислал ответ в неподдерживаемом сжатии");
            }
            throw new LinkFetchException("Не удалось прочитать ответ сайта");
        }
    }

    private RemoteRequest pin(URI uri, int maxBytes) {
        String host = uri.getHost();
        if (PublicAddresses.isBlockedName(host)) {
            throw new LinkFetchException("Адрес не является публичным");
        }
        List<InetAddress> addresses = destinations(host);
        if (addresses.isEmpty()) throw new LinkFetchException("Не удалось найти адрес сайта");
        for (InetAddress address : addresses) {
            if (!PublicAddresses.isPublic(address)) {
                throw new LinkFetchException("Адрес не является публичным");
            }
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String wireHost = host.indexOf(':') >= 0 ? host : IDN.toASCII(host);
        return new RemoteRequest(addresses.get(0), wireHost, HttpUrls.port(uri), https,
                HttpUrls.requestPath(uri), maxBytes, CONNECT_TIMEOUT, READ_TIMEOUT);
    }

    private List<InetAddress> destinations(String host) {
        Optional<InetAddress> literal = PublicAddresses.literal(host);
        if (literal.isPresent()) return List.of(literal.get());
        try {
            List<InetAddress> found = lookup.resolve(IDN.toASCII(host));
            if (found == null || found.isEmpty()) throw new LinkFetchException("Не удалось найти адрес сайта");
            return found;
        } catch (UnknownHostException e) {
            throw new LinkFetchException("Не удалось найти адрес сайта");
        } catch (IOException e) {
            log.warn("DNS {} не ответил: {}", host, e.getClass().getSimpleName());
            throw new LinkFetchException("Не удалось найти адрес сайта");
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    public interface Lookup {
        List<InetAddress> resolve(String hostname) throws IOException;
    }

    public interface Exchange {
        Response send(RemoteRequest request) throws IOException;
    }

    public record RemoteRequest(
            InetAddress address,
            String hostname,
            int port,
            boolean https,
            String pathAndQuery,
            int maxBytes,
            Duration connectTimeout,
            Duration readTimeout) {
    }

    public record Response(int status, String location, String contentType, byte[] body, boolean truncated) {
    }

    public record GetResult(URI url, String contentType, byte[] body, boolean truncated) {
    }
}
