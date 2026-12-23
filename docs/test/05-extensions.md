# 확장(MCP·스킬·도구·에이전트)

검증한 빌드: `byj v0.3.25-116-g86d4110 (86d4110, byj-self-test, 2026-12-24T01:12:19+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-EXT-1 | MCP 서버를 찾고, 도구를 보고, 제거한다. 없는 이름은 말한다 | RFC-024 | 통과 3/3 |
| FR-EXT-2 | 에이전트·도구·스킬·predictor 를 나열하고 하나를 자세히 본다 | help | 통과 8/8 |
| FR-EXT-3 | stdio MCP 서버에 연결해 도구를 부르고, `/mcp` 로 상태를 보고 끄고 켠다 | RFC-024 | 통과 6/6 |
| FR-EXT-4 | 프로젝트 스킬을 부를 수 있고, beads 가 없는 프로젝트의 메모리 도구는 그 사실을 한 줄로 말한다 | RFC-018, RFC-025 | 통과 2/2 |
| FR-EXT-5 | 모델이 만든 사용자 도구는 `.brainyard/tools/` 에 남고 다음 호출에서 부를 수 있다 | RFC-010 | 통과 2/2 |
| FR-EXT-6 | 모델이 에이전트를 만들고 부를 수 있고, 도구를 주는 에이전트는 확인을 거친다 | RFC-018, RFC-012 | 통과 3/3 |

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
| EXT-12 | FR-EXT-3 | TUI(tmux) | `MCP 도구를 부르는 턴` | 화면에 `echo: hi-mcp` 와 답 | 통과 |  |
| EXT-13 | FR-EXT-3 | TUI(tmux) | `/mcp` | 화면에 `qa\s+(·\s+)?running` | 통과 |  |
| EXT-14 | FR-EXT-3 | TUI(tmux) | `/mcp qa stop` | 화면에 `stopped qa` | 통과 |  |
| EXT-15 | FR-EXT-3 | TUI(tmux) | `/mcp qa start` | 화면에 `started qa · 1 tool` | 통과 |  |
| EXT-16 | FR-EXT-3 | TUI(tmux) | `/mcp qa disable` | 화면에 `disabled in the project config` | 통과 |  |
| EXT-17 | FR-EXT-3 | TUI(tmux) | `/mcp qa enable` | 화면에 `enabled in the project config` | 통과 |  |
| EXT-18 | FR-EXT-4 | TUI(tmux) | `프로젝트 스킬을 부르는 턴` | 화면에 `loaded: true` 와 답 | 통과 |  |
| EXT-19 | FR-EXT-4 | TUI(tmux) | `beads 가 없는 프로젝트에서 memory$recall` | bd 의 안내 원문 없이 결과와 답 | 통과 | byj-1v78.32 |
| EXT-20 | FR-EXT-5 | TUI(tmux) | `모델이 tool$create 를 부르는 턴` | `.brainyard/tools/qa-len.clj` 가 생기고 답이 화면에 | 통과 |  |
| EXT-21 | FR-EXT-5 | TUI(tmux) | `만든 user$tool$qa-len 을 부르는 턴` | 결과 `n: 4` 와 답 | 통과 |  |
| EXT-22 | FR-EXT-6 | TUI(tmux) | `에이전트 만들기` | `.brainyard/agents/qa-echo/` 가 생기고 답이 화면에 | 통과 |  |
| EXT-23 | FR-EXT-6 | TUI(tmux) | `만든 agent$qa-echo 를 부르는 턴` | 하위 턴의 system prompt 에 그 지시문이 실리고 답이 화면에 | 통과 |  |
| EXT-24 | FR-EXT-6 | TUI(tmux) | `:tools 를 주는 meta-agent$create 에서 'n'` | 확인 대화상자가 뜨고 에이전트를 만들지 않음 | 통과 |  |

## 검증하지 않은 것

- HTTP·OAuth MCP 연결
- 스킬 설치
- beads 가 있는 프로젝트의 메모리 저장과 검색
