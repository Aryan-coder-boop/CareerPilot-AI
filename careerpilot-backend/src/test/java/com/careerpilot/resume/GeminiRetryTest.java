package com.careerpilot.resume;

import com.careerpilot.common.exception.AnalysisException;
import com.careerpilot.modules.resume.service.GeminiResumeAnalyzerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class GeminiRetryTest {
    private final List<Long> delays = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private final GeminiResumeAnalyzerService service = new GeminiResumeAnalyzerService("fixture", "fixture", 45, json) {
        @Override protected void pause(long millis) { delays.add(millis); }
    };
    private final MockRestServiceServer server;

    GeminiRetryTest() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(service, "restClient", builder.build());
    }

    private void checkFailure(int status, Long... expected) {
        AnalysisException failure = assertThrows(AnalysisException.class, () -> service.analyzeResume("sample"));
        assertEquals(status, failure.getStatus().value());
        assertFalse(failure.getMessage().contains("fixture"));
        assertEquals(List.of(expected), delays);
        server.verify();
    }

    @Test void recoversAfterBackoff() throws Exception {
        String report = json.writeValueAsString(service.generateHeuristicAnalysis("sample developer resume"));
        String body = json.writeValueAsString(Map.of("candidates", List.of(Map.of("content",
                Map.of("parts", List.of(Map.of("text", report)))))));
        server.expect(anything()).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(anything()).andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        server.expect(anything()).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        assertNotNull(service.analyzeResume("sample").scoreBreakdown());
        assertEquals(List.of(1000L, 2000L), delays);
        server.verify();
    }

    @Test void respectsRetryAfterAndStopsAtThree() {
        for (int i = 0; i < 3; i++) server.expect(anything())
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "4"));
        checkFailure(429, 4000L, 4000L);
    }

    @Test void dailyQuotaIsNotRetried() {
        server.expect(anything()).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("requestsPerDay"));
        checkFailure(429);
    }

    @Test void timeoutIsBounded() {
        for (int i = 0; i < 3; i++) server.expect(anything()).andRespond(withException(new SocketTimeoutException()));
        checkFailure(504, 1000L, 2000L);
    }

    @ParameterizedTest @ValueSource(ints = {400, 401, 403, 404})
    void rejectsPermanentFailure(int status) {
        server.expect(anything()).andRespond(withStatus(HttpStatus.valueOf(status)).body("fixture"));
        checkFailure(502);
    }

    @ParameterizedTest @ValueSource(strings = {"", "{}", "invalid"})
    void rejectsMissingAnalysis(String body) {
        server.expect(anything()).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        checkFailure(502);
    }
}
