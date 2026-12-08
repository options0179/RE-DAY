# NFR-LOCK-01 plan

Issue: https://github.com/options0179/RE-DAY/issues/2

## 의도 (한 줄)

세션 상태는 겹친 쓰기 요청이 있어도 먼저 반영된 결과를 잃거나 되감지 않아야 한다.

## 결정된 정의사항

- 측정/검증 방법: `SessionOptimisticLockTest` 3개. `SceneAnalysisService`는 Mock, H2 인메모리.
- 기준값(pass/fail):
  1. 순차적으로 늦게 온 요청은 409, 상태와 단계 기록 불변
  2. 같은 버전의 동시 제출은 하나만 성공, 나머지는 409
  3. 제출 커밋 뒤의 임시저장은 `stateVersion`, `currentStepIndex`를 되감지 않음
