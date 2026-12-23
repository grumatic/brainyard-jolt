# 자동화와 자기개선

검증한 빌드: `byj v0.3.25-103-gdffbb17 (dffbb17, byj-self-test, 2026-12-23T22:34:27+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-AUT-1 | 예약 작업을 조회하고 제거하며, 잘못된 세션 ID 는 거절한다 | RFC-019 | 통과 3/3 |
| FR-AUT-2 | workflow 실행 기록과 프로젝트 의존(deps)을 데이터로 다룬다 | RFC-075, RFC-076 | 통과 5/5 |
| FR-AUT-3 | loop 를 실행 없이 검사하고, 측정 명령은 잘못된 입력을 거절한다 | RFC-022, RFC-071 | 통과 6/6 |
| FR-AUT-4 | programs 와 improve 의 상태를 조회한다 | RFC-078 | 통과 5/5 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| AUT-01 | FR-AUT-1 | CLI | `byj schedule list --session zzz` | exit 1, 출력 `session id` | 통과 |  |
| AUT-02 | FR-AUT-1 | CLI | `echo '{"prompt":"x","in":"20m"}' \| byj schedule add` | exit 1, 출력 `--session` | 통과 |  |
| AUT-03 | FR-AUT-1 | CLI | `byj schedule remove zzz` | exit 1, 출력 `no schedule 'zzz'` | 통과 |  |
| AUT-04 | FR-AUT-2 | CLI | `byj workflow runs` | exit 0, 출력 `No runs` | 통과 |  |
| AUT-05 | FR-AUT-2 | CLI | `byj workflow runs 99` | exit 1, 출력 `No run 99` | 통과 |  |
| AUT-06 | FR-AUT-2 | CLI | `byj workflow runs abc` | exit 2, 출력 `usage` | 통과 |  |
| AUT-07 | FR-AUT-2 | CLI | `byj deps` | exit 0, 출력 `spec:` | 통과 |  |
| AUT-08 | FR-AUT-2 | CLI | `echo '{"zzz":1}' \| byj deps write --json` | exit 1, 출력 `schema` | 통과 |  |
| AUT-09 | FR-AUT-3 | CLI | `byj loops check react` | exit 0, 출력 `ok` | 통과 |  |
| AUT-10 | FR-AUT-3 | CLI | `byj loops probe zzz` | exit 1, 출력 `not found` | 통과 |  |
| AUT-11 | FR-AUT-3 | CLI | `byj loops patch zzz` | exit 1, 출력 `no tree file` | 통과 |  |
| AUT-12 | FR-AUT-3 | CLI | `byj loops watch` | exit 0, 출력 `no-change` | 통과 |  |
| AUT-13 | FR-AUT-3 | CLI | `byj loops revert` | exit 1, 출력 `nothing to revert` | 통과 |  |
| AUT-14 | FR-AUT-3 | CLI | `byj loops eval` | exit 2, 출력 `usage` | 통과 |  |
| AUT-15 | FR-AUT-4 | CLI | `byj programs list` | exit 0 | 통과 |  |
| AUT-16 | FR-AUT-4 | CLI | `byj programs reject zzz` | exit 1, 출력 `usage` | 통과 | byj-1v78.20 |
| AUT-17 | FR-AUT-4 | CLI | `byj programs accept zzz p1` | exit 1, 출력 `no proposal p1` | 통과 | byj-1v78.20 |
| AUT-18 | FR-AUT-4 | CLI | `byj improve status` | exit 0, 출력 `no improvement run` | 통과 |  |
| AUT-19 | FR-AUT-4 | CLI | `byj improve status zzz` | exit 1, 출력 `zzz` | 통과 |  |

## 검증하지 않은 것

- 예약 작업의 실제 발화
- workflow 실행
- `improve run`, `loops eval` / `propose` 의 실제 측정
- `programs eval` / `compile`
