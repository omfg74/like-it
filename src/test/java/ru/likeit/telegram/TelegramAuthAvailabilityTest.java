package ru.likeit.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;

import ru.likeit.data.Store;
import ru.likeit.web.ApiException;
import ru.likeit.web.AuthController;
import ru.likeit.web.JwtService;
import ru.likeit.web.PasswordHasher;

class TelegramAuthAvailabilityTest {
    @Test
    void usernamePropertyAloneDoesNotAllowRegistrationOrBinding() {
        Store store = mock(Store.class);
        TelegramLinks accountLinks = mock(TelegramLinks.class);
        PasswordHasher hasher = mock(PasswordHasher.class);
        new ApplicationContextRunner()
                .withUserConfiguration(TelegramBot.class)
                .withBean(Store.class, () -> store)
                .withBean(TelegramLinks.class, () -> accountLinks)
                .withBean(LinkInbox.class, () -> mock(LinkInbox.class))
                .withBean(PhotoInbox.class, () -> mock(PhotoInbox.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("app.telegram.bot-token=", "app.telegram.bot-username=pretend_bot")
                .run(context -> {
                    TelegramBot bot = context.getBean(TelegramBot.class);
                    assertFalse(bot.isConfigured());
                    assertNull(bot.botUsername());
                    clearInvocations(store, accountLinks); // Ignore Spring bean lifecycle calls.
                    var auth = new AuthController(store, mock(JwtService.class), hasher, bot, accountLinks);
                    var credentials = Map.<String, Object>of("username", "user", "password", "password");

                    assertEquals(503, assertThrows(ApiException.class, () -> auth.register(credentials)).getStatus());
                    assertEquals(503, assertThrows(ApiException.class, () -> auth.bindCode(credentials)).getStatus());
                    assertEquals(503, assertThrows(ApiException.class,
                            () -> auth.telegramLink(new MockHttpServletRequest())).getStatus());
                    verifyNoInteractions(store, hasher, accountLinks);
                });
    }
}
