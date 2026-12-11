package com.janmeterai.service.janmeteraiservice.service;

import com.janmeterai.service.janmeteraiservice.model.WorkNewsModels.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = "janmeter.work-news.enabled", havingValue = "true")
public class WorkNewsDiscoveryWorker {
    private static final Logger log = LoggerFactory.getLogger(WorkNewsDiscoveryWorker.class);
    private static final String CURSOR = "GDELT_INDIA_PUBLIC_WORKS";
    private static final Set<String> STATUSES = Set.of("PLANNED", "IN_PROGRESS", "ON_TRACK", "DELAYED", "ON_HOLD", "COMPLETED", "CANCELLED");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final GdeltNewsClient news;
    private final ArticleTextClient articles;
    private final GraniteWorkExtractor extractor;
    private final int lookbackYears;
    private final BigDecimal minimumConfidence;
    private final String searchTopic;
    private final String processTopic;

    public WorkNewsDiscoveryWorker(JdbcTemplate jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
                                   ObjectMapper json, GdeltNewsClient news, ArticleTextClient articles,
                                   GraniteWorkExtractor extractor,
                                   @Value("${janmeter.work-news.lookback-years:10}") int lookbackYears,
                                   @Value("${janmeter.work-news.minimum-confidence:0.60}") BigDecimal minimumConfidence,
                                   @Value("${janmeter.work-news.search-topic:janmeter.work-news.search.v1}") String searchTopic,
                                   @Value("${janmeter.work-news.process-topic:janmeter.work-news.process.v1}") String processTopic) {
        this.jdbc = jdbc; this.tx = tx; this.kafka = kafka; this.json = json; this.news = news; this.articles = articles;
        this.extractor = extractor; this.lookbackYears = Math.max(1, Math.min(20, lookbackYears));
        this.minimumConfidence = minimumConfidence.max(BigDecimal.ZERO).min(BigDecimal.ONE);
        this.searchTopic = searchTopic; this.processTopic = processTopic;
    }

    @Scheduled(initialDelayString = "20s", fixedDelayString = "10m")
    public void initialize() {
        jdbc.update("""
                INSERT INTO janmeter_work_news_cursor(cursor_key,next_window_end)
                VALUES(?,CURRENT_DATE) ON CONFLICT(cursor_key) DO NOTHING
                """, CURSOR);
    }

