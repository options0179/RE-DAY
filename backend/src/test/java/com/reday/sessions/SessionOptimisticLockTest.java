package com.reday.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.reday.ai.SceneAnalysisService;
import com.reday.ai.SceneAnalysisService.Consequence;
import com.reday.ai.SceneAnalysisService.ResponseAnalysis;
import com.reday.ai.SceneAnalysisService.SceneAnalysisResult;
import com.reday.auth.User;
import com.reday.auth.UserRepository;
import com.reday.common.ApiException;
import com.reday.jobs.JobCatalogRepository;
import com.reday.jobs.JobVariantRepository;
import com.reday.sessions.dto.SessionDtos.CreateSessionRequest;
import com.reday.sessions.dto.SessionDtos.SessionView;
import com.reday.sessions.dto.SessionDtos.StepView;
import com.reday.sessions.dto.SessionDtos.SubmitStepRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

// NFR-LOCK-01
@SpringBootTest
class SessionOptimisticLockTest {

  @Autowired
  private SessionService sessionService;
  @Autowired
  private UserRepository userRepository;
  @Autowired
  private JobCatalogRepository jobCatalogRepository;
  @Autowired
  private JobVariantRepository jobVariantRepository;
  @Autowired
  private ExperienceSessionRepository sessionRepository;
  @Autowired
  private TransactionTemplate transactionTemplate;

  @MockBean
  private SceneAnalysisService sceneAnalysisService;

  private Long userId;
  private String jobId;
  private String variantId;

  @BeforeEach
  void setUp() {
    User user = new User();
    user.setEmail("session-lock-test-" + System.nanoTime() + "@example.com");
    user.setPasswordHash("unused");
    user.setEmailVerified(true);
    userId = userRepository.save(user).getId();

    jobId = jobCatalogRepository.findAll().stream()
        .filter(job -> job.getName().equals("디자이너"))
        .findFirst().orElseThrow().getId();
    variantId = jobVariantRepository.findByJobId(jobId).get(0).getId();

    when(sceneAnalysisService.analyze(anyString(), anyString(), anyString())).thenReturn(new SceneAnalysisResult(
        new ResponseAnalysis(List.of("침착함"), "즉각 효과", null, 1, 0, "증거"),
        new Consequence("반응", 10, List.of(), false)));
  }

  // 오래된 버전의 응답은 거부하고 저장된 세션 상태와 단계 기록을 보존한다.
  @Test
  void staleVersionIsRejectedAndLeavesStateUnchanged() {
    SessionView session = sessionService.create(userId, new CreateSessionRequest(jobId, variantId));
    sessionService.submitStep(userId, session.id(), new SubmitStepRequest(0, session.stateVersion(), "첫 응답"));

    assertThatThrownBy(() -> sessionService.submitStep(userId, session.id(),
        new SubmitStepRequest(0, session.stateVersion(), "오래된 응답")))
        .isInstanceOf(ApiException.class)
        .extracting(e -> ((ApiException) e).getStatus())
        .isEqualTo(HttpStatus.CONFLICT);

    SessionView after = sessionService.get(userId, session.id());
    assertThat(after.stateVersion()).isEqualTo(2);
    assertThat(after.currentStepIndex()).isEqualTo(1);
    assertThat(sessionService.listSteps(userId, session.id())).hasSize(1);
  }

