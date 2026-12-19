package ru.likeit.data;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

/** Непривязанные к распознаванию подсказки по названию уже сохранённых своих карточек. */
@Service
public class ItemDuplicateService {

    private static final int MAX_SUGGESTIONS = 5;
    private static final int PAGE_SIZE = 128;
    private static final String OWN_TITLES = "SELECT id, title FROM items WHERE user_id = ?";
    private static final String PAGE_ORDER = " ORDER BY id DESC LIMIT ?";

    // Пунктуацию между цифрами и дефис перед числом сохраняем: «1.5», «15» и «-15» различаются.
    private static final Pattern TITLE_SEPARATORS = Pattern.compile(
            "[\\s\\p{Pi}\\p{Pf}\\p{Ps}\\p{Pe}\"!?;…]+"
                    + "|(?<!\\p{Nd})[.,:]|[.,:](?!\\p{Nd})"
                    + "|\\p{Pd}(?!\\p{Nd})"
                    + "|(?<!\\p{L})'|'(?!\\p{L})",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final Store store;

    public ItemDuplicateService(Store store) {
        this.store = store;
    }

    /**
     * userId берётся из уже проверенной сессии или подтверждённой привязки Telegram.
     * Результаты ранжируются по убыванию id; excludeId исключает только собственную карточку.
     * Пустое название не даёт подсказок. Ошибки чтения пробрасываются вызывающему коду.
     */
    public List<Suggestion> suggest(long userId, String title, Long excludeId) {
        if (title == null) return List.of();
        String normalized = normalize(title);
        if (normalized.codePoints().noneMatch(Character::isLetterOrDigit)) return List.of();

        List<Suggestion> matches = new ArrayList<>(MAX_SUGGESTIONS);
        Long beforeId = null;
        List<Map<String, Object>> page;
        do {
            page = ownTitlePage(userId, beforeId);
            for (Map<String, Object> row : page) {
                long id = ((Number) row.get("id")).longValue();
                beforeId = id;
                if (excludeId != null && id == excludeId) continue;

                String originalTitle = (String) row.get("title");
                if (normalized.equals(normalize(originalTitle))) {
                    matches.add(new Suggestion(id, originalTitle));
                    if (matches.size() == MAX_SUGGESTIONS) return List.copyOf(matches);
                }
            }
        } while (page.size() == PAGE_SIZE);
        return List.copyOf(matches);
    }

    private List<Map<String, Object>> ownTitlePage(long userId, Long beforeId) {
        if (beforeId == null) {
            return store.queryForList(OWN_TITLES + PAGE_ORDER, List.of(userId, PAGE_SIZE));
        }
        return store.queryForList(OWN_TITLES + " AND id < ?" + PAGE_ORDER, List.of(userId, beforeId, PAGE_SIZE));
    }

    private static String normalize(String title) {
        String lowercase = Normalizer.normalize(title, Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT)
                .replace('’', '\'');
        String separated = TITLE_SEPARATORS.matcher(lowercase).replaceAll(" ");
        return WHITESPACE.matcher(separated).replaceAll(" ").strip();
    }

    public record Suggestion(long id, String title) {
    }
}