    @Scheduled(initialDelayString = "30s", fixedDelayString = "${janmeter.work-news.search-delay:6s}")
    public void enqueueSearch() {
        SearchJob job = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT cursor_key,next_window_end,history_complete FROM janmeter_work_news_cursor
                    WHERE cursor_key=? AND next_search_at<=CURRENT_TIMESTAMP
                      AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
                    FOR UPDATE SKIP LOCKED
                    """, CURSOR);
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.getFirst();
            boolean complete = Boolean.TRUE.equals(row.get("history_complete"));
            LocalDate end = complete ? LocalDate.now(ZoneOffset.UTC) : ((java.sql.Date) row.get("next_window_end")).toLocalDate();
            LocalDate start = complete ? end.minusDays(2) : end;
            String token = UUID.randomUUID().toString();
            jdbc.update("UPDATE janmeter_work_news_cursor SET status='QUEUED',lease_token=?,lease_until=CURRENT_TIMESTAMP+INTERVAL '10 minutes',updated_at=CURRENT_TIMESTAMP WHERE cursor_key=?", token, CURSOR);
            return new SearchJob(CURSOR, start, end, token);
        });
        if (job == null) return;
        try {
            kafka.send(searchTopic, job.cursorKey(), json.writeValueAsString(job)).get(10, TimeUnit.SECONDS);
        } catch (Exception exception) {
            jdbc.update("UPDATE janmeter_work_news_cursor SET status='RETRY',last_error='News search queue unavailable',lease_token=NULL,lease_until=NULL,next_search_at=CURRENT_TIMESTAMP+INTERVAL '2 minutes' WHERE cursor_key=? AND lease_token=?", job.cursorKey(), job.leaseToken());
        }
    }

    @KafkaListener(topics = "${janmeter.work-news.search-topic:janmeter.work-news.search.v1}", groupId = "janmeter-work-news-search-v1",
            properties = {"max.poll.records=1", "max.poll.interval.ms=600000"})
    public void search(String payload) {
        SearchJob job = json.readValue(payload, SearchJob.class);
        if (jdbc.update("UPDATE janmeter_work_news_cursor SET status='SEARCHING' WHERE cursor_key=? AND lease_token=? AND status='QUEUED'", job.cursorKey(), job.leaseToken()) == 0) return;
        try {
            List<NewsArticle> found = news.search(job.windowStart(), job.windowEnd());
            tx.executeWithoutResult(status -> {
                for (NewsArticle article : found) upsertCandidate(article);
                LocalDate cutoff = LocalDate.now(ZoneOffset.UTC).minusYears(lookbackYears);
                boolean completedWindow = !job.windowStart().isAfter(cutoff);
                LocalDate nextEnd = completedWindow ? LocalDate.now(ZoneOffset.UTC) : job.windowStart().minusDays(1);
                String cursorStatus = completedWindow ? "COMPLETE" : "PENDING";
                String delay = completedWindow ? "1 day" : "6 seconds";
                jdbc.update("UPDATE janmeter_work_news_cursor SET next_window_end=?,history_complete=?,status=?,attempts=0,last_error=NULL,lease_token=NULL,lease_until=NULL,next_search_at=CURRENT_TIMESTAMP+(?::interval),updated_at=CURRENT_TIMESTAMP WHERE cursor_key=? AND lease_token=?",
                        java.sql.Date.valueOf(nextEnd), completedWindow, cursorStatus, delay, job.cursorKey(), job.leaseToken());
            });
        } catch (RuntimeException exception) {
            log.warn("Work news search deferred: {}", exception.getMessage());
            jdbc.update("UPDATE janmeter_work_news_cursor SET status='RETRY',attempts=attempts+1,last_error=?,lease_token=NULL,lease_until=NULL,next_search_at=CURRENT_TIMESTAMP+INTERVAL '10 minutes',updated_at=CURRENT_TIMESTAMP WHERE cursor_key=? AND lease_token=?",
                    concise(exception), job.cursorKey(), job.leaseToken());
        }
    }

    @Scheduled(initialDelayString = "45s", fixedDelayString = "${janmeter.work-news.process-delay:5s}")
    public void enqueueCandidate() {
        ProcessJob job = tx.execute(status -> {
            List<Long> ids = jdbc.queryForList("""
                    SELECT id FROM janmeter_work_news_candidate
                    WHERE status IN ('PENDING','RETRY') AND next_attempt_at<=CURRENT_TIMESTAMP
                      AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
                    ORDER BY published_at DESC NULLS LAST,id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, Long.class);
            if (ids.isEmpty()) return null;
            long id = ids.getFirst(); String token = UUID.randomUUID().toString();
            jdbc.update("UPDATE janmeter_work_news_candidate SET status='QUEUED',lease_token=?,lease_until=CURRENT_TIMESTAMP+INTERVAL '10 minutes',updated_at=CURRENT_TIMESTAMP WHERE id=?", token, id);
            return new ProcessJob(id, token);
        });
        if (job == null) return;
        try {
            kafka.send(processTopic, Long.toString(job.candidateId()), json.writeValueAsString(job)).get(10, TimeUnit.SECONDS);
        } catch (Exception exception) {
            jdbc.update("UPDATE janmeter_work_news_candidate SET status='RETRY',last_error='Article processing queue unavailable',lease_token=NULL,lease_until=NULL,next_attempt_at=CURRENT_TIMESTAMP+INTERVAL '2 minutes' WHERE id=? AND lease_token=?", job.candidateId(), job.leaseToken());
        }
    }

    @KafkaListener(topics = "${janmeter.work-news.process-topic:janmeter.work-news.process.v1}", groupId = "janmeter-work-news-process-v1",
            properties = {"max.poll.records=1", "max.poll.interval.ms=600000"})
    public void process(String payload) {
        ProcessJob job = json.readValue(payload, ProcessJob.class);
        if (jdbc.update("UPDATE janmeter_work_news_candidate SET status='PROCESSING' WHERE id=? AND lease_token=? AND status='QUEUED'", job.candidateId(), job.leaseToken()) == 0) return;
        Candidate candidate = jdbc.queryForObject("SELECT id,canonical_url,canonical_url_hash,article_title,source_name,image_url,published_at,attempts FROM janmeter_work_news_candidate WHERE id=?",
                (rs, row) -> new Candidate(rs.getLong("id"), rs.getString("canonical_url"), rs.getString("canonical_url_hash"), rs.getString("article_title"), rs.getString("source_name"), rs.getString("image_url"), timestamp(rs.getTimestamp("published_at")), rs.getInt("attempts")), job.candidateId());
        try {
            String articleText = articles.fetch(candidate.url());
            List<PoliticianCandidate> known = findKnownPoliticians(candidate.title() + " " + articleText);
            if (known.isEmpty()) {
                finishCandidate(job, "REJECTED", "No active JanMeter politician was named in the article");
                return;
            }
            NewsArticle source = new NewsArticle(candidate.url(), candidate.title(), candidate.sourceName(), null, null, candidate.imageUrl(), candidate.publishedAt());
            Extraction extraction = extractor.extract(source, articleText.length() > 48_000 ? articleText.substring(0, 48_000) : articleText, known);
            int accepted = tx.execute(status -> saveExtraction(candidate, extraction, known));
            finishCandidate(job, accepted > 0 ? "ACCEPTED" : "REJECTED", accepted > 0 ? null : "No sufficiently supported public work was found");
        } catch (RuntimeException exception) {
            int attempts = candidate.attempts() + 1;
            String state = attempts >= 3 ? "UNREADABLE" : "RETRY";
            long delay = Math.min(3600, 120L * (1L << Math.min(4, attempts)));
            jdbc.update("UPDATE janmeter_work_news_candidate SET status=?,attempts=?,last_error=?,lease_token=NULL,lease_until=NULL,next_attempt_at=CURRENT_TIMESTAMP+(? * INTERVAL '1 second'),updated_at=CURRENT_TIMESTAMP WHERE id=? AND lease_token=?",
                    state, attempts, concise(exception), delay, job.candidateId(), job.leaseToken());
        }
    }

    private int saveExtraction(Candidate candidate, Extraction extraction, List<PoliticianCandidate> known) {
        Map<String, PoliticianCandidate> politicians = known.stream().collect(Collectors.toMap(p -> normalize(p.name()), p -> p, (a, b) -> a, LinkedHashMap::new));
        int accepted = 0;
        for (WorkFact fact : extraction.works()) {
            BigDecimal confidence = fact.confidence() == null ? BigDecimal.ZERO : fact.confidence().max(BigDecimal.ZERO).min(BigDecimal.ONE);
            List<ResolvedPolitician> linked = fact.politicians().stream().map(p -> {
                PoliticianCandidate profile = politicians.get(normalize(p.name()));
                return profile == null ? null : new ResolvedPolitician(profile.id(), clean(p.role(), 150), Boolean.TRUE.equals(p.lead()));
            }).filter(Objects::nonNull).distinct().toList();
            if (confidence.compareTo(minimumConfidence) < 0 || linked.isEmpty()) continue;
            String key = workKey(fact, linked);
            Long workId = jdbc.queryForObject("""
                    INSERT INTO janmeter_work(title,category,status,location,description,progress_percent,approved_budget,spent_amount,currency,
                    start_date,target_date,completion_date,department,implementing_agency,contractor,funding_source,beneficiaries,
                    latest_update,latest_update_date,published,discovery_origin,review_status,discovery_confidence,discovery_key,discovered_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,FALSE,'NEWS_DISCOVERY','PENDING_REVIEW',?,?,CURRENT_TIMESTAMP)
                    ON CONFLICT(discovery_key) WHERE discovery_key IS NOT NULL DO UPDATE SET
                    latest_update=COALESCE(EXCLUDED.latest_update,janmeter_work.latest_update),
                    latest_update_date=GREATEST(EXCLUDED.latest_update_date,janmeter_work.latest_update_date),
                    discovery_confidence=GREATEST(EXCLUDED.discovery_confidence,janmeter_work.discovery_confidence),updated_datetime=CURRENT_TIMESTAMP
                    RETURNING id
                    """, Long.class, clean(fact.title(), 255), category(fact.category()), status(fact.status()), locationLabel(fact),
                    clean(fact.description(), 12000), bounded(fact.progressPercent()), fact.approvedBudget(), fact.spentAmount(), currency(fact.currency()),
                    fact.startDate(), fact.targetDate(), fact.completionDate(), clean(fact.department(), 255), clean(fact.implementingAgency(), 255),
                    clean(fact.contractor(), 255), clean(fact.fundingSource(), 255), clean(fact.beneficiaries(), 255), clean(fact.latestUpdate(), 12000),
                    fact.latestUpdateDate(), confidence, key);
            if (workId == null) continue;
            saveSource(workId, candidate, fact, confidence);
            savePoliticians(workId, linked, candidate.id());
            saveConstituencies(workId, fact.constituencies(), candidate.publishedAt());
            savePlaces(workId, fact.places());
            accepted++;
        }
        return accepted;
    }

    private void saveSource(long workId, Candidate candidate, WorkFact fact, BigDecimal confidence) {
        String type = candidate.url().contains(".gov.in/") ? "GOVERNMENT" : candidate.url().contains("sansad.in/") ? "PARLIAMENT" : "NEWS";
        jdbc.update("""
                INSERT INTO janmeter_work_source(work_id,source_type,source_name,source_url,canonical_url_hash,article_title,published_at,evidence_excerpt,confidence,primary_source)
                VALUES(?,?,?,?,?,?,?,?,?,NOT EXISTS(SELECT 1 FROM janmeter_work_source WHERE work_id=?))
                ON CONFLICT(work_id,canonical_url_hash) DO UPDATE SET article_title=EXCLUDED.article_title,published_at=EXCLUDED.published_at,
                evidence_excerpt=EXCLUDED.evidence_excerpt,confidence=GREATEST(EXCLUDED.confidence,janmeter_work_source.confidence)
                """, workId, type, clean(candidate.sourceName(), 255), candidate.url(), candidate.urlHash(), clean(candidate.title(), 500),
                timestamp(candidate.publishedAt()), clean(fact.evidenceExcerpt(), 1500), confidence, workId);
    }

    private void savePoliticians(long workId, List<ResolvedPolitician> politicians, long candidateId) {
        boolean hasLead = politicians.stream().anyMatch(ResolvedPolitician::lead);
        for (int index = 0; index < politicians.size(); index++) {
            ResolvedPolitician politician = politicians.get(index);
            boolean lead = politician.lead() || (!hasLead && index == 0);
            jdbc.update("""
                    INSERT INTO janmeter_work_politician(work_id,politician_id,role,lead_profile,display_order) VALUES(?,?,?,?,?)
                    ON CONFLICT(work_id,politician_id) DO UPDATE SET role=COALESCE(NULLIF(EXCLUDED.role,''),janmeter_work_politician.role),
                    lead_profile=janmeter_work_politician.lead_profile OR EXCLUDED.lead_profile
                    """, workId, politician.id(), politician.role(), lead, index);
            jdbc.update("INSERT INTO janmeter_work_news_candidate_politician(candidate_id,politician_id) VALUES(?,?) ON CONFLICT DO NOTHING", candidateId, politician.id());
        }
    }

    private void saveConstituencies(long workId, List<ConstituencyFact> values, Instant publishedAt) {
        int year = publishedAt == null ? LocalDate.now().getYear() : publishedAt.atZone(ZoneOffset.UTC).getYear();
        for (ConstituencyFact value : values) {
            String type = upper(value.type());
            if (!Set.of("ASSEMBLY", "PARLIAMENT").contains(type) || blank(value.name())) continue;
            ResolvedLocation location = resolveConstituency(value, year, type);
            saveLocation(workId, location);
        }
    }

    private ResolvedLocation resolveConstituency(ConstituencyFact value, int year, String type) {
        int boundaryYear = year <= 2026 ? 2026 : year;
        String table = "ASSEMBLY".equals(type) ? "janmeter_assembly_constituency" : "janmeter_parliament_constituency";
        List<ResolvedLocation> matches = jdbc.query("SELECT id,constituency_code,state_code,state_name FROM " + table + " WHERE LOWER(BTRIM(constituency_name))=LOWER(BTRIM(?)) AND boundary_year=(SELECT MAX(boundary_year) FROM " + table + " WHERE boundary_year<=?) AND (? IS NULL OR LOWER(state_name)=LOWER(?)) LIMIT 2",
                (rs, row) -> new ResolvedLocation(value.name().trim(), type, rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), null, null, null, null),
                value.name(), boundaryYear, blank(value.stateName()) ? null : value.stateName().trim(), blank(value.stateName()) ? null : value.stateName().trim());
        return matches.size() == 1 ? matches.getFirst() : new ResolvedLocation(value.name().trim(), type, null, null, null, clean(value.stateName(), 255), null, null, null, null);
    }

    private void savePlaces(long workId, List<PlaceFact> values) {
        for (PlaceFact value : values) {
            String type = upper(value.type());
            if (!Set.of("VILLAGE", "CITY", "WARD").contains(type) || blank(value.name())) continue;
            saveLocation(workId, resolvePlace(value, type));
        }
    }

    private ResolvedLocation resolvePlace(PlaceFact value, String type) {
        if ("WARD".equals(type)) {
            List<ResolvedLocation> matches = jdbc.query("""
                    SELECT id,ward_code,state_code,state_name,local_body_name FROM janmeter_urban_ward
                    WHERE (LOWER(BTRIM(COALESCE(ward_name,'')))=LOWER(BTRIM(?)) OR LOWER(BTRIM(ward_number))=LOWER(BTRIM(?)))
                      AND (? IS NULL OR LOWER(state_name)=LOWER(?)) LIMIT 2
                    """, (rs, row) -> new ResolvedLocation(value.name().trim(), "WARD", rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), null, null, null, rs.getString(5)),
                    value.name(), value.name(), blank(value.stateName()) ? null : value.stateName(), blank(value.stateName()) ? null : value.stateName());
            if (matches.size() == 1) return matches.getFirst();
        } else {
            List<ResolvedLocation> matches = jdbc.query("""
                    SELECT id,code,state_code,state_name_english,district_code,district_name_english,subdistrict_code,subdistrict_name_english
                    FROM janmeter_village_city WHERE LOWER(BTRIM(name))=LOWER(BTRIM(?)) AND iscity=?
                      AND (? IS NULL OR LOWER(state_name_english)=LOWER(?)) AND (? IS NULL OR LOWER(district_name_english)=LOWER(?)) LIMIT 2
                    """, (rs, row) -> new ResolvedLocation(value.name().trim(), type, rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)),
                    value.name(), "CITY".equals(type), blank(value.stateName()) ? null : value.stateName(), blank(value.stateName()) ? null : value.stateName(),
                    blank(value.districtName()) ? null : value.districtName(), blank(value.districtName()) ? null : value.districtName());
            if (matches.size() == 1) return matches.getFirst();
        }
        return new ResolvedLocation(value.name().trim(), type, null, null, null, clean(value.stateName(), 255), null, clean(value.districtName(), 255), null, clean(value.talukaName(), 255));
    }

    private void saveLocation(long workId, ResolvedLocation value) {
        jdbc.update("""
                INSERT INTO janmeter_work_location(work_id,tag_label,location_type,reference_id,reference_code,state_code,state_name,
                district_code,district_name,taluka_code,taluka_name,display_order)
                SELECT ?,?,?,?,?,?,?,?,?,?,?,COALESCE((SELECT MAX(display_order)+1 FROM janmeter_work_location WHERE work_id=?),0)
                WHERE NOT EXISTS(SELECT 1 FROM janmeter_work_location WHERE work_id=? AND location_type=? AND LOWER(tag_label)=LOWER(?))
                """, workId, clean(value.label(), 255), value.type(), value.referenceId(), clean(value.referenceCode(), 30), clean(value.stateCode(), 20),
                clean(value.stateName(), 255), clean(value.districtCode(), 30), clean(value.districtName(), 255), clean(value.talukaCode(), 30), clean(value.talukaName(), 255),
                workId, workId, value.type(), value.label());
    }

    private List<PoliticianCandidate> findKnownPoliticians(String text) {
        return jdbc.query("""
                SELECT id,full_name FROM janmeter_politician_profile
                WHERE active AND ((LENGTH(BTRIM(full_name))>=5 AND LOWER(?) LIKE '%%'||LOWER(BTRIM(full_name))||'%%')
                  OR (LENGTH(BTRIM(COALESCE(display_name,'')))>=5 AND LOWER(?) LIKE '%%'||LOWER(BTRIM(display_name))||'%%'))
                ORDER BY LENGTH(full_name) DESC LIMIT 40
                """, (rs, row) -> new PoliticianCandidate(rs.getLong(1), rs.getString(2)), text, text);
    }

    private void upsertCandidate(NewsArticle article) {
        String hash = PublicArticleUrl.hash(article.url());
        Long id = jdbc.queryForObject("""
                INSERT INTO janmeter_work_news_candidate(canonical_url,canonical_url_hash,article_title,source_name,source_country,language,image_url,published_at)
                VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(canonical_url_hash) DO UPDATE SET article_title=EXCLUDED.article_title,
                source_name=EXCLUDED.source_name,image_url=COALESCE(EXCLUDED.image_url,janmeter_work_news_candidate.image_url),updated_at=CURRENT_TIMESTAMP
                RETURNING id
                """, Long.class, article.url(), hash, clean(article.title(), 500), clean(article.sourceName(), 255), clean(article.sourceCountry(), 100),
                clean(article.language(), 50), article.imageUrl(), timestamp(article.publishedAt()));
    }

    private void finishCandidate(ProcessJob job, String status, String message) {
        jdbc.update("UPDATE janmeter_work_news_candidate SET status=?,last_error=?,processed_at=CURRENT_TIMESTAMP,lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=? AND lease_token=?",
                status, message, job.candidateId(), job.leaseToken());
    }

    private String workKey(WorkFact fact, List<ResolvedPolitician> politicians) {
        String place = fact.places().stream().map(p -> normalize(p.name())).filter(s -> !s.isBlank()).sorted().findFirst().orElse("");
        String constituency = fact.constituencies().stream().map(p -> normalize(p.type()) + ":" + normalize(p.name())).filter(s -> !s.endsWith(":")) .sorted().findFirst().orElse("");
        String raw = normalize(fact.title()) + "|" + (fact.startDate() == null ? "" : fact.startDate().getYear()) + "|" + place + "|" + constituency;
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }

    private String locationLabel(WorkFact fact) {
        return fact.places().stream().map(PlaceFact::name).filter(Objects::nonNull).filter(s -> !s.isBlank()).distinct().limit(3).collect(Collectors.joining(" · "));
    }
    private String category(String value) { return blank(value) ? "Public work" : clean(value, 100); }
    private String status(String value) { String normalized = upper(value); return STATUSES.contains(normalized) ? normalized : "IN_PROGRESS"; }
    private String currency(String value) { return blank(value) ? "INR" : clean(value.toUpperCase(Locale.ROOT), 8); }
    private int bounded(Integer value) { return value == null ? 0 : Math.max(0, Math.min(100, value)); }
    private String upper(String value) { return blank(value) ? "" : value.trim().toUpperCase(Locale.ROOT).replace(' ', '_'); }
    private String normalize(String value) { return blank(value) ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim(); }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    private String clean(String value, int max) { if (blank(value)) return null; String trimmed = value.trim(); return trimmed.length() <= max ? trimmed : trimmed.substring(0, max); }
    private String concise(Throwable error) { String message = error.getMessage(); return clean(message == null ? error.getClass().getSimpleName() : message, 1000); }
    private Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }
    private Instant timestamp(Timestamp value) { return value == null ? null : value.toInstant(); }

    private record Candidate(long id, String url, String urlHash, String title, String sourceName, String imageUrl, Instant publishedAt, int attempts) {}
    private record ResolvedPolitician(long id, String role, boolean lead) {}
    private record ResolvedLocation(String label, String type, Long referenceId, String referenceCode, String stateCode,
                                    String stateName, String districtCode, String districtName, String talukaCode, String talukaName) {}
}