  // 같은 버전으로 동시에 제출해도 하나의 요청만 반영한다.
  @Test
  void concurrentSubmitsWithSameVersionApplyOnlyOne() throws Exception {
    SessionView session = sessionService.create(userId, new CreateSessionRequest(jobId, variantId));
    CyclicBarrier barrier = new CyclicBarrier(2);
    AtomicInteger analyzeCalls = new AtomicInteger();
    when(sceneAnalysisService.analyze(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
      analyzeCalls.incrementAndGet();
      barrier.await(5, TimeUnit.SECONDS);
      return new SceneAnalysisResult(new ResponseAnalysis(List.of("침착함"), "즉각 효과", null, 1, 0, "증거"),
          new Consequence("반응", 10, List.of(), false));
    });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    int successes = 0;
    List<Throwable> failures = new ArrayList<>();
    try {
      List<Future<StepView>> futures = List.of(
          executor.submit(() -> sessionService.submitStep(userId, session.id(),
              new SubmitStepRequest(0, session.stateVersion(), "응답 A"))),
          executor.submit(() -> sessionService.submitStep(userId, session.id(),
              new SubmitStepRequest(0, session.stateVersion(), "응답 B"))));
      for (Future<StepView> future : futures) {
        try {
          future.get(10, TimeUnit.SECONDS);
          successes++;
          System.out.println("LOCK-RESULT SUCCESS");
        } catch (ExecutionException exception) {
          Throwable failure = exception.getCause();
          failures.add(failure);
          System.out.println("LOCK-RESULT " + failure.getClass().getName() + ": " + failure.getMessage());
        }
      }
    } finally {
      executor.shutdownNow();
    }

    SessionView after = sessionService.get(userId, session.id());
    int analyzeCount = analyzeCalls.get();
    int successCount = successes;
    System.out.println("LOCK-RESULT analyzeInvocations=" + analyzeCount);
    assertSoftly(softly -> {
      softly.assertThat(successCount).isEqualTo(1);
      softly.assertThat(failures).hasSize(1);
      softly.assertThat(failures).singleElement().isInstanceOf(ApiException.class);
      if (failures.size() == 1 && failures.get(0) instanceof ApiException apiException) {
        softly.assertThat(apiException.getStatus()).isEqualTo(HttpStatus.CONFLICT);
      }
      softly.assertThat(sessionService.listSteps(userId, session.id())).hasSize(1);
      softly.assertThat(after.stateVersion()).isEqualTo(2);
    });
  }

  // 다른 트랜잭션의 제출이 커밋된 뒤 draft 저장이 상태 버전을 되돌리지 않는다.
  @Test
  void draftSaveMustNotRewindStateVersionCommittedByAnotherTransaction() throws Exception {
    SessionView session = sessionService.create(userId, new CreateSessionRequest(jobId, variantId));
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      try {
        transactionTemplate.execute(status -> {
          sessionRepository.findById(session.id()).orElseThrow();
          Future<?> submit = executor.submit(() -> sessionService.submitStep(userId, session.id(),
              new SubmitStepRequest(0, session.stateVersion(), "첫 응답")));
          try {
            submit.get(10, TimeUnit.SECONDS);
          } catch (Exception exception) {
            throw new IllegalStateException(exception);
          }
          sessionService.saveDraft(userId, session.id(), "임시 응답");
          return null;
        });
      } catch (RuntimeException exception) {
        System.out.println("LOCK-RESULT " + exception.getClass().getName() + ": " + exception.getMessage());
      }
    } finally {
      executor.shutdownNow();
    }

    ExperienceSession after = sessionRepository.findById(session.id()).orElseThrow();
    System.out.println("LOCK-RESULT stateVersion=" + after.getStateVersion()
        + " currentStepIndex=" + after.getCurrentStepIndex());
    // 되감긴 상태에서 다시 제출하면 어떻게 되는지 기록한다.
    try {
      sessionService.submitStep(userId, session.id(),
          new SubmitStepRequest(after.getCurrentStepIndex(), after.getStateVersion(), "다시 제출"));
      System.out.println("LOCK-RESULT resubmit=SUCCESS");
    } catch (RuntimeException exception) {
      System.out.println("LOCK-RESULT resubmit=" + exception.getClass().getSimpleName());
    }
    assertSoftly(softly -> {
      softly.assertThat(after.getStateVersion()).isEqualTo(2);
      softly.assertThat(after.getCurrentStepIndex()).isEqualTo(1);
    });
  }
}
