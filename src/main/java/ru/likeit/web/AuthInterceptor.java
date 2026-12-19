package ru.likeit.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import ru.likeit.data.Store;

/**
 * Разбирает JWT из cookie и кладёт текущего пользователя в атрибут запроса.
 * Публичные эндпоинты входа/регистрации допускают анонимов, публичные GET
 * (карточки, профили и подборки по ссылке) — тоже. Остальные /api/** требуют входа,
 * /api/admin/** — роли admin.
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    public static final String USER_ATTR = "currentUser";

    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/auth/login", "/api/auth/register", "/api/auth/bind-code", "/api/auth/bind-status", "/api/health");

    private final JwtService jwtService;
    private final Store store;
    private final ObjectMapper mapper;

    public AuthInterceptor(JwtService jwtService, Store store, ObjectMapper mapper) {
        this.jwtService = jwtService;
        this.store = store;
        this.mapper = mapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        Map<String, Object> user = authenticate(request);
        request.setAttribute(USER_ATTR, user);

        String path = request.getRequestURI();
        if (PUBLIC_PATHS.contains(path)) return true;
        if ("GET".equals(request.getMethod()) && path.matches("/api/items/[0-9]+/related")) return true;
        // Публичное чтение по ссылке открывается даже без входа
        if ("GET".equalsIgnoreCase(request.getMethod())
                && (path.matches("/api/items/\\d+") || path.matches("/api/users/[^/]+")
                    || CollectionController.isPublicPath(path))) {
            return true;
        }
        if (user == null) return deny(response, 401, "Требуется вход");
        if (path.startsWith("/api/admin") && !"admin".equals(user.get("role"))) {
            return deny(response, 403, "Доступно только администратору");
        }
        return true;
    }

    /** Активный пользователь по cookie или null. Тот же разбор, что у /api. */
    public Map<String, Object> authenticate(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (!"token".equals(cookie.getName())) continue;
            JwtService.Session session = jwtService.parseSession(cookie.getValue());
            if (session == null) continue;
            Map<String, Object> candidate = store.userById(session.userId());
            if (candidate == null || ((Number) candidate.get("is_active")).intValue() != 1) continue;
            int dbVersion = ((Number) candidate.get("token_version")).intValue();
            if (tokenStillValid(session.tokenVersion(), dbVersion)) return candidate;
        }
        return null;
    }

    private boolean deny(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(mapper.writeValueAsString(Map.of("error", message)));
        return false;
    }

    /**
     * Cookie без ver — вход до появления версии токена. Их не рвём, пока пароль
     * ни разу не меняли и в базе всё ещё 0. После смены пароля версия растёт,
     * и старая cookie перестаёт подходить.
     */
    static boolean tokenStillValid(Integer tokenVersion, int dbVersion) {
        if (tokenVersion == null) return dbVersion == 0;
        return tokenVersion == dbVersion;
    }

    /** Текущий пользователь или null (аноним). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> currentUser(HttpServletRequest request) {
        return (Map<String, Object>) request.getAttribute(USER_ATTR);
    }
}
