package ru.likeit.link;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Одна реальная карточка каждого магазина. В обычный прогон не входит:
 * LIKE_IT_LIVE_PREVIEW=1. Обход капчи и подмена браузера здесь не делаются.
 */
@EnabledIfEnvironmentVariable(named = "LIKE_IT_LIVE_PREVIEW", matches = "1")
class LivePreviewTest {

    @Test
    void onePublicCardFromEachMarketplace() {
        LinkPreviewService service = new LinkPreviewService(new SafeHttp(new SystemLookup(), new SocketExchange()));
        String[] urls = {
                "https://ozon.ru/t/WAgbnRX",
                "https://www.wildberries.ru/catalog/225945684/detail.aspx",
                "https://market.yandex.ru/card/chay-chernyy-tm-mabrok---slon-krupnolistovoy-standart-opa-zhest-098-400-g/4690093766",
        };
        for (String url : urls) {
            LinkPreview preview = service.preview(url);
            String title = preview.title() == null ? "" : preview.title();
            String description = preview.description() == null ? "" : preview.description();
            int imageBytes = preview.image() == null ? 0 : preview.image().length;
            System.out.println("LIVE url=" + url
                    + " fetched=" + preview.fetched()
                    + " error=" + preview.error()
                    + " title=" + clip(title)
                    + " description=" + clip(description)
                    + " image=" + preview.imageStatus()
                    + " imageError=" + preview.imageError()
                    + " imageBytes=" + imageBytes);
        }
    }

    private static String clip(String value) {
        String collapsed = value.replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= 160) return collapsed;
        return collapsed.substring(0, 160);
    }
}
