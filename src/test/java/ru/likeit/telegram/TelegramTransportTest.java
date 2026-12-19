package ru.likeit.telegram;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;

class TelegramTransportTest {
    private static final long TELEGRAM_ID = 501;
    private static final byte[] PHOTO = {1, 2, 3};
    private static final String API = "/botunit-test";
    private static final String FILE = "/file/botunit-test/photos/a.jpg";
    private static final String WEB_URL = "https://shop.example/tea";

    private final Store store = mock(Store.class);
    private final LinkInbox links = mock(LinkInbox.class);
    private final PhotoInbox photos = mock(PhotoInbox.class);
    private HttpServer server;
    private ExecutorService executor;
    private TelegramBot bot;

    @BeforeEach
    void startLocalServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
    }

    @AfterEach
    void stopLocalServer() {
        if (bot != null) bot.stop();
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void stalledPhotoBodyReleasesCallerBeforeServerFinishesAndNextPhotoCanProceed() throws Exception {
        fileInfo();
        bot = bot(Duration.ofMillis(1500));
        CountDownLatch prefixSent = new CountDownLatch(1);
        CountDownLatch finishBody = new CountDownLatch(1);
        AtomicInteger files = new AtomicInteger();
        server.createContext(FILE, exchange -> {
            if (files.incrementAndGet() != 1) {
                respond(exchange, PHOTO);
                return;
            }
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(PHOTO);
                exchange.getResponseBody().flush();
                prefixSent.countDown();
                awaitRelease(finishBody);
            }
        });

        try {
            var first = executor.submit(() -> bot.downloadPhoto("stalled"));
            assertTrue(prefixSent.await(4, TimeUnit.SECONDS), "server must start the photo response");
            assertNull(first.get(4, TimeUnit.SECONDS), "the file must time out without EOF");
            assertEquals(1, finishBody.getCount(), "server did not finish the first download");
            assertArrayEquals(PHOTO, bot.downloadPhoto("next"));
        } finally {
            finishBody.countDown();
        }
    }

    @Test
    void oversizedChunkedPhotoIsRejectedWithoutWaitingForEofOrDeadline() throws Exception {
        fileInfo();
        bot = bot(Duration.ofSeconds(15));
        CountDownLatch prefixSent = new CountDownLatch(1);
        CountDownLatch finishBody = new CountDownLatch(1);
        server.createContext(FILE, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                byte[] chunk = new byte[64 * 1024];
                exchange.getResponseBody().write(chunk);
                exchange.getResponseBody().flush();
                prefixSent.countDown();
                for (int sent = chunk.length; sent <= Uploads.MAX_IMAGE_BYTES; sent += chunk.length) {
                    exchange.getResponseBody().write(chunk);
                }
                exchange.getResponseBody().flush();
                awaitRelease(finishBody);
            }
        });

        try {
            var result = executor.submit(() -> bot.downloadPhoto("oversized"));
            assertTrue(prefixSent.await(4, TimeUnit.SECONDS), "server must start the photo response");
            assertNull(result.get(5, TimeUnit.SECONDS), "byte limit must fail before the 15-second deadline");
            assertEquals(1, finishBody.getCount(), "server did not finish the oversized download");
        } finally {
            finishBody.countDown();
        }
    }

    @Test
    void forwardsTextAndCaptionEntitiesToLinkInboxAndKeepsLiteralLinks() {
        fileInfo();
        server.createContext(FILE, exchange -> respond(exchange, PHOTO));
        server.createContext(API + "/sendMessage", exchange -> json(exchange, "{\"ok\":true,\"result\":{}}"));
        bot = bot(Duration.ofSeconds(5));
        when(store.activeUserByTelegram(TELEGRAM_ID)).thenReturn(Map.of("id", 1));
        when(photos.awaitingTitle(TELEGRAM_ID, TELEGRAM_ID)).thenReturn(true);
        when(links.acceptText(TELEGRAM_ID, WEB_URL)).thenReturn(LinkInbox.Outcome.notice("text"));
        when(links.acceptText(TELEGRAM_ID, "https://other.example/tea")).thenReturn(LinkInbox.Outcome.notice("plain"));
        when(links.acceptPhoto(TELEGRAM_ID, WEB_URL, PHOTO)).thenReturn(LinkInbox.Outcome.notice("caption"));

        bot.acceptUpdate(message(1, Map.of("text", " 🫖Чай ", "entities", List.of(textLink(1, 5, WEB_URL)))));
        bot.acceptUpdate(message(2, Map.of("text", "Попробуйте https://other.example/tea.")));
        bot.acceptUpdate(message(3, Map.of(
                "caption", "  🫖 Купить чай",
                "caption_entities", List.of(textLink(5, 6, WEB_URL)),
                "photo", List.of(Map.of("file_id", "photo")))));

        verify(links).acceptText(TELEGRAM_ID, WEB_URL);
        verify(links).acceptText(TELEGRAM_ID, "https://other.example/tea");
        verify(links).acceptPhoto(TELEGRAM_ID, WEB_URL, PHOTO);
    }

    @Test
    void refusesMixedLiteralAndHiddenLinksThenGivesRegistrationDialoguePriority() {
        server.createContext(API + "/sendMessage", exchange -> json(exchange, "{\"ok\":true,\"result\":{}}"));
        bot = bot(Duration.ofSeconds(5));
        when(store.activeUserByTelegram(TELEGRAM_ID)).thenReturn(Map.of("id", 1));
        bot.acceptUpdate(message(1, Map.of(
                "text", "Чай https://other.example/tea",
                "entities", List.of(textLink(0, 3, WEB_URL)))));

        when(store.activeUserByTelegram(TELEGRAM_ID)).thenReturn(null);
        when(store.userByUsername("login")).thenReturn(null);
        bot.acceptUpdate(message(2, Map.of("text", "/start")));
        bot.acceptUpdate(message(3, Map.of("text", "login", "entities", List.of(textLink(0, 5, WEB_URL)))));

        verifyNoInteractions(links);
        verify(store).userByUsername("login");
        assertEquals(List.of(WEB_URL), TelegramRoutes.linkTargets(WEB_URL, List.of(textLink(0, WEB_URL.length(), WEB_URL))));
    }

    @Test
    void explicitDraftCommandRepeatsSameKeyboardAfterFailedSendWithoutDownloadingAgain() {
        fileInfo();
        AtomicInteger downloads = new AtomicInteger();
        server.createContext(FILE, exchange -> {
            downloads.incrementAndGet();
            respond(exchange, PHOTO);
        });
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> sent = new CopyOnWriteArrayList<>();
        server.createContext(API + "/sendMessage", exchange -> {
            sent.add(mapper.readTree(exchange.getRequestBody()));
            json(exchange, sent.size() == 1
                    ? "{\"ok\":false,\"description\":\"send failed\"}" : "{\"ok\":true,\"result\":{}}");
        });
        bot = bot(Duration.ofSeconds(5));
        when(store.activeUserByTelegram(TELEGRAM_ID)).thenReturn(Map.of("id", 1));
        when(store.activeUserByTelegram(TELEGRAM_ID + 1)).thenReturn(null);
        var prompt = PhotoInbox.Outcome.prompt("Чай", List.of(List.of(new PhotoInbox.Button("Сохранить", "f:s:7:0"))));
        doAnswer(call -> {
            call.<Consumer<PhotoInbox.Outcome>>getArgument(6).accept(prompt);
            return null;
        }).when(photos).accept(eq(1L), eq(TELEGRAM_ID), eq(TELEGRAM_ID), eq(101L), eq("Чай"), eq(PHOTO), any());
        when(photos.recoverLatest(eq(TELEGRAM_ID), eq(TELEGRAM_ID), any())).thenAnswer(call -> {
            call.<Consumer<PhotoInbox.Outcome>>getArgument(2).accept(prompt);
            return true;
        });

        bot.acceptUpdate(message(1, Map.of("caption", "Чай", "photo", List.of(Map.of("file_id", "photo")))));
        bot.acceptUpdate(message(2, TELEGRAM_ID + 1, Map.of("text", "/draft")));
        bot.acceptUpdate(message(3, Map.of("text", "/draft")));

        assertEquals(1, downloads.get());
        assertEquals(3, sent.size());
        assertEquals("f:s:7:0", sent.getFirst().at("/reply_markup/inline_keyboard/0/0/callback_data").asText());
        assertTrue(sent.get(1).path("reply_markup").isMissingNode());
        assertEquals(sent.getFirst(), sent.getLast());
        verify(photos).recoverLatest(eq(TELEGRAM_ID), eq(TELEGRAM_ID), any());
        verify(photos, never()).recoverLatest(eq(TELEGRAM_ID), eq(TELEGRAM_ID + 1), any());
    }

    @Test
    void tokenDoesNotPublishUsernameUntilGetMeSucceedsAndPollingStarts() throws InterruptedException {
        AtomicInteger validations = new AtomicInteger();
        CountDownLatch polling = new CountDownLatch(1);
        CountDownLatch finishPoll = new CountDownLatch(1);
        server.createContext(API + "/getMe", exchange -> json(exchange, validations.incrementAndGet() == 1
                ? "{\"ok\":false,\"description\":\"invalid token\"}"
                : "{\"ok\":true,\"result\":{\"username\":\"actual_bot\"}}"));
        server.createContext(API + "/getUpdates", exchange -> {
            try (exchange) {
                polling.countDown();
                awaitRelease(finishPoll);
            }
        });
        bot = bot(Duration.ofSeconds(5));

        try {
            assertTrue(bot.isConfigured());
            assertNull(bot.botUsername());
            bot.start();
            assertNull(bot.botUsername());
            assertEquals(1, polling.getCount(), "failed getMe must not start polling");
            bot.start();
            assertEquals("actual_bot", bot.botUsername());
            assertTrue(polling.await(5, TimeUnit.SECONDS), "poller must make a request after successful getMe");
            bot.stop();
            assertNull(bot.botUsername());
        } finally {
            finishPoll.countDown();
        }
    }

    private TelegramBot bot(Duration photoDeadline) {
        URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        return new TelegramBot(store, links, photos, mock(TelegramLinks.class), new ObjectMapper(),
                "unit-test", origin, photoDeadline);
    }

    private void fileInfo() {
        server.createContext(API + "/getFile",
                exchange -> json(exchange, "{\"ok\":true,\"result\":{\"file_path\":\"photos/a.jpg\"}}"));
    }

    private static Map<String, Object> message(long id, Map<String, Object> content) {
        return message(id, TELEGRAM_ID, content);
    }

    private static Map<String, Object> message(long id, long telegramId, Map<String, Object> content) {
        var message = new java.util.HashMap<>(content);
        message.put("message_id", id + 100);
        message.put("chat", Map.of("type", "private", "id", TELEGRAM_ID));
        message.put("from", Map.of("id", telegramId));
        return Map.of("update_id", id, "message", message);
    }

    private static Map<String, Object> textLink(int offset, int length, String url) {
        return Map.of("type", "text_link", "offset", offset, "length", length, "url", url);
    }

    private static void awaitRelease(CountDownLatch latch) throws IOException {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("local server interrupted", e);
        }
    }

    private static void json(HttpExchange exchange, String value) throws IOException {
        respond(exchange, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, byte[] bytes) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
