package com.reday.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.reday.ai.SceneAnalysisService;
import com.reday.ai.SceneAnalysisService.Consequence;
import com.reday.ai.SceneAnalysisService.ResponseAnalysis;
import com.reday.ai.SceneAnalysisService.SceneAnalysisResult;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@SuppressWarnings("unchecked")
// NFR-LOCK-01
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionConcurrentSubmitHttpTest {

  @LocalServerPort
  private int port;

  @Autowired
  private TestRestTemplate rest;

  @MockBean
  private SceneAnalysisService sceneAnalysisService;

  private String url(String path) {
    return "http://localhost:" + port + path;
  }

  private HttpHeaders authHeaders(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return headers;
  }

  private record RegisteredUser(String accessToken) {
  }

  private RegisteredUser signUpVerifyAndLogIn() {
    String email = "concurrent-submit-" + System.nanoTime() + "@example.com";
    ResponseEntity<Map> signup = rest.postForEntity(url("/auth/signup"),
        Map.of("email", email, "password", "password123", "displayName", "통합테스트"), Map.class);
    assertThat(signup.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    String verificationToken = (String) signup.getBody().get("devVerificationToken");
    assertThat(verificationToken).isNotBlank();
    ResponseEntity<Void> verify = rest.postForEntity(url("/auth/verify-email"), Map.of("token", verificationToken), Void.class);
    assertThat(verify.getStatusCode()).isEqualTo(HttpStatus.OK);
    ResponseEntity<Map> login = rest.postForEntity(url("/auth/login"),
        Map.of("email", email, "password", "password123"), Map.class);
    assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
    Map<String, Object> account = (Map<String, Object>) login.getBody().get("user");
    assertThat((Boolean) account.get("emailVerified")).isTrue();
    return new RegisteredUser((String) login.getBody().get("accessToken"));
  }

  // 같은 버전의 동시 제출에서 각 HTTP 응답과 저장 결과를 확인한다.
  @RepeatedTest(10)
  void concurrentSubmitsWithSameVersionReturnHttpResults() throws Exception {
    RegisteredUser user = signUpVerifyAndLogIn();
    ResponseEntity<List> jobs = rest.getForEntity(url("/jobs/popular"), List.class);
    Map<String, Object> job = ((List<Map<String, Object>>) jobs.getBody()).stream()
        .filter(candidate -> "디자이너".equals(candidate.get("name"))).findFirst().orElseThrow();
    String jobId = (String) job.get("id");
    ResponseEntity<List> variants = rest.getForEntity(url("/jobs/" + jobId + "/variants"), List.class);
    String variantId = (String) ((List<Map<String, Object>>) variants.getBody()).get(0).get("id");
    ResponseEntity<Map> created = rest.exchange(url("/sessions"), HttpMethod.POST,
        new HttpEntity<>(Map.of("jobId", jobId, "variantId", variantId), authHeaders(user.accessToken())), Map.class);
    String sessionId = (String) created.getBody().get("id");
    int expectedStateVersion = ((Number) created.getBody().get("stateVersion")).intValue();

    CyclicBarrier barrier = new CyclicBarrier(2);
    AtomicInteger analyzeInvocations = new AtomicInteger();
    when(sceneAnalysisService.analyze(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
      analyzeInvocations.incrementAndGet();
      barrier.await(5, TimeUnit.SECONDS);
      return new SceneAnalysisResult(new ResponseAnalysis(List.of("침착함"), "즉각 효과", null, 1, 0, "증거"),
          new Consequence("테스트 반응", 10, List.of(), false));
    });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    List<ResponseEntity<Map>> responses;
    try {
      List<Future<ResponseEntity<Map>>> futures = List.of(
          executor.submit(() -> submitStep(sessionId, user.accessToken(), expectedStateVersion, "응답 A")),
          executor.submit(() -> submitStep(sessionId, user.accessToken(), expectedStateVersion, "응답 B")));
      responses = List.of(futures.get(0).get(15, TimeUnit.SECONDS), futures.get(1).get(15, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }

    List<Integer> statuses = responses.stream().map(response -> response.getStatusCode().value()).sorted().toList();
    String error = responses.stream().filter(response -> response.getStatusCode() != HttpStatus.CREATED)
        .map(response -> response.getBody() == null ? null : (String) response.getBody().get("error"))
        .filter(value -> value != null).findFirst().orElse("");
    error = error.substring(0, Math.min(80, error.length()));
    ResponseEntity<List> storedSteps = rest.exchange(url("/sessions/" + sessionId + "/steps"), HttpMethod.GET,
        new HttpEntity<>(authHeaders(user.accessToken())), List.class);
    ResponseEntity<Map> storedSession = rest.exchange(url("/sessions/" + sessionId), HttpMethod.GET,
        new HttpEntity<>(authHeaders(user.accessToken())), Map.class);
    int stateVersion = ((Number) storedSession.getBody().get("stateVersion")).intValue();
    System.out.println("CONCURRENT-RESULT statuses=" + statuses + " error=" + error
        + " analyzeInvocations=" + analyzeInvocations.get() + " storedSteps=" + storedSteps.getBody().size()
        + " stateVersion=" + stateVersion);

    assertSoftly(softly -> {
      softly.assertThat(statuses).containsExactly(201, 409);
      softly.assertThat(storedSteps.getBody()).hasSize(1);
      softly.assertThat(stateVersion).isEqualTo(2);
    });
  }

  private ResponseEntity<Map> submitStep(String sessionId, String accessToken, int expectedStateVersion,
      String responseText) {
    return rest.exchange(url("/sessions/" + sessionId + "/steps"), HttpMethod.POST,
        new HttpEntity<>(Map.of("stepIndex", 0, "expectedStateVersion", expectedStateVersion, "responseText", responseText),
            authHeaders(accessToken)), Map.class);
  }
}
