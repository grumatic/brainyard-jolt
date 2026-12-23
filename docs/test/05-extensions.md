# 확장(MCP·스킬·도구·에이전트)

검증한 빌드: `byj v0.3.25-103-gdffbb17 (dffbb17, byj-self-test, 2026-12-23T22:34:27+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-EXT-1 | MCP 서버를 찾고, 도구를 보고, 제거한다. 없는 이름은 말한다 | RFC-024 | 통과 3/3 |
| FR-EXT-2 | 에이전트·도구·스킬·predictor 를 나열하고 하나를 자세히 본다 | help | 통과 8/8 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| EXT-01 | FR-EXT-1 | CLI | `byj mcp catalog git` | exit 0, 출력 `(?i)git` | 통과 |  |
| EXT-02 | FR-EXT-1 | CLI | `byj mcp tools nope` | exit 1, 출력 `nope` | 통과 |  |
| EXT-03 | FR-EXT-1 | CLI | `byj mcp remove zzz` | exit 1, 출력 `no server zzz` | 통과 | byj-1v78.21 |
| EXT-04 | FR-EXT-2 | CLI | `byj agent` | exit 0 | 통과 |  |
| EXT-05 | FR-EXT-2 | CLI | `byj agent --name nope` | exit 1, 출력 `nope` | 통과 |  |
| EXT-06 | FR-EXT-2 | CLI | `byj tool` | exit 0 | 통과 |  |
| EXT-07 | FR-EXT-2 | CLI | `byj tool --name nope` | exit 1, 출력 `nope` | 통과 |  |
| EXT-08 | FR-EXT-2 | CLI | `byj skill` | exit 0 | 통과 |  |
| EXT-09 | FR-EXT-2 | CLI | `byj skill --name nope` | exit 1, 출력 `nope` | 통과 |  |
| EXT-10 | FR-EXT-2 | CLI | `byj predictor` | exit 0 | 통과 |  |
| EXT-11 | FR-EXT-2 | CLI | `byj predictor --name nope` | exit 1, 출력 `nope` | 통과 |  |

## 검증하지 않은 것

- MCP 서버의 실제 연결과 도구 호출
- 스킬 설치와 실행
- 사용자 도구·에이전트 만들기
- 메모리 저장과 검색
