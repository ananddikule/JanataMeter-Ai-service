package com.janmeterai.service.janmeteraiservice.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class WorkNewsModels {
    private WorkNewsModels() {}

    public record SearchJob(String cursorKey, LocalDate windowStart, LocalDate windowEnd, String leaseToken) {}
    public record ProcessJob(long candidateId, String leaseToken) {}
    public record NewsArticle(String url, String title, String sourceName, String sourceCountry,
                              String language, String imageUrl, Instant publishedAt) {}
    public record PoliticianCandidate(long id, String name) {}

    public record Extraction(List<WorkFact> works) {
        public Extraction { works = works == null ? List.of() : List.copyOf(works); }
    }

    public record WorkFact(
            String title,
            String category,
            String status,
            String description,
            Integer progressPercent,
            BigDecimal approvedBudget,
            BigDecimal spentAmount,
            String currency,
            LocalDate startDate,
            LocalDate targetDate,
            LocalDate completionDate,
            String department,
            String implementingAgency,
            String contractor,
            String fundingSource,
            String beneficiaries,
            String latestUpdate,
            LocalDate latestUpdateDate,
            List<PoliticianFact> politicians,
            List<ConstituencyFact> constituencies,
            List<PlaceFact> places,
            String evidenceExcerpt,
            BigDecimal confidence) {
        public WorkFact {
            politicians = politicians == null ? List.of() : List.copyOf(politicians);
            constituencies = constituencies == null ? List.of() : List.copyOf(constituencies);
            places = places == null ? List.of() : List.copyOf(places);
        }
    }

    public record PoliticianFact(String name, String role, Boolean lead) {}
    public record ConstituencyFact(String name, String type, String stateName) {}
    public record PlaceFact(String name, String type, String stateName, String districtName, String talukaName) {}
}
