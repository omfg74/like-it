package ru.likeit;

import java.time.Clock;

import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import ru.likeit.data.Store;
import ru.likeit.web.PasswordHasher;

@SpringBootApplication
public class LikeItApplication {

    public static void main(String[] args) {
        SpringApplication.run(LikeItApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Стартовый администратор, если пользователей ещё нет. */
    @Bean
    ApplicationRunner seedAdmin(Store store, PasswordHasher hasher) {
        return args -> store.seedAdminIfEmpty(hasher);
    }
}
