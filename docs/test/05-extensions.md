# 확장(MCP·스킬·도구·에이전트)

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: 끝에서 1개는 네 번째 회차(`c715c8f` 와, 고친 뒤에는 `byj-1v78.98`–`.100` 을 더한 바이너리)다. 그 앞 1개는 세 번째 회차(`3ddc27f` 에 `byj-1v78.93`–`.97` 을 더한 바이너리)다. 그 앞 1개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리), 그 앞 3개는 첫 회차(`bbd2e21` 에 `byj-1v78.75`–`.87` 을 더한 바이너리)에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-EXT-1 | MCP 서버를 찾고, 도구를 보고, 제거한다. 없는 이름은 말한다 | RFC-024 | 통과 4/4 |
| FR-EXT-2 | 에이전트·도구·스킬·predictor 를 나열하고 하나를 자세히 본다 | help | 통과 8/8 |
| FR-EXT-3 | stdio MCP 서버에 연결해 도구를 부르고, `/mcp` 로 상태를 보고 끄고 켠다 | RFC-024 | 통과 6/6 |
| FR-EXT-4 | 프로젝트 스킬을 부를 수 있고, beads 가 없는 프로젝트의 메모리 도구는 그 사실을 한 줄로 말한다 | RFC-018, RFC-025 | 통과 3/3 |
| FR-EXT-5 | 모델이 만든 사용자 도구는 `.brainyard/tools/` 에 남고 다음 호출에서 부를 수 있다 | RFC-010 | 통과 2/2 |
| FR-EXT-6 | 모델이 에이전트를 만들고 부를 수 있고, 도구를 주는 에이전트는 확인을 거친다 | RFC-018, RFC-012 | 통과 3/3 |
| FR-EXT-7 | beads 가 있는 프로젝트에서 메모리를 저장·검색·삭제한다 | RFC-025 | 통과 8/8 |
| FR-EXT-8 | 스킬을 찾아 설치하면 같은 세션에서 바로 부를 수 있다 (`npx` 대역) | RFC-018 | 통과 3/3 |
| FR-EXT-9 | mcp-remote 를 거치는 원격 MCP 서버의 로그인 주소를 알리고, 도구를 부르고, `/mcp NAME auth` 로 다시 시작한다 (`npx` 대역) | RFC-024 | 통과 3/3 |
| FR-EXT-10 | 파일 도구는 파일을 손상시키지 않고, 잘못된 인자에는 멈추지 않고 이유로 답한다 | RFC-007 | 통과 6/6 |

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
| EXT-25 | FR-EXT-7 | TUI(tmux) | `모델이 memory$remember 를 부르는 턴` | `Remembered [qa-deploy]` 와 답 | 통과 |  |
| EXT-26 | FR-EXT-7 | TUI(tmux) | `모델이 memory$recall 을 부르는 턴` | 저장한 내용이 화면과 모델에 | 통과 |  |
| EXT-27 | FR-EXT-7 | TUI(tmux) | `/memory` | 목록에 `qa-deploy` 1개 | 통과 |  |
| EXT-28 | FR-EXT-7 | TUI(tmux) | `/memory show qa-deploy` | 저장한 내용이 화면에 | 통과 |  |
| EXT-29 | FR-EXT-7 | TUI(tmux) | `/memory delete qa-deploy 뒤 /memory` | `deleted qa-deploy` 뒤 목록이 비어 있음 | 통과 |  |
| EXT-30 | FR-EXT-7 | TUI(tmux) | `/memory show nope` | `no memory nope` | 통과 |  |
| EXT-31 | FR-EXT-9 | TUI(tmux) | `mcp-remote 서버가 설정된 채 실행` | 로그인 주소가 화면에 | 통과 |  |
| EXT-32 | FR-EXT-8 | TUI(tmux) | `모델이 skills$search 를 부르는 턴` | 찾은 패키지가 화면에 | 통과 |  |
| EXT-33 | FR-EXT-8 | TUI(tmux) | `모델이 skills$install 을 부르는 턴` | `skill$qa-installed` 가 등록됨 | 통과 |  |
| EXT-34 | FR-EXT-8 | TUI(tmux) | `설치한 skill$qa-installed 를 부르는 턴` | `loaded: true` 와 답 | 통과 |  |
| EXT-35 | FR-EXT-9 | TUI(tmux) | `원격 MCP 도구를 부르는 턴` | `echo: hi-remote` 와 답 | 통과 |  |
| EXT-36 | FR-EXT-9 | TUI(tmux) | `/mcp rem auth` | 서버를 다시 시작했다는 안내 | 통과 |  |
| EXT-37 | FR-EXT-10 | CLI | `update-file 의 빈 pattern` | 멈추지 않고 이유로 답함 | 통과 | byj-1v78.69 |
| EXT-38 | FR-EXT-10 | CLI | `EUC-KR 파일에 update-file` | 거절하고 파일은 그대로 | 통과 | byj-1v78.72 |
| EXT-39 | FR-EXT-10 | CLI | `BOM, CRLF 파일과 심볼릭 링크에 update-file` | BOM·CRLF·링크가 남음 | 통과 |  |
| EXT-40 | FR-EXT-10 | CLI | `파일·셸·작업·웹 도구에 잘못된 인자 39가지` | 모두 답이 돌아오고 턴이 끝남 | 통과 |  |
| EXT-41 | FR-EXT-4 | TUI(tmux) | beads 없는 프로젝트에서 `/memory delete NOPE` | `/memory` 와 같은 한 줄 안내 | 통과 | byj-1v78.77 |
| EXT-42 | FR-EXT-7 | TUI(tmux) | `한국어 질문, 메모리는 영어` (저장소 대역) | 턴에 메모리 이름이 전해짐 | 통과 | byj-tj23 |
| EXT-43 | FR-EXT-7 | TUI(tmux) | 메모리 제안을 켜고 15턴 뒤 `/proposals show`, `accept` | 제안이 저장소에 저장되고 두 번째 accept 는 거절 | 통과 | byj-4t3l |
| EXT-44 | FR-EXT-10 | 단위 테스트 | `bash 에 background, cwd, timeout-ms` | 없는 인자는 결과의 `:ignored-args` 로 말하고, `timeout-ms` 는 `timeout` 으로 받음 | 통과 | byj-1v78.92 |
| EXT-45 | FR-EXT-1 | CLI | `mcp catalog zzzz` | 맞는 서버가 없다고 말하고 `--registry` 를 알림 | 통과 | byj-1v78.97 |
| EXT-46 | FR-EXT-10 | TUI(tmux) | `todo$*, task$*, session$* 에 없는 이름, 빠진 인자, 경로를 벗어나는 slug` | 멈추지 않고 이유로 답하고 밖에 파일을 만들지 않음 | 통과 | byj-1v78.100 |

## 검증하지 않은 것

- 실제 원격 HTTP·OAuth MCP 서버 연결 (`mcp-remote` 는 대역)
- 실제 마켓플레이스에서의 스킬 설치 (`npx` 는 대역)
