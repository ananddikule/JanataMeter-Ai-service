package com.janmeterai.service.janmeteraiservice.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

@Component
public class ArticleTextClient {
    private static final Pattern REMOVE_BLOCKS = Pattern.compile("(?is)<(script|style|noscript|svg|iframe)[^>]*>.*?</\\1>");
    private static final Pattern TAGS = Pattern.compile("(?s)<[^>]+>");
    private final HttpClient client;
    private final int maxBytes;

    public ArticleTextClient(@Value("${janmeter.work-news.article-max-bytes:1500000}") int maxBytes) {
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        this.maxBytes = Math.max(100_000, Math.min(5_000_000, maxBytes));
    }

    public String fetch(String value) {
        URI uri = PublicArticleUrl.validate(value);
        for (int redirects = 0; redirects <= 3; redirects++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(25))
                        .header("User-Agent", "JanMeterWorkResearch/1.0")
                        .header("Accept", "text/html,application/xhtml+xml;q=0.9,text/plain;q=0.8")
                        .header("Accept-Encoding", "identity").GET().build();
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    String location = response.headers().firstValue("location").orElseThrow();
                    response.body().close();
                    uri = PublicArticleUrl.validate(uri.resolve(location).toString());
                    continue;
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalStateException("Article returned HTTP " + response.statusCode());
                String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase();
                if (!(contentType.contains("html") || contentType.contains("text/plain"))) throw new IllegalStateException("Article is not readable text");
                byte[] bytes;
                try (InputStream input = response.body()) { bytes = input.readNBytes(maxBytes + 1); }
                if (bytes.length > maxBytes) throw new IllegalStateException("Article exceeds processing limit");
                return clean(new String(bytes, StandardCharsets.UTF_8));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Article download interrupted", exception);
            } catch (Exception exception) {
                throw new IllegalStateException("Article could not be downloaded", exception);
            }
        }
        throw new IllegalStateException("Article redirected too many times");
    }

    private String clean(String html) {
        String text = REMOVE_BLOCKS.matcher(html).replaceAll(" ");
        text = TAGS.matcher(text).replaceAll(" ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
        text = text.replaceAll("\\s+", " ").trim();
        if (text.length() < 300) throw new IllegalStateException("Article does not contain enough readable text");
        return text.length() > 80_000 ? text.substring(0, 80_000) : text;
    }
}
