package ru.likeit.web;

import java.time.Duration;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final Store store;
    private final JwtService jwtService;
    private final PasswordHasher hasher;

    public AuthController(Store store, JwtService jwtService, PasswordHasher hasher) {
        this.store = store;
        this.jwtService = jwtService;
        this.hasher = hasher;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body, HttpServletResponse response) {
        String username = str(body.get("username")).trim();
        String password = str(body.get("password"));
        if (username.isEmpty() || password.isEmpty()) {
            throw new ApiException(400, "Введите логин и пароль");
        }
        Map<String, Object> user = store.userByUsername(username);
        if (user == null
                || ((Number) user.get("is_active")).intValue() == 0
                || !hasher.verify(password, (String) user.get("password_hash"))) {
            throw new ApiException(401, "Неверный логин или пароль");
        }
        String token = jwtService.sign(((Number) user.get("id")).longValue(), (String) user.get("username"));
        ResponseCookie cookie = ResponseCookie.from("token", token)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ofDays(30))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return Map.of("user", store.userDto(user));
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from("token", "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        return Map.of("user", store.userDto(user));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
