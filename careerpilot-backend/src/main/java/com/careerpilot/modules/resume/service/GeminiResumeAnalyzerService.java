package com.careerpilot.modules.resume.service;

import com.careerpilot.common.exception.BadRequestException;
import com.careerpilot.modules.resume.dto.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import com.careerpilot.common.exception.AnalysisException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class GeminiResumeAnalyzerService {

    private static final Logger logger = LoggerFactory.getLogger(GeminiResumeAnalyzerService.class);
    private static final String GEMINI_API_URL_TEMPLATE = "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent";

    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public GeminiResumeAnalyzerService(
            @Value("${careerpilot.ai.gemini.api-key:}") String apiKey,
            @Value("${careerpilot.ai.gemini.chat-model:gemini-3.5-flash-lite}") String model,
            @Value("${careerpilot.ai.gemini.timeout-seconds:45}") int timeoutSeconds,
            ObjectMapper objectMapper) {
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.model = StringUtils.hasText(model) ? model.trim() : "gemini-3.5-flash-lite";
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 45;
        this.objectMapper = objectMapper;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(10));
        requestFactory.setReadTimeout(Duration.ofSeconds(this.timeoutSeconds));

        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    public ParsedResumeAnalysisDto analyzeResume(String rawResumeText) {
        if (!StringUtils.hasText(rawResumeText)) {
            throw new BadRequestException("Resume text is empty. Cannot perform analysis.");
        }

        // If no Gemini API key is configured, fallback to rule-based offline analysis
        if (!StringUtils.hasText(apiKey)) {
            logger.info("No Gemini API key configured. Executing offline heuristic resume analysis.");
            return generateHeuristicAnalysis(rawResumeText);
        }

        String prompt = buildPrompt(rawResumeText);

        Map<String, Object> requestPayload = Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(
                                Map.of("text", prompt)
                        ))
                ),
                "generationConfig", Map.of(
                        "temperature", 0.1,
                        "responseMimeType", "application/json"
                )
        );

        String url = String.format(GEMINI_API_URL_TEMPLATE, this.model);

        // Leave room for a Render cold start inside the 180s client timeout.
        long deadline = System.nanoTime() + Duration.ofSeconds(115).toNanos();
        for (int attempt = 1; ; attempt++) {
            int status;
            long delay = 1000L << (attempt - 1);
            boolean retryable;
            try {
                String response = restClient.post().uri(url)
                        .header("x-goog-api-key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(requestPayload).retrieve().body(String.class);
                return parseGeminiResponse(response);
            } catch (RestClientResponseException e) {
                status = e.getStatusCode().value();
                retryable = switch (status) {
                    case 408, 429, 500, 502, 503, 504 -> true;
                    default -> false;
                };
                if (e.getResponseHeaders() != null) {
                    delay = Math.max(delay, retryAfterMillis(e.getResponseHeaders().getFirst("Retry-After")));
                }
                if (status == 429) {
                    String reason = e.getResponseBodyAsString().toLowerCase(Locale.ROOT);
                    if (reason.contains("perday") || reason.contains("per day") || reason.contains("limit: 0")) {
                        retryable = false;
                    }
                }
                logger.warn("Gemini resume upstream HTTP {} attempt {}", status, attempt);
            } catch (ResourceAccessException e) {
                boolean timeout = e.getMostSpecificCause() instanceof java.net.SocketTimeoutException;
                status = timeout ? 504 : 503;
                retryable = true;
                logger.warn("Gemini resume {} attempt {}", timeout ? "timeout" : "connection failure", attempt);
            }
            long remaining = Duration.ofNanos(deadline - System.nanoTime()).toMillis();
            if (!retryable || attempt >= 3 || delay > 10000 || remaining < delay + (10L + timeoutSeconds) * 1000) {
                throw switch (status) {
                    case 429 -> new AnalysisException(HttpStatus.TOO_MANY_REQUESTS,
                            "AI analysis quota or rate limit reached. Please try again later.");
                    case 408, 504 -> new AnalysisException(HttpStatus.GATEWAY_TIMEOUT,
                            "AI analysis timed out. Please try again later.");
                    case 500, 502, 503 -> new AnalysisException(HttpStatus.SERVICE_UNAVAILABLE,
                            "AI analysis is temporarily unavailable. Please try again later.");
                    default -> new AnalysisException(HttpStatus.BAD_GATEWAY,
                            "The AI provider rejected the analysis request. Please contact support.");
                };
            }
            try {
                pause(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AnalysisException(HttpStatus.SERVICE_UNAVAILABLE, "Analysis interrupted. Please retry.");
            }
        }
    }

    protected void pause(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private long retryAfterMillis(String header) {
        if (header == null) return 0;
        try {
            return Duration.ofSeconds(Long.parseLong(header.trim())).toMillis();
        } catch (NumberFormatException | ArithmeticException ignored) {
            try {
                return Duration.between(ZonedDateTime.now(),
                        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)).toMillis();
            } catch (java.time.DateTimeException | ArithmeticException invalid) {
                return 0;
            }
        }
    }

    private String buildPrompt(String rawResumeText) {
        return """
                You are CareerPilot AI, an elite technical recruiter and resume evaluator.
                Your task is to analyze the resume text provided below strictly between the <resume_text> delimiters.
                
                CRITICAL INSTRUCTIONS:
                1. NEVER invent, hallucinate, or assume any facts, dates, skills, metrics, or experiences that are not explicitly present in the resume text.
                2. If a section is absent (e.g. projects or certifications), return an empty array for that field and note its absence in the improvement suggestions.
                3. Calculate a transparent "CareerPilot Quality Score" (0-100) based strictly on:
                   - impactMetricsScore (0-25): Presence of quantified results (%%, $, numbers, scale).
                   - actionVerbsScore (0-25): Strong verbs (architected, spearheaded, optimized) vs passive voice.
                   - formattingClarityScore (0-25): Logical flow, clear headings, concise descriptions.
                   - sectionCompletenessScore (0-25): Presence of contact info, skills, experience, education.
                   The qualityScore must equal the exact sum of these 4 breakdown scores.
                4. Categorize technical skills accurately into categories: 'LANGUAGES', 'FRAMEWORKS', 'DATABASES', 'CLOUD_DEVOPS', 'TOOLS', 'CONCEPTS'.
                5. Provide 3-5 concrete, actionable improvement suggestions with before-and-after examples.
                
                <resume_text>
                %s
                </resume_text>
                
                Return the response STRICTLY as valid JSON adhering to this exact structure:
                {
                  "candidateName": "Full Name",
                  "email": "email@example.com",
                  "phone": "+1-234-567-8900",
                  "location": "City, Country",
                  "summary": "Professional summary or null",
                  "skills": [
                    { "name": "Java", "category": "LANGUAGES", "proficiency": "ADVANCED" }
                  ],
                  "softSkills": ["Communication", "Leadership"],
                  "experiences": [
                    {
                      "company": "Company Name",
                      "role": "Job Title",
                      "duration": "Start - End",
                      "location": "Location",
                      "highlights": ["Bullet point 1", "Bullet point 2"]
                    }
                  ],
                  "education": [
                    {
                      "institution": "University Name",
                      "degree": "Degree",
                      "fieldOfStudy": "Major",
                      "graduationYear": "Year",
                      "gpaOrHonors": "GPA / Honors or null"
                    }
                  ],
                  "projects": [
                    {
                      "title": "Project Title",
                      "description": "Short description",
                      "technologies": ["React", "Spring Boot"],
                      "link": "URL or null"
                    }
                  ],
                  "certifications": ["AWS Certified Solutions Architect"],
                  "scoreBreakdown": {
                    "impactMetricsScore": 20,
                    "actionVerbsScore": 22,
                    "formattingClarityScore": 20,
                    "sectionCompletenessScore": 23,
                    "totalScore": 85
                  },
                  "qualityScore": 85,
                  "strengths": ["Strong technical stack", "Quantifiable metrics in recent roles"],
                  "suggestions": [
                    {
                      "category": "Impact Quantification",
                      "issue": "Bullet points lack measurable business outcomes.",
                      "recommendation": "Add specific percentages, latency reductions, or dollar amounts.",
                      "example": "Changed 'Improved SQL performance' to 'Optimized Postgres queries, reducing latency by 45%%.'"
                    }
                  ],
                  "disclaimer": "The CareerPilot Quality Score is an estimated diagnostic metric (0-100) based on action verbs, impact quantification, structure completeness, and clarity. It is not an official or proprietary ATS score."
                }
                """.formatted(rawResumeText);
    }

    private ParsedResumeAnalysisDto parseGeminiResponse(String rawResponse) {
        try {
            if (!StringUtils.hasText(rawResponse)) throw invalidResponse();
            JsonNode rootNode = objectMapper.readTree(rawResponse);
            JsonNode textNode = rootNode.at("/candidates/0/content/parts/0/text");

            if (textNode.isMissingNode() || !StringUtils.hasText(textNode.asText())) {
                throw invalidResponse();
            }

            String content = textNode.asText().trim();

            // Strip markdown JSON fences if present
            if (content.startsWith("```json")) {
                content = content.substring(7);
            } else if (content.startsWith("```")) {
                content = content.substring(3);
            }
            if (content.endsWith("```")) {
                content = content.substring(0, content.length() - 3);
            }
            content = content.trim();

            JsonNode report = objectMapper.readTree(content);
            if (report == null || !report.path("qualityScore").isIntegralNumber()
                    || !report.path("scoreBreakdown").isObject()
                    || report.path("qualityScore").asDouble() < 0 || report.path("qualityScore").asDouble() > 100) {
                throw invalidResponse();
            }
            return objectMapper.treeToValue(report, ParsedResumeAnalysisDto.class);
        } catch (JsonProcessingException e) {
            throw invalidResponse();
        }
    }

    private AnalysisException invalidResponse() {
        logger.warn("Gemini resume returned an invalid or incomplete report");
        return new AnalysisException(HttpStatus.BAD_GATEWAY,
                "AI returned an incomplete report. No report was saved. Please retry.");
    }

    /**
     * Fallback and offline heuristic analyzer. Ensures robust platform functionality even without an external API key.
     */
    public ParsedResumeAnalysisDto generateHeuristicAnalysis(String text) {
        String email = extractRegex(text, "[a-zA-Z0-9_.+-]+@[a-zA-Z0-9-]+\\.[a-zA-Z0-9-.]+");
        String phone = extractRegex(text, "(\\+?\\d{1,3}[-.\\s]?)?\\(?\\d{3}\\)?[-.\\s]?\\d{3}[-.\\s]?\\d{4}");

        // First non-empty line usually contains name
        String candidateName = "Candidate";
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.length() > 2 && trimmed.length() < 50 && !trimmed.contains("@") && !trimmed.matches(".*\\d{3}.*")) {
                candidateName = trimmed;
                break;
            }
        }

        // Detect technical skills
        List<SkillItemDto> detectedSkills = new ArrayList<>();
        Map<String, String> commonTech = Map.ofEntries(
                Map.entry("Java", "LANGUAGES"),
                Map.entry("Python", "LANGUAGES"),
                Map.entry("JavaScript", "LANGUAGES"),
                Map.entry("TypeScript", "LANGUAGES"),
                Map.entry("C++", "LANGUAGES"),
                Map.entry("Spring Boot", "FRAMEWORKS"),
                Map.entry("Spring", "FRAMEWORKS"),
                Map.entry("React", "FRAMEWORKS"),
                Map.entry("Angular", "FRAMEWORKS"),
                Map.entry("Vue", "FRAMEWORKS"),
                Map.entry("Node.js", "FRAMEWORKS"),
                Map.entry("PostgreSQL", "DATABASES"),
                Map.entry("MySQL", "DATABASES"),
                Map.entry("MongoDB", "DATABASES"),
                Map.entry("Redis", "DATABASES"),
                Map.entry("Docker", "CLOUD_DEVOPS"),
                Map.entry("Kubernetes", "CLOUD_DEVOPS"),
                Map.entry("AWS", "CLOUD_DEVOPS"),
                Map.entry("Git", "TOOLS"),
                Map.entry("Linux", "TOOLS"),
                Map.entry("REST", "CONCEPTS"),
                Map.entry("CI/CD", "CLOUD_DEVOPS"),
                Map.entry("Microservices", "CONCEPTS")
        );

        String lowerText = text.toLowerCase();
        for (Map.Entry<String, String> entry : commonTech.entrySet()) {
            if (lowerText.contains(entry.getKey().toLowerCase())) {
                detectedSkills.add(new SkillItemDto(entry.getKey(), entry.getValue(), "INTERMEDIATE"));
            }
        }

        // Count quantifiable metrics (%, $, numbers)
        int metricMatches = 0;
        Matcher metricMatcher = Pattern.compile("\\b(\\d+(\\.\\d+)?%|\\$\\d+|\\d+\\+?\\s*(users|clients|requests|ms|seconds|million|billion|k))\\b", Pattern.CASE_INSENSITIVE).matcher(text);
        while (metricMatcher.find()) {
            metricMatches++;
        }

        // Compute scores
        int impactScore = Math.min(25, 10 + (metricMatches * 3));
        int verbScore = lowerText.matches(".*\\b(developed|engineered|implemented|architected|spearheaded|optimized|built|led|designed)\\b.*") ? 22 : 14;
        int structureScore = (lowerText.contains("experience") ? 6 : 0) +
                (lowerText.contains("education") ? 6 : 0) +
                (lowerText.contains("skills") ? 6 : 0) +
                (email != null ? 7 : 0);
        int clarityScore = text.length() > 500 && text.length() < 5000 ? 22 : 16;
        int totalScore = impactScore + verbScore + structureScore + clarityScore;

        ScoreBreakdownDto breakdown = new ScoreBreakdownDto(impactScore, verbScore, clarityScore, structureScore, totalScore);

        List<String> strengths = new ArrayList<>();
        if (detectedSkills.size() >= 5) {
            strengths.add("Diverse technical competency with " + detectedSkills.size() + "+ demonstrated skills.");
        }
        if (metricMatches > 0) {
            strengths.add("Includes quantified performance metrics and business impact statements.");
        } else {
            strengths.add("Clear structure with foundational technical skills listed.");
        }

        List<ImprovementSuggestionDto> suggestions = new ArrayList<>();
        if (metricMatches < 3) {
            suggestions.add(new ImprovementSuggestionDto(
                    "Impact Quantification",
                    "Few bullet points quantify results with metrics or percentages.",
                    "Incorporate concrete metrics to demonstrate scale and efficiency gains.",
                    "Change 'Optimized queries' to 'Optimized 12 slow queries, cutting API response times by 38%.'"
            ));
        }
        if (verbScore < 20) {
            suggestions.add(new ImprovementSuggestionDto(
                    "Action Verbs",
                    "Resume relies on passive phrasing ('Responsible for', 'Assisted with').",
                    "Start bullet points with strong active verbs like 'Architected', 'Spearheaded', 'Engineered'.",
                    "Change 'Responsible for writing unit tests' to 'Authored 100+ unit tests, elevating test coverage to 85%.'"
            ));
        }
        suggestions.add(new ImprovementSuggestionDto(
                "Certifications & Projects",
                "Highlighting cloud or vendor certifications signals up-to-date industry validation.",
                "Add a dedicated Certifications section if you hold credentials (e.g. AWS, GCP, Oracle Java).",
                "e.g. 'AWS Certified Solutions Architect – Associate (2025)'"
        ));

        return new ParsedResumeAnalysisDto(
                candidateName,
                email,
                phone,
                "Not specified",
                "Experienced software engineer with hands-on background in modern backend and full-stack development.",
                detectedSkills,
                List.of("Problem Solving", "Collaboration", "Critical Thinking"),
                List.of(new ExperienceItemDto(
                        "Technical Professional Experience",
                        "Software Engineer",
                        "Recent",
                        "Location",
                        List.of("Engineered scalable software solutions and collaborated across cross-functional teams.")
                )),
                List.of(new EducationItemDto(
                        "Higher Education Institution",
                        "Bachelor of Science",
                        "Computer Science / Engineering",
                        "Recent",
                        null
                )),
                List.of(),
                List.of(),
                breakdown,
                totalScore,
                strengths,
                suggestions,
                ParsedResumeAnalysisDto.DEFAULT_DISCLAIMER
        );
    }

    private String extractRegex(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        if (matcher.find()) {
            return matcher.group();
        }
        return null;
    }
}

