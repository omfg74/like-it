package ru.likeit.telegram;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.vision.LabelSuggestion;
import ru.likeit.vision.VisionImages;
import ru.likeit.vision.VisionService;
import ru.likeit.web.ApiException;
import ru.likeit.web.PasswordHasher;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "app.telegram.bot-token=",
        "server.port=0"
})
class PhotoInboxTest {

    private static final Path TEMP_DIR = createTemp();
    private static final byte[] JPEG = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x03};
    private static final long TELEGRAM = 501;
    private static final long CHAT = 501;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final LabelReader UNAVAILABLE = new LabelReader() {
        @Override
        public boolean available() {
            return false;
        }

        @Override
        public LabelSuggestion recognize(byte[] image, String mediaType) {
            throw new ApiException(502, "Сервис распознавания недоступен");
        }
    };

    private static final LabelReader SUGGEST = new LabelReader() {
        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LabelSuggestion recognize(byte[] image, String mediaType) {
            return new LabelSuggestion("Да Хун Пао", List.of("чай"), true);
        }
    };

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @Autowired Store store;
    @Autowired Uploads uploads;
    @Autowired PlatformTransactionManager transactions;
    @SpyBean TelegramBot bot;
    @Autowired MockMvc mockMvc;
    @Autowired PasswordHasher hasher;
    @Autowired VisionService vision;
    @Autowired TelegramDuplicateNotice duplicates;

    private final MutableClock clock = new MutableClock(Instant.now());
    private TelegramBot dispatcher;

    @BeforeEach
    void setUp() {
        clock.now = Instant.now();
        doReturn("like_it_test").when(bot).botUsername();
        store.update("DELETE FROM photo_drafts");
        store.update("DELETE FROM link_drafts");
        store.update("DELETE FROM wants");
        store.update("DELETE FROM follows");
        store.update("DELETE FROM item_tags");
        store.update("DELETE FROM photos");
        store.update("DELETE FROM items");
        store.update("DELETE FROM telegram_link_tokens");
        store.update("DELETE FROM users WHERE username <> 'admin'");
        store.update("UPDATE users SET telegram_id = NULL, telegram_username = '' WHERE username = 'admin'");
        store.insert("""
                INSERT INTO users (username, display_name, password_hash, role, is_active, telegram_id)
                VALUES ('ada', 'Ада', ?, 'user', 1, ?)
                """, hasher.hash("secret1"), TELEGRAM);
    }

    @AfterEach
    void stopDispatcher() {
        if (dispatcher != null) dispatcher.stop();
    }

    @Test
    void captionBecomesTitleAndNothingIsPublishedYet() {
        PhotoInbox inbox = inbox(SUGGEST);
        PhotoInbox.Outcome outcome = shown(inbox, 1, "  Да Хун Пао  ").get(0);
        assertTrue(outcome.text().contains("Да Хун Пао"));
        assertFalse(outcome.text().contains("Заметка:"));
        assertFalse(labels(outcome).contains("Распознать"));
        assertTrue(labels(outcome).contains("Сохранить себе"));
        assertTrue(labels(outcome).contains("Опубликовать"));
        assertEquals(0, items());
    }

    @Test
    void extraCaptionLinesBecomeANoteAndSurviveDraftRecovery() {
        PhotoInbox first = inbox(UNAVAILABLE);
        String note = "Мягкая, куплю ещё.\n\nВторая заварка получше.";
        String caption = "  Габа горная  \r\n" + note.replace("\n", "\r\n") + "  ";
        PhotoInbox.Outcome prompt = shown(first, 1, caption).getFirst();
        assertTrue(prompt.text().contains("Название: Габа горная\nЗаметка: " + note));
        assertEquals(0, items());

        PhotoInbox restarted = inbox(UNAVAILABLE);
        List<PhotoInbox.Outcome> recovered = new ArrayList<>();
        assertTrue(restarted.recoverLatest(CHAT, TELEGRAM, recovered::add));
        assertEquals(prompt, recovered.getFirst());
        restarted.onCallback("private", TELEGRAM, button(recovered.getFirst(), "Сохранить себе"));
        assertEquals(1, items());
        var saved = store.itemById(onlyItem());
        assertEquals("Габа горная", saved.get("title"));
        assertEquals(note, saved.get("comment"));
        assertEquals(0, publicity());
    }

    @Test
    void correctingAnOverlongCaptionTitleDoesNotDropItsNote() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        String note = "Возьму на пробу";
        PhotoInbox.Outcome prompt = shown(inbox, 1, "Ж".repeat(301) + "\n" + note).getFirst();
        assertTrue(prompt.text().contains("Заметка: " + note));
        assertEquals(List.of("Отменить"), labels(prompt));

        List<PhotoInbox.Outcome> corrected = new ArrayList<>();
        inbox.acceptTitle(2, CHAT, TELEGRAM, "Короткое название", corrected::add);
        inbox.onCallback("private", TELEGRAM, button(corrected.getFirst(), "Опубликовать"));
        assertEquals(note, store.itemById(onlyItem()).get("comment"));
        assertEquals(1, publicity());
    }

    @Test
    void suggestsOnlyOwnCardsAfterRecognitionWithoutBlockingSave() {
        long owner = ((Number) store.activeUserByTelegram(TELEGRAM).get("id")).longValue();
        long another = ((Number) store.userByUsername("admin").get("id")).longValue();
        store.createItem(owner, "ДА, ХУН ПАО", "", "", "", null, null, 0);
        store.createItem(another, "Да Хун Пао!", "", "", "", null, null, 1);
        PhotoInbox inbox = inbox(SUGGEST);
        PhotoInbox.Outcome prompt = shown(inbox, 1, "").getFirst();
        List<PhotoInbox.Outcome> responses = new ArrayList<>();
        inbox.recognizeLater(draftId(button(prompt, "Распознать")), TELEGRAM, responses::add);
        PhotoInbox.Outcome recognized = responses.getFirst();
        assertTrue(recognized.text().contains("ДА, ХУН ПАО"));
        assertFalse(recognized.text().contains("Да Хун Пао!"));
        assertEquals(2, items());
        inbox.onCallback("private", TELEGRAM, button(recognized, "Сохранить себе"));
        assertEquals(3, items());
    }

    @Test
    void withoutCaptionAsksForTitleAndHidesRecognizeWhenVisionIsDown() {
        PhotoInbox real = inbox(new VisionLabelReader(vision));
        PhotoInbox.Outcome outcome = shown(real, 2, "").get(0);
        assertTrue(outcome.text().contains("Напишите название"));
        assertFalse(labels(outcome).contains("Распознать"));
        assertEquals(List.of("Отменить"), labels(outcome));
        assertEquals(0, items());
        assertFalse(Boolean.TRUE.equals(vision.status(false).get("available")));
    }

    @Test
    void titleReplyThenPrivateSaveAndSecondPressDoesNotChangeVisibility() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 3, "");
        List<PhotoInbox.Outcome> named = new ArrayList<>();
        inbox.acceptTitle(4, CHAT, TELEGRAM, "Пуэр", named::add);
        assertEquals(1, named.size());
        assertTrue(named.get(0).text().contains("Пуэр"));
        PhotoInbox.Outcome saved = inbox.onCallback("private", TELEGRAM, button(named.get(0), "Сохранить себе"));
        assertTrue(saved.text().contains("приватн"));
        assertEquals(1, items());
        assertEquals(0, publicity());
        PhotoInbox.Outcome again = inbox.onCallback("private", TELEGRAM, button(named.get(0), "Опубликовать"));
        assertTrue(again.text().contains("уже"));
        assertEquals(1, items());
        assertEquals(0, publicity());
    }

    @Test
    void publishMakesOnePublicCard() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome outcome = shown(inbox, 5, "Улун").get(0);
        PhotoInbox.Outcome saved = inbox.onCallback("private", TELEGRAM, button(outcome, "Опубликовать"));
        assertTrue(saved.text().contains("Опубликовал"));
        assertEquals(1, items());
        assertEquals(1, publicity());
    }

    @Test
    void failedRecognitionKeepsDraftForManualTitle() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome ask = shown(inbox, 6, "").get(0);
        long draftId = draftId(button(ask, "Отменить"));
        List<PhotoInbox.Outcome> recognized = new ArrayList<>();
        inbox.recognizeLater(draftId, TELEGRAM, recognized::add);
        assertTrue(recognized.get(0).text().contains("Не удалось распознать"));
        assertEquals(0, items());
        assertEquals("", store.photoDraft(draftId).title());
        List<PhotoInbox.Outcome> named = new ArrayList<>();
        inbox.acceptTitle(7, CHAT, TELEGRAM, "Шу пуэр", named::add);
        assertTrue(named.get(0).text().contains("Шу пуэр"));
        assertEquals(0, items());
    }

    @Test
    void recognitionSuggestsTitleWithoutPublishingAndOneReplyReplacesIt() {
        PhotoInbox inbox = inbox(SUGGEST);
        PhotoInbox.Outcome ask = shown(inbox, 8, "").get(0);
        assertTrue(labels(ask).contains("Распознать"));
        long draftId = draftId(button(ask, "Распознать"));
        List<PhotoInbox.Outcome> recognized = new ArrayList<>();
        inbox.recognizeLater(draftId, TELEGRAM, recognized::add);
        assertTrue(recognized.get(0).text().contains("Да Хун Пао"));
        assertTrue(recognized.get(0).text().contains("заменить"));
        assertEquals(0, items());
        List<PhotoInbox.Outcome> replaced = new ArrayList<>();
        inbox.acceptTitle(9, CHAT, TELEGRAM, "Пуэр", replaced::add);
        inbox.onCallback("private", TELEGRAM, button(replaced.get(0), "Сохранить себе"));
        assertEquals("Пуэр", store.itemById(onlyItem()).get("title"));
        assertEquals(0, store.queryForList("SELECT tag_id FROM item_tags", List.of()).size());
    }

    @Test
    void saveAndPublicKeyboardMustMatchTheCurrentTitle() {
        PhotoInbox inbox = inbox(SUGGEST);
        PhotoInbox.Outcome ask = shown(inbox, 53, "").getFirst();
        long draftId = draftId(button(ask, "Распознать"));
        List<PhotoInbox.Outcome> recognized = new ArrayList<>();
        inbox.recognizeLater(draftId, TELEGRAM, recognized::add);
        PhotoInbox.Outcome old = recognized.getFirst();
        List<PhotoInbox.Outcome> named = new ArrayList<>();
        inbox.acceptTitle(54, CHAT, TELEGRAM, "Ручное название", named::add);

        for (String stale : List.of(button(old, "Сохранить себе"), button(old, "Опубликовать"),
                "f:s:" + draftId + ":1")) {
            PhotoInbox.Outcome current = inbox.onCallback("private", TELEGRAM, stale);
            assertTrue(current.text().contains("устарела"));
            assertTrue(current.text().contains("Ручное название"));
            assertEquals(button(named.getFirst(), "Опубликовать"), button(current, "Опубликовать"));
            assertEquals(0, items());
        }
        inbox.onCallback("private", TELEGRAM, button(named.getFirst(), "Опубликовать"));
        assertEquals("Ручное название", store.itemById(onlyItem()).get("title"));
        assertEquals(1, publicity());
    }

    @Test
    void atomicSaveClaimRejectsAChangedTitleVersion() {
        Store interleaved = spy(store);
        doAnswer(call -> {
            long draftId = call.getArgument(0);
            store.update("UPDATE photo_drafts SET title = ?, title_update_id = ? WHERE id = ?",
                    "Изменённый заголовок", 58L, draftId);
            return call.callRealMethod();
        }).when(interleaved).claimPhotoDraft(anyLong(), anyLong(), anyLong());
        PhotoInbox inbox = new PhotoInbox(interleaved, uploads, transactions, clock, UNAVAILABLE, duplicates,
                Runnable::run, Runnable::run, mock(ScheduledExecutorService.class));
        String old = button(shown(inbox, 57, "Исходный заголовок").getFirst(), "Опубликовать");

        assertTrue(inbox.onCallback("private", TELEGRAM, old).text().contains("уже изменён"));
        assertEquals(0, items());
        assertEquals("open", store.photoDraftByUpdate(57).status());
        assertEquals("Изменённый заголовок", store.photoDraftByUpdate(57).title());
    }

    @Test
    void recognitionFinishingAfterExpiryCannotUpdateOrSaveTheDraft() {
        LabelReader slow = new LabelReader() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public LabelSuggestion recognize(byte[] image, String mediaType) {
                clock.now = clock.now.plus(PhotoInbox.DRAFT_TTL);
                return new LabelSuggestion("Просрочено", List.of(), true);
            }
        };
        PhotoInbox inbox = inbox(slow);
        PhotoInbox.Outcome prompt = shown(inbox, 50, "").getFirst();
        Store.PhotoDraft draft = store.photoDraftByUpdate(50);
        List<PhotoInbox.Outcome> replies = new ArrayList<>();
        inbox.recognizeLater(draftId(button(prompt, "Распознать")), TELEGRAM, replies::add);

        assertTrue(replies.getFirst().text().contains("устарел"));
        assertEquals("", store.photoDraft(draft.id()).title());
        assertThrows(ApiException.class, () -> uploads.read(draft.filename()));
        assertEquals(0, items());
    }

    @Test
    void runningRecognitionDoesNotBlockDeliveryOrScheduledExpiration() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        BlockingQueue<Runnable> deliveries = new LinkedBlockingQueue<>();
        ScheduledExecutorService cleanup = mock(ScheduledExecutorService.class);
        try (ExecutorService pool = PhotoInbox.recognitionExecutor()) {
            PhotoInbox inbox = new PhotoInbox(store, uploads, transactions, clock,
                    blockedReader(entered, release, calls), duplicates, deliveries::add, pool, cleanup);
            try {
                inbox.startCleanup();
                ArgumentCaptor<Runnable> expiration = ArgumentCaptor.forClass(Runnable.class);
                verify(cleanup).scheduleWithFixedDelay(expiration.capture(), eq(0L), eq(1L), eq(TimeUnit.MINUTES));
                shown(inbox, 64, "");
                deliverNext(deliveries);
                String expiredFile = store.photoDraftByUpdate(64).filename();
                clock.now = clock.now.plus(Duration.ofHours(1));
                shown(inbox, 65, "");
                deliverNext(deliveries);
                long draftId = store.photoDraftByUpdate(65).id();
                List<PhotoInbox.Outcome> recognized = new ArrayList<>();
                inbox.recognizeLater(draftId, TELEGRAM, recognized::add);
                assertTrue(entered.await(5, TimeUnit.SECONDS));

                clock.now = clock.now.plus(PhotoInbox.DRAFT_TTL).minus(Duration.ofHours(1));
                expiration.getValue().run();
                assertThrows(ApiException.class, () -> uploads.read(expiredFile));
                List<PhotoInbox.Outcome> ordinary = shown(inbox, 66, "С подписью");
                deliverNext(deliveries);
                assertTrue(ordinary.getFirst().text().contains("С подписью"));
                assertTrue(recognized.isEmpty());

                release.countDown();
                deliverNext(deliveries);
                assertTrue(recognized.getFirst().text().contains("Да Хун Пао"));
                assertEquals(1, calls.get());
                assertEquals(0, items());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void recognitionDeduplicatesRunningAndQueuedDraftsAndRejectsOverflow() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        BlockingQueue<PhotoInbox.Outcome> recognized = new LinkedBlockingQueue<>();
        try (ExecutorService pool = PhotoInbox.recognitionExecutor()) {
            PhotoInbox inbox = inbox(blockedReader(entered, release, calls), Runnable::run, pool);
            try {
                long first = draftId(button(shown(inbox, 70, "").getFirst(), "Распознать"));
                inbox.recognizeLater(first, TELEGRAM, recognized::add);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                List<PhotoInbox.Outcome> notices = new ArrayList<>();
                inbox.recognizeLater(first, TELEGRAM, notices::add);
                assertTrue(notices.removeFirst().text().contains("уже распознаётся"));
                inbox.recognizeLater(first, TELEGRAM + 1, notices::add);
                assertTrue(notices.removeFirst().text().contains("не ваш"));

                for (int i = 0; i < PhotoInbox.OCR_QUEUE_CAPACITY; i++) {
                    long queued = draftId(button(shown(inbox, 71 + i, "").getFirst(), "Распознать"));
                    inbox.recognizeLater(queued, TELEGRAM, recognized::add);
                    inbox.recognizeLater(queued, TELEGRAM, notices::add);
                    assertTrue(notices.removeFirst().text().contains("уже распознаётся"));
                }
                long overflow = draftId(button(shown(inbox, 90, "").getFirst(), "Распознать"));
                inbox.recognizeLater(overflow, TELEGRAM, notices::add);
                assertTrue(notices.removeFirst().text().contains("Распознавание занято"));
                assertEquals(1, calls.get());

                release.countDown();
                for (int i = 0; i <= PhotoInbox.OCR_QUEUE_CAPACITY; i++) {
                    PhotoInbox.Outcome outcome = recognized.poll(5, TimeUnit.SECONDS);
                    assertNotNull(outcome);
                    assertTrue(outcome.text().contains("Да Хун Пао"));
                }
                assertEquals(1 + PhotoInbox.OCR_QUEUE_CAPACITY, calls.get());
                inbox.recognizeLater(overflow, TELEGRAM, recognized::add);
                PhotoInbox.Outcome retried = recognized.poll(5, TimeUnit.SECONDS);
                assertNotNull(retried);
                assertTrue(retried.text().contains("Да Хун Пао"));
                assertEquals(2 + PhotoInbox.OCR_QUEUE_CAPACITY, calls.get());
            } finally {
                release.countDown();
            }
        }
    }

    private static LabelReader blockedReader(CountDownLatch entered, CountDownLatch release, AtomicInteger calls) {
        return new LabelReader() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public LabelSuggestion recognize(byte[] image, String mediaType) {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "тест не освободил исполнитель OCR");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return SUGGEST.recognize(image, mediaType);
            }
        };
    }

    private static void deliverNext(BlockingQueue<Runnable> deliveries) throws InterruptedException {
        Runnable task = deliveries.poll(5, TimeUnit.SECONDS);
        assertNotNull(task);
        task.run();
    }

    @Test
    void recognitionCanRetryTheSameDraftAfterFailure() {
        AtomicInteger calls = new AtomicInteger();
        PhotoInbox inbox = inbox(new LabelReader() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public LabelSuggestion recognize(byte[] image, String mediaType) {
                return (calls.incrementAndGet() == 1 ? UNAVAILABLE : SUGGEST).recognize(image, mediaType);
            }
        });
        long draftId = draftId(button(shown(inbox, 91, "").getFirst(), "Распознать"));
        List<PhotoInbox.Outcome> responses = new ArrayList<>();

        inbox.recognizeLater(draftId, TELEGRAM, responses::add);
        inbox.recognizeLater(draftId, TELEGRAM, responses::add);
        assertTrue(responses.getFirst().text().contains("Не удалось распознать"));
        assertTrue(responses.getLast().text().contains("Да Хун Пао"));
        assertEquals(2, calls.get());
    }

    @Test
    void cancelDeletesTheFileAndNoCard() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome outcome = shown(inbox, 11, "Габа").get(0);
        String filename = store.photoDraftByUpdate(11).filename();
        PhotoInbox.Outcome cancelled = inbox.onCallback("private", TELEGRAM, button(outcome, "Отменить"));
        assertTrue(cancelled.text().contains("удалён"));
        assertEquals(0, items());
        assertThrows(ApiException.class, () -> uploads.read(filename));
    }

    @Test
    void expiredDraftIsDeletedAndNotSaved() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome outcome = shown(inbox, 12, "Шэн").get(0);
        String filename = store.photoDraftByUpdate(12).filename();
        clock.now = clock.now.plusSeconds(24 * 3600 + 60);
        PhotoInbox.Outcome expired = inbox.onCallback("private", TELEGRAM, button(outcome, "Сохранить себе"));
        assertTrue(expired.text().contains("устар"));
        assertEquals(0, items());
        assertThrows(ApiException.class, () -> uploads.read(filename));
    }

    @Test
    void expiredDraftDoesNotAcceptATitleAndPurgeKeepsSavedPhoto() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome named = shown(inbox, 35, "Сохранённое").getFirst();
        inbox.onCallback("private", TELEGRAM, button(named, "Сохранить себе"));
        shown(inbox, 36, "");
        String expiredFile = store.photoDraftByUpdate(36).filename();
        clock.now = clock.now.plus(PhotoInbox.DRAFT_TTL);

        assertFalse(inbox.awaitingTitle(CHAT, TELEGRAM));
        List<PhotoInbox.Outcome> replies = new ArrayList<>();
        inbox.acceptTitle(37, CHAT, TELEGRAM, "Слишком поздно", replies::add);
        assertEquals("", store.photoDraftByUpdate(36).title());
        inbox.purgeExpired();

        assertThrows(ApiException.class, () -> uploads.read(expiredFile));
        assertEquals("cancelled", store.photoDraftByUpdate(36).status());
        assertEquals(JPEG.length, uploads.read(store.photoDraftByUpdate(35).filename()).length);
    }

    @Test
    void oldClosedDraftsDropTheirPayloadButKeepReplayKeysAndSavedPhoto() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 60, "");
        List<PhotoInbox.Outcome> named = new ArrayList<>();
        inbox.acceptTitle(61, CHAT, TELEGRAM, "Сохранённое название", named::add);
        String save = button(named.getFirst(), "Сохранить себе");
        inbox.onCallback("private", TELEGRAM, save);
        String savedFile = store.photoDraftByUpdate(60).filename();
        PhotoInbox.Outcome cancelled = shown(inbox, 62, "Отменённое название\nЛичная заметка").getFirst();
        String cancelledFile = store.photoDraftByUpdate(62).filename();
        inbox.onCallback("private", TELEGRAM, button(cancelled, "Отменить"));

        clock.now = clock.now.plus(Duration.ofDays(2));
        inbox.compactClosed();
        assertEquals(savedFile, store.photoDraftByUpdate(60).filename());
        clock.now = clock.now.plus(Duration.ofDays(30));
        inbox.compactClosed();
        for (long updateId : List.of(60L, 62L)) {
            Store.PhotoDraft tombstone = store.photoDraftByUpdate(updateId);
            assertEquals("", tombstone.title());
            assertEquals("", tombstone.comment());
            assertEquals("", tombstone.filename());
        }
        assertEquals(JPEG.length, uploads.read(savedFile).length);
        assertThrows(ApiException.class, () -> uploads.read(cancelledFile));

        PhotoInbox restarted = inbox(UNAVAILABLE);
        long before = fileCount();
        assertTrue(shown(restarted, 60, "").getFirst().text().contains("уже сохранена"));
        assertTrue(shown(restarted, 62, "").getFirst().text().contains("отменено"));
        assertEquals(before, fileCount());
        assertEquals(1, items());
        assertEquals(1, photos());
        assertTrue(restarted.onCallback("private", TELEGRAM, save).text().contains("уже сохранена"));

        shown(restarted, 63, "");
        restarted.acceptTitle(61, CHAT, TELEGRAM, "Повтор", ignored -> {});
        assertEquals("", store.photoDraftByUpdate(63).title());
    }

    @Test
    void rollbackOfCancellationKeepsTheDraftFile() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome prompt = shown(inbox, 38, "Черновик").getFirst();
        String filename = store.photoDraftByUpdate(38).filename();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            inbox.onCallback("private", TELEGRAM, button(prompt, "Отменить"));
            status.setRollbackOnly();
        });

        assertEquals("open", store.photoDraftByUpdate(38).status());
        assertEquals(JPEG.length, uploads.read(filename).length);
    }

    @Test
    void replayedTitleCannotNameANewerDraft() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 39, "");
        inbox.acceptTitle(40, CHAT, TELEGRAM, "Первое", ignored -> {});
        shown(inbox, 41, "");
        List<PhotoInbox.Outcome> replay = new ArrayList<>();
        inbox.acceptTitle(40, CHAT, TELEGRAM, "Первое", replay::add);
        inbox.acceptTitle(34, CHAT, TELEGRAM, "Старый апдейт без черновика", ignored -> {});

        assertTrue(replay.getFirst().text().contains("Первое"));
        assertEquals("", store.photoDraftByUpdate(41).title());
        assertTrue(inbox.awaitingTitle(CHAT, TELEGRAM));
    }

    @Test
    void replayedCancelDoesNotDeleteAnotherDraft() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 45, "Предыдущее");
        shown(inbox, 46, "Текущее");
        inbox.cancelLatest(47, CHAT, TELEGRAM);
        shown(inbox, 48, "Новое");
        inbox.cancelLatest(47, CHAT, TELEGRAM);

        assertEquals("cancelled", store.photoDraftByUpdate(46).status());
        assertEquals("open", store.photoDraftByUpdate(45).status());
        assertEquals("open", store.photoDraftByUpdate(48).status());
    }

    @Test
    void databaseFailureRollsBackNewDraftAndDeletesItsFile() throws Exception {
        Store failing = spy(store);
        doThrow(new DataAccessResourceFailureException("SQLite недоступна"))
                .when(failing).clearOtherAwaitingTitles(anyLong(), anyLong(), anyLong());
        PhotoInbox inbox = new PhotoInbox(failing, uploads, transactions, clock, UNAVAILABLE, duplicates,
                Runnable::run, Runnable::run, mock(ScheduledExecutorService.class));
        long before = fileCount();

        assertThrows(DataAccessResourceFailureException.class, () -> shown(inbox, 49, ""));
        assertEquals(null, store.photoDraftByUpdate(49));
        assertEquals(before, fileCount());
    }

    @Test
    void recognizingAnEarlierPhotoDoesNotStealTheNewerTitleReply() {
        PhotoInbox inbox = inbox(SUGGEST);
        PhotoInbox.Outcome earlier = shown(inbox, 42, "").getFirst();
        shown(inbox, 43, "");
        inbox.recognizeLater(draftId(button(earlier, "Распознать")), TELEGRAM, recognized -> {
            assertTrue(recognized.text().contains("исходное фото"));
            assertFalse(recognized.text().contains("отдельным сообщением"));
        });
        inbox.acceptTitle(44, CHAT, TELEGRAM, "Новое фото", ignored -> {});
        assertEquals("Новое фото", store.photoDraftByUpdate(43).title());
        assertFalse(inbox.awaitingTitle(CHAT, TELEGRAM));
    }

    @Test
    void draftSurvivesANewInboxInstance() {
        PhotoInbox first = inbox(UNAVAILABLE);
        shown(first, 13, "");
        PhotoInbox restarted = inbox(UNAVAILABLE);
        List<PhotoInbox.Outcome> named = new ArrayList<>();
        restarted.acceptTitle(14, CHAT, TELEGRAM, "После перезапуска", named::add);
        restarted.onCallback("private", TELEGRAM, button(named.get(0), "Сохранить себе"));
        assertEquals("После перезапуска", store.itemById(onlyItem()).get("title"));
        assertEquals(1, photos());
    }

    @Test
    void recoveryResendsOnlyLatestOpenDraftInTheSameChatForItsActiveOwner() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 100, "Первое");
        PhotoInbox.Outcome current = shown(inbox, 101, "Текущее").getFirst();
        PhotoInbox.Outcome closed = shown(inbox, 102, "Закрытое").getFirst();
        inbox.onCallback("private", TELEGRAM, button(closed, "Отменить"));
        List<PhotoInbox.Outcome> recovered = new ArrayList<>();

        assertFalse(inbox.recoverLatest(CHAT + 1, TELEGRAM, recovered::add));
        assertFalse(inbox.recoverLatest(CHAT, TELEGRAM + 1, recovered::add));
        assertTrue(recovered.isEmpty());
        assertTrue(inbox.recoverLatest(CHAT, TELEGRAM, recovered::add));
        assertEquals(current, recovered.getFirst());
        store.update("UPDATE users SET is_active = 0 WHERE telegram_id = ?", TELEGRAM);
        assertFalse(inbox.recoverLatest(CHAT, TELEGRAM, recovered::add));
        store.update("UPDATE users SET is_active = 1 WHERE telegram_id = ?", TELEGRAM);
        clock.now = clock.now.plus(PhotoInbox.DRAFT_TTL);
        assertFalse(inbox.recoverLatest(CHAT, TELEGRAM, recovered::add));
        assertEquals(1, recovered.size());
    }

    @Test
    void recoveryLetsTheUserNameAnEarlierStillOpenDraft() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        shown(inbox, 110, "");
        PhotoInbox.Outcome newer = shown(inbox, 111, "").getFirst();
        inbox.onCallback("private", TELEGRAM, button(newer, "Отменить"));
        assertFalse(inbox.awaitingTitle(CHAT, TELEGRAM));

        List<PhotoInbox.Outcome> recovered = new ArrayList<>();
        assertTrue(inbox.recoverLatest(CHAT, TELEGRAM, recovered::add));
        assertTrue(recovered.getFirst().text().contains("Напишите название"));
        inbox.acceptTitle(112, CHAT, TELEGRAM, "Возвращённый черновик", ignored -> {});
        assertEquals("Возвращённый черновик", store.photoDraftByUpdate(110).title());
        assertEquals("cancelled", store.photoDraftByUpdate(111).status());
    }

    @Test
    void sameUpdateDoesNotCreateASecondFile() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        long before = fileCount();
        shown(inbox, 15, "Один");
        shown(inbox, 15, "Один");
        assertEquals(1, store.queryForList("SELECT id FROM photo_drafts", List.of()).size());
        assertEquals(before + 1, fileCount());
    }

    @Test
    void inactiveAccountCannotSave() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome outcome = shown(inbox, 16, "Скрытый").get(0);
        store.update("UPDATE users SET is_active = 0 WHERE telegram_id = ?", TELEGRAM);
        PhotoInbox.Outcome refused = inbox.onCallback("private", TELEGRAM, button(outcome, "Сохранить себе"));
        assertTrue(refused.text().contains("неактив"));
        assertEquals(0, items());
        assertEquals("open", store.photoDraftByUpdate(16).status());
    }

    @Test
    void foreignTelegramCannotSaveOrCancelAPrivateDraft() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome prompt = shown(inbox, 51, "Не раскрывать").getFirst();
        for (String action : List.of("Опубликовать", "Отменить")) {
            PhotoInbox.Outcome refused = inbox.onCallback("private", TELEGRAM + 1, button(prompt, action));
            assertTrue(refused.text().contains("не ваш"));
            assertFalse(refused.text().contains("Не раскрывать"));
        }
        assertEquals("open", store.photoDraftByUpdate(51).status());
        assertEquals(0, items());
    }

    @Test
    void inactiveOrReboundTelegramCannotReadAlreadySavedTitle() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome prompt = shown(inbox, 55, "Исходное название").getFirst();
        String save = button(prompt, "Сохранить себе");
        String cancel = button(prompt, "Отменить");
        inbox.onCallback("private", TELEGRAM, save);
        store.update("UPDATE items SET title = ? WHERE id = ?", "Новый приватный заголовок", onlyItem());
        assertTrue(inbox.onCallback("private", TELEGRAM, save).text().contains("Новый приватный заголовок"));

        store.update("UPDATE users SET is_active = 0 WHERE telegram_id = ?", TELEGRAM);
        assertSavedTitleIsHidden(inbox, save, cancel);
        store.update("UPDATE users SET telegram_id = NULL WHERE telegram_id = ?", TELEGRAM);
        store.update("UPDATE users SET telegram_id = ? WHERE username = 'admin'", TELEGRAM);
        assertSavedTitleIsHidden(inbox, save, cancel);
    }

    @Test
    void savedReplayDoesNotReadTitleFromAChangedOrDeletedSource() {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        String save = button(shown(inbox, 56, "Исходное название").getFirst(), "Сохранить себе");
        inbox.onCallback("private", TELEGRAM, save);
        long itemId = onlyItem();
        long adminId = ((Number) store.userByUsername("admin").get("id")).longValue();
        store.update("UPDATE items SET user_id = ?, title = ? WHERE id = ?", adminId, "Чужой заголовок", itemId);

        assertEquals("Карточка уже сохранена.", inbox.onCallback("private", TELEGRAM, save).text());
        store.update("DELETE FROM items WHERE id = ?", itemId);
        assertEquals("Карточка уже сохранена.", inbox.onCallback("private", TELEGRAM, save).text());
        assertEquals(0, items());
    }

    private void assertSavedTitleIsHidden(PhotoInbox inbox, String save, String cancel) {
        for (PhotoInbox.Outcome response : List.of(
                inbox.onCallback("private", TELEGRAM, save),
                inbox.onCallback("private", TELEGRAM, cancel),
                shown(inbox, 55, "").getFirst())) {
            assertTrue(response.text().contains("неактивна"));
            assertFalse(response.text().contains("Исходное название"));
            assertFalse(response.text().contains("Новый приватный заголовок"));
        }
    }

    @Test
    void parallelPressesCreateOneCard() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome outcome = shown(inbox, 17, "Гонка").get(0);
        String data = button(outcome, "Сохранить себе");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            var left = pool.submit(() -> {
                go.await();
                return inbox.onCallback("private", TELEGRAM, data);
            });
            var right = pool.submit(() -> {
                go.await();
                return inbox.onCallback("private", TELEGRAM, data);
            });
            go.countDown();
            left.get();
            right.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, items());
        assertEquals(1, photos());
    }

    @Test
    void routesKeepRegistrationAndSeparatePhotoFromLinks() {
        assertEquals(TelegramRoutes.Kind.START,
                TelegramRoutes.classify("private", "/start token", "", false, false, false));
        assertEquals(TelegramRoutes.Kind.PHOTO,
                TelegramRoutes.classify("private", "", "", true, false, true));
        assertEquals(TelegramRoutes.Kind.PHOTO_LINK,
                TelegramRoutes.classify("private", "", "https://shop.test/a", true, false, true));
        assertEquals(TelegramRoutes.Kind.ALBUM,
                TelegramRoutes.classify("private", "", "", true, true, false, true, false));
        assertEquals(TelegramRoutes.Kind.TITLE_REPLY,
                TelegramRoutes.classify("private", "Чай", "", false, false, false, true, true));
        assertEquals(TelegramRoutes.Kind.UNBOUND_PHOTO,
                TelegramRoutes.classify("private", "", "этикетка", true, false, false));
        assertEquals(TelegramRoutes.Kind.TEXT_LINK,
                TelegramRoutes.classify("private", "https://shop.test/a", "", false, false, false, true, true));
        assertEquals(TelegramRoutes.Kind.OTHER,
                TelegramRoutes.classify("private", "/starter", "", false, false, false, true, true));
        assertEquals(TelegramRoutes.Kind.OTHER,
                TelegramRoutes.classify("private", "", "", false, false, false, true, true));
        assertEquals(TelegramRoutes.Kind.OTHER,
                TelegramRoutes.classify("group", "/start token", "", false, false, false));
    }

    @Test
    void groupCallbacksNeverReachThePhotoOrLinkHandlers() {
        PhotoInbox photoHandler = mock(PhotoInbox.class);
        LinkInbox linkHandler = mock(LinkInbox.class);
        TelegramBot tested = new TelegramBot(store, linkHandler, photoHandler, mock(TelegramLinks.class),
                JSON, "");
        var message = Map.of("chat", Map.of("id", -901, "type", "supergroup"));
        for (String action : List.of("f:v:1", "f:s:1:0", "f:s:1:0:2", "f:x:1", "s:1")) {
            tested.acceptUpdate(Map.of("callback_query",
                    Map.of("from", Map.of("id", TELEGRAM), "message", message, "data", action)));
        }
        verifyNoInteractions(photoHandler, linkHandler);
    }

    @Test
    void explicitPhotoReplyAndItsReplayOnlyNameTheOriginalDraft() {
        startDispatcher(UNAVAILABLE);
        Map<String, Object> earlier = photoMessage(72, CHAT, TELEGRAM, "");
        dispatch(200, earlier);
        dispatch(201, photoMessage(73, CHAT, TELEGRAM, ""));
        dispatch(200, earlier); // replay the photo after a newer photo has arrived

        startDispatcher(UNAVAILABLE);
        Map<String, Object> reply = Map.of("text", "Первое фото", "reply_to_message", earlier);
        dispatch(202, reply);
        dispatch(202, reply);
        assertEquals("Первое фото", store.photoDraftByUpdate(200).title());
        assertEquals(Long.valueOf(202), store.photoDraftByUpdate(200).titleUpdateId());
        assertEquals("", store.photoDraftByUpdate(201).title());
        assertTrue(store.photoDraftByUpdate(201).awaitingTitle());

        dispatch(203, Map.of("text", "Другое название", "reply_to_message", earlier));
        dispatch(204, Map.of("text", "Второе фото"));
        assertEquals("Первое фото", store.photoDraftByUpdate(200).title());
        assertEquals("Второе фото", store.photoDraftByUpdate(201).title());
        assertFalse(store.photoDraftByUpdate(201).awaitingTitle());
        assertEquals(2, store.queryForList("SELECT id FROM photo_drafts", List.of()).size());
    }

    @Test
    void unsuitableExplicitRepliesLeaveThePendingDraftUntouched() {
        startDispatcher(UNAVAILABLE);
        Map<String, Object> cancelled = photoMessage(72, CHAT, TELEGRAM, "");
        Map<String, Object> expired = photoMessage(73, CHAT, TELEGRAM, "");
        Map<String, Object> captioned = photoMessage(74, CHAT, TELEGRAM, "Подпись");
        Map<String, Object> otherChat = photoMessage(75, CHAT + 1, TELEGRAM, "");
        dispatch(200, cancelled);
        dispatch(201, Map.of("text", "/cancel"));
        dispatch(202, expired);
        store.update("UPDATE photo_drafts SET expires_at = 0 WHERE update_id = ?", 202);
        dispatch(203, captioned);
        dispatch(204, otherChat);
        dispatch(205, photoMessage(76, CHAT, TELEGRAM, ""));

        Map<String, Object> botKeyboard = Map.of("message_id", 77, "from", Map.of("id", 100, "is_bot", true),
                "chat", Map.of("id", CHAT, "type", "private"), "text", "Напишите название.");
        long replyUpdate = 210;
        for (Map<String, Object> original : List.of(cancelled, expired, captioned, otherChat,
                photoMessage(75, CHAT, TELEGRAM, ""), botKeyboard)) {
            dispatch(replyUpdate++, Map.of("text", "Не подходящее название", "reply_to_message", original));
            assertEquals("", store.photoDraftByUpdate(205).title());
            assertTrue(store.photoDraftByUpdate(205).awaitingTitle());
        }
        dispatch(replyUpdate++, Map.of("text", "Ответ из другого чата", "external_reply", Map.of("message_id", 76)));
        assertEquals("", store.photoDraftByUpdate(205).title());
        dispatch(replyUpdate++, Map.of("text", "Без ссылки на оригинал", "reply_to_message", Map.of()));
        assertEquals("", store.photoDraftByUpdate(205).title());

        dispatch(replyUpdate, Map.of("text", "Обычное название"));
        assertEquals("Обычное название", store.photoDraftByUpdate(205).title());
        assertEquals("Подпись", store.photoDraftByUpdate(203).title());
        assertEquals("", store.photoDraftByUpdate(204).title());
    }

    @Test
    void explicitReplyCannotTitleADraftFromThePreviousBinding() {
        startDispatcher(UNAVAILABLE);
        Map<String, Object> previous = photoMessage(72, CHAT, TELEGRAM, "");
        dispatch(200, previous);
        store.update("UPDATE users SET telegram_id = NULL WHERE telegram_id = ?", TELEGRAM);
        store.update("UPDATE users SET telegram_id = ? WHERE username = 'admin'", TELEGRAM);
        dispatch(201, photoMessage(73, CHAT, TELEGRAM, ""));

        dispatch(202, Map.of("text", "Другой владелец", "reply_to_message", previous));
        assertEquals("", store.photoDraftByUpdate(200).title());
        assertEquals("", store.photoDraftByUpdate(201).title());
        assertTrue(store.photoDraftByUpdate(201).awaitingTitle());
    }

    @Test
    void explicitReplyCanReplaceEarlierRecognitionWithoutAnyPendingTitle() {
        startDispatcher(SUGGEST);
        Map<String, Object> earlier = photoMessage(72, CHAT, TELEGRAM, "");
        dispatch(200, earlier);
        long draftId = store.photoDraftByUpdate(200).id();
        dispatch(201, photoMessage(73, CHAT, TELEGRAM, ""));
        dispatcher.acceptUpdate(Map.of("update_id", 202, "callback_query", Map.of(
                "from", Map.of("id", TELEGRAM), "message", earlier, "data", "f:v:" + draftId)));
        dispatch(203, Map.of("text", "/cancel"));
        assertFalse(store.photoDraftByUpdate(200).awaitingTitle());
        assertEquals("Да Хун Пао", store.photoDraftByUpdate(200).title());

        dispatch(204, Map.of("text", "Название вручную", "reply_to_message", earlier));
        assertEquals("Название вручную", store.photoDraftByUpdate(200).title());
        assertEquals("cancelled", store.photoDraftByUpdate(201).status());
    }

    private void startDispatcher(LabelReader reader) {
        stopDispatcher();
        dispatcher = spy(new TelegramBot(store, mock(LinkInbox.class), inbox(reader), mock(TelegramLinks.class),
                JSON, ""));
        doReturn(JPEG).when(dispatcher).downloadPhoto("photo");
    }

    private static Map<String, Object> photoMessage(long messageId, long chatId, long telegramId, String caption) {
        return Map.of("message_id", messageId, "caption", caption,
                "photo", List.of(Map.of("file_id", "photo")),
                "from", Map.of("id", telegramId), "chat", Map.of("id", chatId, "type", "private"));
    }

    private void dispatch(long updateId, Map<String, Object> content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("chat", Map.of("id", CHAT, "type", "private"));
        message.put("from", Map.of("id", TELEGRAM));
        message.put("message_id", updateId - 120);
        message.putAll(content);
        dispatcher.acceptUpdate(Map.of("update_id", updateId, "message", message));
    }

    @Test
    void oldRegistrationAcceptsLoginThenCode() throws Exception {
        registerAndConfirm("mira", false);
    }

    @Test
    void deletingAccountRemovesBothCardAndDraftFiles() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome saved = shown(inbox, 1, "Сохранил").getFirst();
        inbox.onCallback("private", TELEGRAM, button(saved, "Сохранить себе"));
        shown(inbox, 2, "Открытый черновик");
        var savedDraft = store.photoDraftByUpdate(1);
        var openDraft = store.photoDraftByUpdate(2);
        assertArrayEquals(JPEG, uploads.read(savedDraft.filename()));
        assertArrayEquals(JPEG, uploads.read(openDraft.filename()));

        Cookie admin = login("admin", "admin123");
        mockMvc.perform(delete("/api/admin/users/" + openDraft.userId()).cookie(admin))
                .andExpect(status().isOk());

        assertNull(store.photoDraftByUpdate(1));
        assertNull(store.photoDraftByUpdate(2));
        assertNull(store.itemById(savedDraft.itemId()));
        assertThrows(ApiException.class, () -> uploads.read(savedDraft.filename()));
        assertThrows(ApiException.class, () -> uploads.read(openDraft.filename()));
    }

    @Test
    void oldRegistrationAcceptsCodeThenLogin() throws Exception {
        registerAndConfirm("nils", true);
    }

    @Test
    void activeAccountLinksOnceAndDoesNotChangeRole() throws Exception {
        Cookie admin = login("admin", "admin123");
        String token = tokenOf(admin);
        bot.acceptUpdate(textUpdate(19, -77, 9001L, "/start " + token, "supergroup"));
        assertEquals(null, store.userByUsername("admin").get("telegram_id"));
        assertEquals(null, store.linkToken(token).usedAt());
        bot.acceptUpdate(textUpdate(20, 77, 9001L, "/start " + token));
        Map<String, Object> linked = store.userByUsername("admin");
        assertEquals(9001L, ((Number) linked.get("telegram_id")).longValue());
        assertEquals("admin", linked.get("role"));
        assertEquals(1, ((Number) linked.get("is_active")).intValue());

        bot.acceptUpdate(textUpdate(21, 77, 9001L, "/start " + token));
        assertEquals(9001L, ((Number) store.userByUsername("admin").get("telegram_id")).longValue());

        mockMvc.perform(post("/api/auth/telegram-link").cookie(admin))
                .andExpect(status().isConflict());
    }

    @Test
    void expiredAndForeignTokenDoNotBind() throws Exception {
        Cookie admin = login("admin", "admin123");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "username", "manual", "password", "secret1", "display_name", "Вручную"))))
                .andExpect(status().isOk());
        Cookie manual = login("manual", "secret1");
        String token = tokenOf(manual);
        store.update("UPDATE telegram_link_tokens SET expires_at = 0 WHERE token = ?", token);
        bot.acceptUpdate(textUpdate(22, 88, 9100L, "/start " + token));
        assertEquals(null, store.userByUsername("manual").get("telegram_id"));
        assertEquals("user", store.userByUsername("manual").get("role"));
        assertEquals(1, ((Number) store.userByUsername("manual").get("is_active")).intValue());

        String fresh = tokenOf(manual);
        store.update("UPDATE users SET telegram_id = 9001 WHERE username = 'admin'");
        bot.acceptUpdate(textUpdate(24, 88, 9001L, "/start " + fresh));
        assertEquals(null, store.userByUsername("manual").get("telegram_id"));
        assertEquals(9001L, ((Number) store.userByUsername("admin").get("telegram_id")).longValue());
        assertEquals("user", store.userByUsername("manual").get("role"));
    }

    @Test
    void manualAccountCanLinkWithoutChangingRole() throws Exception {
        Cookie admin = login("admin", "admin123");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "username", "manual2", "password", "secret1", "display_name", "Вручную"))))
                .andExpect(status().isOk());
        Cookie manual = login("manual2", "secret1");
        String token = tokenOf(manual);
        bot.acceptUpdate(textUpdate(25, 89, 9200L, "/start " + token));
        Map<String, Object> user = store.userByUsername("manual2");
        assertEquals(9200L, ((Number) user.get("telegram_id")).longValue());
        assertEquals("user", user.get("role"));
        assertEquals(1, ((Number) user.get("is_active")).intValue());
    }

    @Test
    void deactivatedAccountCannotConsumeAnOutstandingLink() throws Exception {
        String token = tokenOf(user("manual3"));
        store.update("UPDATE users SET is_active = 0 WHERE username = 'manual3'");
        bot.acceptUpdate(textUpdate(26, 9300, 9300, "/start " + token));
        assertEquals(null, store.userByUsername("manual3").get("telegram_id"));
        assertEquals(null, store.linkToken(token).usedAt());
    }

    @Test
    void sitePhotosStayReadableByCardRightsAndDraftsStayHidden() throws Exception {
        Cookie ada = login("ada", "secret1");
        long itemId = createItem(ada, "Сайт", true);
        long photoId = uploadPhoto(ada, itemId);
        String url = item(ada, itemId).path("photos").get(0).path("url").asText();
        mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")));
        mockMvc.perform(put("/api/items/" + itemId).cookie(ada)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "title", "Сайт", "tags", List.of("чай"), "is_public", false))))
                .andExpect(status().isOk());
        mockMvc.perform(get(url)).andExpect(status().isForbidden());
        mockMvc.perform(get(url).cookie(ada)).andExpect(status().isOk());
        mockMvc.perform(delete("/api/items/" + itemId + "/photos/" + photoId).cookie(ada))
                .andExpect(status().isOk());
        mockMvc.perform(get(url).cookie(ada)).andExpect(status().isNotFound());

        String hidden = uploads.saveBytes(JPEG);
        mockMvc.perform(get("/uploads/" + hidden)).andExpect(status().isNotFound());
    }

    @Test
    void photoUrlChecksCurrentCardAndSessionRights() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome prompt = shown(inbox, 52, "Только владелец").getFirst();
        String url = "/uploads/" + store.photoDraftByUpdate(52).filename();
        Cookie ada = login("ada", "secret1");
        mockMvc.perform(get(url).cookie(ada)).andExpect(status().isNotFound());

        inbox.onCallback("private", TELEGRAM, button(prompt, "Сохранить себе"));
        mockMvc.perform(get(url)).andExpect(status().isForbidden());
        mockMvc.perform(get(url).cookie(user("bob"))).andExpect(status().isForbidden());
        mockMvc.perform(get(url).cookie(login("admin", "admin123"))).andExpect(status().isOk());
        mockMvc.perform(get(url).cookie(ada))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentType(MediaType.IMAGE_JPEG))
                .andExpect(content().bytes(JPEG));
        store.update("UPDATE users SET token_version = token_version + 1 WHERE username = 'ada'");
        mockMvc.perform(get(url).cookie(ada)).andExpect(status().isForbidden());

        store.update("UPDATE items SET is_public = 1 WHERE id = ?", onlyItem());
        mockMvc.perform(get(url)).andExpect(status().isOk());
        store.update("UPDATE items SET is_public = 0 WHERE id = ?", onlyItem());
        mockMvc.perform(get(url)).andExpect(status().isForbidden());
    }

    @Test
    void privateCardStaysOutOfTheFeedAndPublicPhotoClosesAfterUnpublish() throws Exception {
        PhotoInbox inbox = inbox(UNAVAILABLE);
        PhotoInbox.Outcome hidden = shown(inbox, 30, "Секрет").get(0);
        inbox.onCallback("private", TELEGRAM, button(hidden, "Сохранить себе"));
        long ownerId = ((Number) store.userByUsername("ada").get("id")).longValue();
        Cookie bob = user("bob");
        mockMvc.perform(post("/api/users/" + ownerId + "/follow").cookie(bob)).andExpect(status().isOk());
        assertFalse(feedTitles(bob).contains("Секрет"));
        Cookie ada = login("ada", "secret1");
        assertTrue(myTitles(ada).contains("Секрет"));
        long privateId = onlyItem();
        mockMvc.perform(get("/api/items/" + privateId)).andExpect(status().isForbidden());
        String privateUrl = item(ada, privateId).path("photos").get(0).path("url").asText();
        mockMvc.perform(get(privateUrl)).andExpect(status().isForbidden());
        mockMvc.perform(get(privateUrl).cookie(ada)).andExpect(status().isOk());

        PhotoInbox.Outcome open = shown(inbox, 31, "Витрина").get(0);
        inbox.onCallback("private", TELEGRAM, button(open, "Опубликовать"));
        assertTrue(feedTitles(bob).contains("Витрина"));
        assertFalse(feedTitles(bob).contains("Секрет"));
        long publicId = ((Number) store.queryForList(
                "SELECT id FROM items WHERE title = 'Витрина'", List.of()).get(0).get("id")).longValue();
        mockMvc.perform(get("/api/items/" + publicId)).andExpect(status().isOk());
        String publicUrl = item(ada, publicId).path("photos").get(0).path("url").asText();
        mockMvc.perform(get(publicUrl)).andExpect(status().isOk());
        mockMvc.perform(put("/api/items/" + publicId).cookie(ada)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "title", "Витрина", "tags", List.of("чай"), "is_public", false))))
                .andExpect(status().isOk());
        mockMvc.perform(get(publicUrl)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/items/" + publicId)).andExpect(status().isForbidden());
    }

    private void registerAndConfirm(String username, boolean codeFirst) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "username", username, "password", "secret1", "display_name", username))))
                .andExpect(status().isOk())
                .andReturn();
        String code = JSON.readTree(created.getResponse().getContentAsString()).path("confirm_code").asText();
        assertFalse(code.isBlank());
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("username", username, "password", "secret1"))))
                .andExpect(status().isForbidden());
        long telegramId = 7000 + username.hashCode();
        long chatId = telegramId;
        bot.acceptUpdate(textUpdate(100 + username.hashCode(), chatId, telegramId, "/start"));
        if (codeFirst) {
            bot.acceptUpdate(textUpdate(200 + username.hashCode(), chatId, telegramId, code));
            bot.acceptUpdate(textUpdate(300 + username.hashCode(), chatId, telegramId, username));
        } else {
            bot.acceptUpdate(textUpdate(200 + username.hashCode(), chatId, telegramId, username));
            bot.acceptUpdate(textUpdate(300 + username.hashCode(), chatId, telegramId, code));
        }
        Map<String, Object> user = store.userByUsername(username);
        assertEquals(1, ((Number) user.get("is_active")).intValue());
        assertEquals("user", user.get("role"));
        assertEquals(telegramId, ((Number) user.get("telegram_id")).longValue());
        assertEquals(null, user.get("confirm_code"));
    }

    private PhotoInbox inbox(LabelReader reader) {
        return inbox(reader, Runnable::run, Runnable::run);
    }

    private PhotoInbox inbox(LabelReader reader, Executor deliveries, Executor recognition) {
        return new PhotoInbox(store, uploads, transactions, clock, reader, duplicates,
                deliveries, recognition, mock(ScheduledExecutorService.class));
    }

    private List<PhotoInbox.Outcome> shown(PhotoInbox inbox, long updateId, String caption) {
        List<PhotoInbox.Outcome> outcomes = new ArrayList<>();
        inbox.accept(updateId, CHAT, TELEGRAM, updateId + 1000, caption, JPEG, outcomes::add);
        return outcomes;
    }

    private static List<String> labels(PhotoInbox.Outcome outcome) {
        return outcome.keyboard().stream().flatMap(List::stream).map(PhotoInbox.Button::label).toList();
    }

    private static String button(PhotoInbox.Outcome outcome, String label) {
        return outcome.keyboard().stream().flatMap(List::stream)
                .filter(button -> button.label().equals(label))
                .findFirst()
                .orElseThrow()
                .data();
    }

    private static long draftId(String data) {
        return Long.parseLong(data.split(":")[2]);
    }

    private Map<String, Object> textUpdate(long updateId, long chatId, long telegramId, String text) {
        return textUpdate(updateId, chatId, telegramId, text, "private");
    }

    private Map<String, Object> textUpdate(long updateId, long chatId, long telegramId, String text, String chatType) {
        Map<String, Object> from = new LinkedHashMap<>();
        from.put("id", telegramId);
        from.put("username", "tg");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("text", text);
        message.put("chat", Map.of("id", chatId, "type", chatType));
        message.put("from", from);
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("update_id", updateId);
        update.put("message", message);
        return update;
    }

    private String tokenOf(Cookie cookie) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/telegram-link").cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        String url = JSON.readTree(result.getResponse().getContentAsString()).path("url").asText();
        assertTrue(url.startsWith("https://t.me/like_it_test?start="));
        return url.substring(url.indexOf("start=") + "start=".length());
    }

    private Cookie user(String username) throws Exception {
        Cookie admin = login("admin", "admin123");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "username", username, "password", "secret1", "display_name", username))))
                .andExpect(status().isOk());
        return login(username, "secret1");
    }

    private Cookie login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        String header = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        return new Cookie("token", header.substring("token=".length(), header.indexOf(';')));
    }

    private long createItem(Cookie cookie, String title, boolean isPublic) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/items").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "title", title, "tags", List.of("чай"), "is_public", isPublic))))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString()).path("item").path("id").asLong();
    }

    private long uploadPhoto(Cookie cookie, long itemId) throws Exception {
        MockMultipartFile file = new MockMultipartFile("photos", "label.png", "image/png", VisionImages.PROBE_PNG);
        MvcResult result = mockMvc.perform(multipart("/api/items/" + itemId + "/photos").file(file).cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString()).path("photos").get(0).path("id").asLong();
    }

    private JsonNode item(Cookie cookie, long id) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/items/" + id).cookie(cookie)).andExpect(status().isOk()).andReturn();
        return JSON.readTree(result.getResponse().getContentAsString()).path("item");
    }

    private List<String> feedTitles(Cookie cookie) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/feed").cookie(cookie)).andExpect(status().isOk()).andReturn();
        return titles(JSON.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("items"));
    }

    private List<String> myTitles(Cookie cookie) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/items").cookie(cookie)).andExpect(status().isOk()).andReturn();
        return titles(JSON.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("items"));
    }

    private static List<String> titles(JsonNode items) {
        List<String> titles = new ArrayList<>();
        items.forEach(item -> titles.add(item.path("title").asText()));
        return titles;
    }

    private int items() {
        return store.queryForList("SELECT id FROM items", List.of()).size();
    }

    private int photos() {
        return store.queryForList("SELECT id FROM photos", List.of()).size();
    }

    private long fileCount() throws java.io.IOException {
        try (var files = Files.list(TEMP_DIR.resolve("uploads"))) {
            return files.count();
        }
    }

    private int publicity() {
        return ((Number) store.itemById(onlyItem()).get("is_public")).intValue();
    }

    private long onlyItem() {
        return ((Number) store.queryForList("SELECT id FROM items", List.of()).get(0).get("id")).longValue();
    }

    private static Path createTemp() {
        try {
            return Files.createTempDirectory("like-it-photo");
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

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
