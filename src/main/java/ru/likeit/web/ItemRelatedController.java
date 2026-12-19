package ru.likeit.web;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.ItemRelatedStore;
import ru.likeit.data.ItemRelatedStore.CardSummary;

@RestController
public class ItemRelatedController {
    private final ItemRelatedStore related;

    public ItemRelatedController(ItemRelatedStore related) {
        this.related = related;
    }

    @GetMapping("/api/items/{id:[0-9]+}/related")
    public Map<String, List<CardSummary>> list(@PathVariable long id, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        return Map.of("items", related.findForPublishedItem(id));
    }
}
