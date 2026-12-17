package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class SafeHttpTest {

    private final ScriptedHttp net = new ScriptedHttp();

    @Test
    void connectsToTheCheckedAddressAndKeepsTheHostName() {
        net.host("shop.test", "8.8.8.8");
        net.page("shop.test", 80, "/item", ScriptedHttp.ok("text/html", "<html></html>".getBytes()));
        SafeHttp.GetResult result = http().get(URI.create("http://shop.test/item"), 1000);
        assertEquals(1, net.calls.size());
        SafeHttp.RemoteRequest call = net.calls.get(0);
        assertEquals(ScriptedHttp.ip("8.8.8.8"), call.address());
        assertEquals("shop.test", call.hostname());
        assertEquals(false, call.https());
        assertEquals("/item", call.pathAndQuery());
        assertEquals(Duration.ofSeconds(5), call.connectTimeout());
        assertEquals(Duration.ofSeconds(10), call.readTimeout());
        assertEquals("http://shop.test/item", result.url().toString());
    }

    @Test
    void blocksPrivatePageAddressBeforeConnect() {
        net.host("shop.test", "10.1.2.3");
        net.page("shop.test", 80, "/", ScriptedHttp.ok("text/html", "secret".getBytes()));
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http().get(URI.create("http://shop.test/"), 1000));
        assertTrue(ex.getMessage().contains("не является публичным"));
        assertTrue(net.calls.isEmpty());
    }

    @Test
    void blocksLiteralLoopbackMetadataAndLocalhostName() {
        assertBlocked("http://127.0.0.1/admin");
        assertBlocked("http://169.254.169.254/latest");
        assertBlocked("http://localhost/x");
        assertBlocked("http://2130706433/");
        assertTrue(net.calls.isEmpty());
    }

    @Test
    void blocksRedirectToPrivateAddress() {
        net.host("shop.test", "8.8.8.8");
        net.page("shop.test", 80, "/go", ScriptedHttp.redirect("http://10.0.0.5/hidden"));
        net.page("10.0.0.5", 80, "/hidden", ScriptedHttp.ok("text/html", "no".getBytes()));
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http().get(URI.create("http://shop.test/go"), 1000));
        assertTrue(ex.getMessage().contains("не является публичным"));
        assertEquals(1, net.calls.size());
        assertEquals("/go", net.calls.get(0).pathAndQuery());
    }

    @Test
    void blocksRedirectWhenDnsOfTheNextHostIsPrivate() {
        net.host("shop.test", "1.1.1.1");
        net.host("intranet.test", "192.168.0.5");
        net.page("shop.test", 80, "/", ScriptedHttp.redirect("https://intranet.test/a"));
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http().get(URI.create("http://shop.test/"), 1000));
        assertTrue(ex.getMessage().contains("не является публичным"));
        assertEquals(1, net.calls.size());
    }

    @Test
    void followsRelativeRedirectAndStopsAfterTheLimit() {
        net.host("shop.test", "8.8.8.8");
        net.page("shop.test", 80, "/go", ScriptedHttp.redirect("/item/1"));
        net.page("shop.test", 80, "/item/1", ScriptedHttp.ok("text/html", "ok".getBytes()));
        SafeHttp.GetResult result = http().get(URI.create("http://shop.test/go"), 1000);
        assertEquals("/item/1", result.url().getRawPath());
        assertEquals(List.of("/go", "/item/1"), net.calls.stream().map(SafeHttp.RemoteRequest::pathAndQuery).toList());

        net.calls.clear();
        for (int i = 0; i <= SafeHttp.MAX_REDIRECTS; i++) {
            net.page("shop.test", 80, "/r" + i, ScriptedHttp.redirect("/r" + (i + 1)));
        }
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http().get(URI.create("http://shop.test/r0"), 1000));
        assertTrue(ex.getMessage().contains("переадрес"));
        assertEquals(SafeHttp.MAX_REDIRECTS + 1, net.calls.size());
    }

    @Test
    void rejectsMixedDnsAndDoesNotSendSessionHeaders() {
        net.dns.put("shop.test", List.of(ScriptedHttp.ip("8.8.8.8"), ScriptedHttp.ip("10.0.0.1")));
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http().get(URI.create("http://shop.test/"), 100));
        assertTrue(ex.getMessage().contains("не является публичным"));
        assertTrue(net.calls.isEmpty());
        String head = new String(SocketExchange.requestHead(new SafeHttp.RemoteRequest(
                ScriptedHttp.ip("8.8.8.8"), "shop.test", 80, false, "/", 10,
                Duration.ofSeconds(5), Duration.ofSeconds(10))));
        String lower = head.toLowerCase();
        assertTrue(lower.contains("host: shop.test"));
        assertTrue(!lower.contains("cookie"));
        assertTrue(!lower.contains("authorization"));
    }

    @Test
    void limitsParallelFetches() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SafeHttp.Exchange blocking = request -> {
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) throw new IOException("hold");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return ScriptedHttp.ok("text/plain", "ok".getBytes());
        };
        SafeHttp http = new SafeHttp(host -> List.of(ScriptedHttp.ip("8.8.8.8")), blocking,
                new Semaphore(1), Duration.ofMillis(200));
        AtomicReference<Throwable> background = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                http.get(URI.create("http://shop.test/a"), 100);
            } catch (Throwable e) {
                background.set(e);
            }
        });
        thread.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        LinkFetchException ex = assertThrows(LinkFetchException.class,
                () -> http.get(URI.create("http://shop.test/b"), 100));
        release.countDown();
        thread.join(3000);
        assertTrue(ex.getMessage().contains("одновременн"));
        if (background.get() != null) throw new AssertionError(background.get());
    }

    private void assertBlocked(String url) {
        LinkFetchException ex = assertThrows(LinkFetchException.class, () -> http().get(URI.create(url), 100));
        assertTrue(ex.getMessage().contains("не является публичным"), url);
    }

    private SafeHttp http() {
        return new SafeHttp(net, net);
    }
}
