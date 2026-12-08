# NFR-LOCK-01 result

Issue: https://github.com/options0179/RE-DAY/issues/2

## 결과

- pass / fail: **fail** (기준 3개 중 1 통과, 2 실패)
- 실행: 2026-12-08, 기준 코드 `3adb4f4`, `JAVA_HOME`=JDK 21, `mvn -o test`. 전체 12개 중 10 통과, 2 실패. Gemini 호출 0회.

| 기준 | 판정 | 실측값 |
|---|---|---|
| 순차적으로 늦게 온 요청 | pass | 409, 버전 2·단계 1·기록 1건 유지 |
| 같은 버전 동시 제출 | fail | 성공 1, 실패 1은 `DataIntegrityViolationException`(409 아님), 분석 호출 2회, 저장 1건 |
| 제출 커밋 뒤 임시저장 | fail | 버전 2→1, 단계 1→0으로 되감김. 다시 제출하면 `DataIntegrityViolationException` |

## 비고

- 두 번째 기준에서 저장이 1건인 것은 버전 검사가 아니라 `(session_id, step_index)` 유일 제약 덕분이다.
- 세 번째 기준은 `TransactionTemplate`으로 트랜잭션 순서를 강제한 재현이다. 실제 발생 빈도는 미측정.
- HTTP 상태 502는 `GlobalExceptionHandler` 코드상 예상이며 HTTP 요청으로는 확인하지 않았다.
- JDK 25(기본값)에서는 Lombok 처리가 되지 않아 컴파일에 실패했다.
- 프로덕션 코드는 수정하지 않았다.

## 추가 실행: HTTP 동시 제출 강제 (2026-12-08)

`SessionConcurrentSubmitHttpTest`. 분석(Mock)에서 두 요청을 `CyclicBarrier`로 만나게 해, 둘 다 버전 검사를 지난 뒤 저장하도록 강제했다. 10회 반복.

| 항목 | 기대 | 실측 (10회 모두 동일) |
|---|---|---|
| HTTP 상태 | 201, 409 | 201, **502** |
| 실패 응답의 `error` | 충돌 안내 | `could not execute statement [Unique index or primary key violation: ...` (DB 오류 문구가 그대로 노출) |
| 분석 호출 | - | 2회 |
| 저장된 단계 / `stateVersion` | 1 / 2 | 1 / 2 |

- 위 비고의 "502는 코드상 예상"은 이 실행으로 확인됐다.
- 프런트의 안내 문구는 화면으로 확인하지 않았다. 코드상 409가 아니면 "응답을 반영하지 못했어요"를 띄운다.
- 겹침을 강제한 재현이며 실제 발생 빈도는 미측정. Gemini 호출 0회.

## 동시 제출 수정 후 (2026-12-08)

[ADR 0001](../../../ADH/2-session-optimistic-lock/ADR/0001-conditional-update-on-submit.md) 적용. `mvn -o test` (JDK 21) 22개 중 21 통과, 1 실패. Gemini 호출 0회.

| 기준 | 판정 |
|---|---|
| 순차적으로 늦게 온 요청 | pass |
| 같은 버전 동시 제출 | **pass** — HTTP 10회 모두 201·409, 저장 1건, 분석 호출은 2회 |
| 제출 커밋 뒤 임시저장 | **fail (미수정)** — 버전 2→1, 단계 1→0 |

## 임시저장 수정 후 (2026-12-08)

`ExperienceSession`에 `@DynamicUpdate` 적용. `mvn -o test` (JDK 21) **22개 모두 통과**. Gemini 호출 0회.

- 제출 커밋 뒤 임시저장: `stateVersion=2`, `currentStepIndex=1` 유지, 다음 단계 제출 성공.
- 현재 판정: 기준 3개 모두 **pass**.
- 확인하지 않은 것: 제출보다 늦게 도착한 임시저장은 이전 답변 글을 `draftResponse`에 남길 수 있다(코드상). 진행 단계와 버전에는 영향이 없다.
