package com.janmeterai.service.janmeteraiservice.service;

import com.janmeterai.service.janmeteraiservice.model.WorkNewsModels.NewsArticle;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Component
public class GdeltNewsClient {
    private static final DateTimeFormatter REQUEST_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private final RestClient client;
    private final ObjectMapper json;
    private final String endpoint;
    private final int maxRecords;

    public GdeltNewsClient(ObjectMapper json,
                           @Value("${janmeter.work-news.gdelt-url:https://api.gdeltproject.org/api/v2/doc/doc}") String endpoint,
                           @Value("${janmeter.work-news.max-articles-per-window:50}") int maxRecords) {
        this.client = RestClient.create();
        this.json = json;
        this.endpoint = endpoint;
        this.maxRecords = Math.max(1, Math.min(250, maxRecords));
    }

    public List<NewsArticle> search(LocalDate start, LocalDate end) {
        String query = "(project OR scheme OR inaugurated OR launched OR sanctioned OR constructed OR infrastructure OR development) sourcecountry:IN";
        URI uri = UriComponentsBuilder.fromUriString(endpoint)
                .queryParam("query", query)
                .queryParam("mode", "artlist")
                .queryParam("maxrecords", maxRecords)
                .queryParam("format", "json")
                .queryParam("sort", "datedesc")
                .queryParam("startdatetime", start.atStartOfDay().format(REQUEST_DATE))
                .queryParam("enddatetime", end.plusDays(1).atStartOfDay().minusSeconds(1).format(REQUEST_DATE))
                .build().encode().toUri();
        String body = client.get().uri(uri).retrieve().body(String.class);
        if (body == null || body.isBlank()) return List.of();
        JsonNode root = json.readTree(body);
        JsonNode articles = root.path("articles");
        if (!articles.isArray()) return List.of();
        List<NewsArticle> result = new ArrayList<>();
        for (JsonNode article : articles) {
            String url = text(article, "url");
            String title = text(article, "title");
            if (url.isBlank() || title.isBlank()) continue;
            try {
                String canonical = PublicArticleUrl.canonical(url);
                result.add(new NewsArticle(canonical, title, text(article, "domain"), text(article, "sourcecountry"),
                        text(article, "language"), nullable(article, "socialimage"), parseDate(text(article, "seendate"))));
            } catch (IllegalArgumentException ignored) {
                // GDELT can contain malformed or non-public URLs; they are intentionally skipped.
            }
        }
        return result;
    }

    private String text(JsonNode node, String field) { return node.path(field).asText("").trim(); }
    private String nullable(JsonNode node, String field) { String value = text(node, field); return value.isBlank() ? null : value; }
    private Instant parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        for (DateTimeFormatter formatter : List.of(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"), DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))) {
            try { return LocalDateTime.parse(value, formatter).toInstant(ZoneOffset.UTC); } catch (RuntimeException ignored) {}
        }
        try { return Instant.parse(value); } catch (RuntimeException ignored) { return null; }
    }
}
