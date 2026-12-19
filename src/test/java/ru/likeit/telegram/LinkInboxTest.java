package ru.likeit.telegram;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.link.LinkPreview;
import ru.likeit.web.ApiException;

@SpringBootTest
@TestPropertySource(properties = {
        "app.telegram.bot-token=",
        "server.port=0"
})
class LinkInboxTest {

    private static final Path TEMP_DIR = createTemp();
    private static final byte[] JPEG = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x03};
    private static final long TELEGRAM = 501;
    private static final String URL = "https://www.shop.test/item/1";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @Autowired Store store;
    @Autowired Uploads uploads;
    @Autowired PlatformTransactionManager transactions;
    @Autowired TelegramDuplicateNotice duplicates;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-06-01T00:00:00Z"));
    private final AtomicInteger pageLoads = new AtomicInteger();
    private LinkInbox inbox;

    @BeforeEach
    void setUp() {
        pageLoads.set(0);
        clock.now = Instant.parse("2026-06-01T00:00:00Z");
        store.update("DELETE FROM photos");
        store.update("DELETE FROM items");
        store.update("DELETE FROM link_drafts");
        store.update("DELETE FROM users WHERE username <> 'admin'");
        inbox = new LinkInbox(store, uploads, url -> {
            pageLoads.incrementAndGet();
            return LinkPreview.page(url, "Чай", "Зелёный", LinkPreview.ImagePart.present(JPEG, ".jpg"));
        }, transactions, clock, duplicates);
        store.insert("""
                INSERT INTO users (username, display_name, password_hash, role, is_active, telegram_id)
                VALUES ('ada', 'Ада', 'x', 'user', 1, ?)
                """, TELEGRAM);
    }

    @Test
    void confirmSavesOnePrivateCardAndRedeliveryDoesNotDuplicate() throws Exception {
        LinkInbox.Outcome preview = inbox.acceptText(TELEGRAM, URL);
        assertEquals(0, items());
        assertEquals("Чай", preview.text().contains("Чай") ? "Чай" : preview.text());
        assertArrayEquals(JPEG, preview.photo());
        assertEquals(2, preview.buttons().size());
        assertTrue(preview.text().contains(URL));

        LinkInbox.Outcome first = inbox.onCallback("private", TELEGRAM, preview.buttons().get(0).data());
        assertTrue(first.text().contains("Сохранил"));
        assertEquals(1, items());
        long itemId = onlyItem();
        assertEquals(0, ((Number) store.itemById(itemId).get("is_public")).intValue());
        assertEquals(URL, store.itemById(itemId).get("link"));
        assertEquals("Чай", store.itemById(itemId).get("title"));
        assertEquals("Зелёный", store.itemById(itemId).get("comment"));
        String filename = (String) store.queryForList("SELECT filename FROM photos", List.of()).get(0).get("filename");
        assertTrue(filename.endsWith(".jpg"));
        assertArrayEquals(JPEG, uploads.read(filename));
        assertTrue(filename.startsWith("/") == false);

        LinkInbox.Outcome again = inbox.onCallback("private", TELEGRAM, preview.buttons().get(0).data());
        assertTrue(again.text().contains("уже"));
        assertEquals(1, items());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        LinkInbox.Outcome secondDraft = inbox.acceptText(TELEGRAM, "https://shop.test/other");
        assertTrue(secondDraft.text().contains("Уже сохраняли?"));
        String data = secondDraft.buttons().get(0).data();
        Future<LinkInbox.Outcome> left = pool.submit(() -> {
            go.await();
            return inbox.onCallback("private", TELEGRAM, data);
        });
        Future<LinkInbox.Outcome> right = pool.submit(() -> {
            go.await();
            return inbox.onCallback("private", TELEGRAM, data);
        });
        go.countDown();
        left.get();
        right.get();
        pool.shutdown();
        assertEquals(2, items());
    }

    @Test
    void cancelOwnerExpiryAndInactiveBindingDoNotCreateACard() {
        LinkInbox.Outcome preview = inbox.acceptText(TELEGRAM, URL);
        String save = preview.buttons().get(0).data();
        String cancel = preview.buttons().get(1).data();

        LinkInbox.Outcome cancelled = inbox.onCallback("private", TELEGRAM, cancel);
        assertTrue(cancelled.text().contains("Не сохраняю"));
        assertEquals(0, items());
        LinkInbox.Outcome cancelledAgain = inbox.onCallback("private", TELEGRAM, cancel);
        assertTrue(cancelledAgain.text().contains("отмен"));
        assertEquals(0, items());
        inbox.onCallback("private", TELEGRAM, save);
        assertEquals(0, items());

        LinkInbox.Outcome fresh = inbox.acceptText(TELEGRAM, URL);
        String foreign = inbox.onCallback("private", 999, fresh.buttons().get(0).data()).text();
        assertTrue(foreign.contains("не ваш"));
        assertEquals(0, items());

        clock.now = clock.now.plus(LinkInbox.DRAFT_TTL).plusMillis(1);
        String expired = inbox.onCallback("private", TELEGRAM, fresh.buttons().get(0).data()).text();
        assertTrue(expired.contains("устар"));
        assertEquals(0, items());

        clock.now = Instant.parse("2026-06-01T00:00:00Z");
        LinkInbox.Outcome live = inbox.acceptText(TELEGRAM, URL);
        store.update("UPDATE users SET is_active = 0 WHERE telegram_id = ?", TELEGRAM);
        String inactive = inbox.onCallback("private", TELEGRAM, live.buttons().get(0).data()).text();
        assertTrue(inactive.contains("неактивна"));
        assertEquals(0, items());
    }

    @Test
    void photoCaptionSkipsThePageAndFailedPreviewKeepsOnlyTheLink() {
        LinkInbox photoInbox = new LinkInbox(store, uploads, url -> {
            throw new AssertionError("страница не должна запрашиваться: " + url);
        }, transactions, clock, duplicates);
        LinkInbox.Outcome photo = photoInbox.acceptPhoto(TELEGRAM, URL, JPEG);
        assertEquals(0, items());
        assertArrayEquals(JPEG, photo.photo());
        assertTrue(photo.text().contains("не открываю страницу"));
        assertTrue(photo.text().contains("shop.test"));
        photoInbox.onCallback("private", TELEGRAM, photo.buttons().get(0).data());
        assertEquals("shop.test", store.itemById(onlyItem()).get("title"));
        assertEquals(URL, store.itemById(onlyItem()).get("link"));
        assertEquals("", store.itemById(onlyItem()).get("comment"));

        store.update("DELETE FROM photos");
        store.update("DELETE FROM items");
        LinkInbox failedInbox = new LinkInbox(store, uploads, url -> LinkPreview.failed(url, "Сайт не ответил вовремя"),
                transactions, clock, duplicates);
        LinkInbox.Outcome failed = failedInbox.acceptText(TELEGRAM, "https://www.ozon.ru/product/1");
        assertEquals(0, items());
        assertNull(failed.photo());
        assertTrue(failed.text().contains("Сайт не ответил вовремя"));
        assertTrue(failed.text().contains("ozon.ru"));
        failedInbox.onCallback("private", TELEGRAM, failed.buttons().get(0).data());
        assertEquals("ozon.ru", store.itemById(onlyItem()).get("title"));
        assertEquals(0, store.queryForList("SELECT id FROM photos", List.of()).size());
    }

    @Test
    void telegramFailureAfterSaveDoesNotRollBack() {
        LinkInbox.Outcome preview = inbox.acceptText(TELEGRAM, URL);
        AtomicInteger sent = new AtomicInteger();
        inbox.onCallback("private", TELEGRAM, preview.buttons().get(0).data());
        assertEquals(1, items());
        inbox.deliverAfterCommit(LinkInbox.Outcome.notice("Сохранил"), reply -> {
            sent.incrementAndGet();
            throw new IllegalStateException("telegram down");
        });
        assertEquals(1, sent.get());
        assertEquals(1, items());
    }

    @Test
    void unboundUserAndSeveralLinksDoNotFetch() {
        store.update("UPDATE users SET is_active = 0 WHERE telegram_id = ?", TELEGRAM);
        ApiException ex = assertThrows(ApiException.class, () -> inbox.acceptText(TELEGRAM, URL));
        assertEquals(0, pageLoads.get());
        assertTrue(ex.getMessage().contains("/start"));
        assertEquals(TelegramRoutes.Kind.START, TelegramRoutes.classify("private", "/start", "", false, false, true));
        assertEquals(TelegramRoutes.Kind.REGISTRATION_TEXT,
                TelegramRoutes.classify("private", "https://shop.test/a", "", false, true, true));
        assertEquals(TelegramRoutes.Kind.UNBOUND_LINK,
                TelegramRoutes.classify("private", URL, "", false, false, false));
        assertEquals(TelegramRoutes.Kind.PHOTO_LINK,
                TelegramRoutes.classify("private", "", URL, true, false, true));
        assertEquals(TelegramRoutes.Kind.TEXT_LINK,
                TelegramRoutes.classify("private", URL, "", false, false, true));
        assertEquals(TelegramRoutes.Kind.SEVERAL_LINKS,
                TelegramRoutes.classify("private", "https://a.test/1 https://b.test/2", "", false, false, true));
        assertEquals(TelegramRoutes.Kind.OTHER,
                TelegramRoutes.classify("group", URL, "", false, false, true));
    }

    private int items() {
        return store.queryForList("SELECT id FROM items", List.of()).size();
    }

    private long onlyItem() {
        return ((Number) store.queryForList("SELECT id FROM items", List.of()).get(0).get("id")).longValue();
    }

    private static Path createTemp() {
        try {
            return Files.createTempDirectory("like-it-inbox");
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
