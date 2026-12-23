# 외부 연동

검증한 빌드: `byj v0.3.25-127-g82f30f1 (82f30f1, byj-self-test, 2026-12-24T05:03:41+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-INT-1 | 공식 ACP 클라이언트가 `byj acp` 를 구동할 수 있다 | RFC-053 | 통과 1/1 |
| FR-INT-2 | TypeScript·Python Agent SDK 가 `byj acp` 와 동작한다 | RFC-053 | 통과 1/1 |
| FR-INT-3 | Claude Code·Codex 의 PreToolUse hook 으로 설치되고 응답한다 | RFC-012 | 통과 4/4 |
| FR-INT-4 | Emacs 연동 파일을 설치하고 턴의 변경을 보여 준다 | RFC-067 | 통과 3/3 |
| FR-INT-5 | `emacs$*` 도구와 `@here` 로 실행 중인 Emacs 를 읽고, 저장하지 않고 고치며, 코드 실행은 판정을 거친다 | RFC-067 | 통과 5/5 |
| FR-INT-6 | Emacs 에서 라이브 세션에 묻고 변경을 보며, 답할 수 없으면 이유를 보인다 | RFC-067 | 통과 4/4 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| INT-01 | FR-INT-3 | CLI | `echo '{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"},"cw…` | exit 0 | 통과 |  |
| INT-02 | FR-INT-3 | CLI | `byj hook claude-settings` | exit 0, 출력 `PreToolUse` | 통과 |  |
| INT-03 | FR-INT-3 | CLI | `byj hook codex-flags` | exit 0, 출력 `PreToolUse` | 통과 |  |
| INT-04 | FR-INT-3 | CLI | `byj hook zzz` | exit 2, 출력 `unknown subcommand` | 통과 |  |
| INT-05 | FR-INT-4 | CLI | `byj emacs install-el` | exit 0, 출력 `byj\.el` | 통과 |  |
| INT-06 | FR-INT-4 | CLI | `byj emacs changes zzz` | exit 1, 출력 `zzz` | 통과 |  |
| INT-09 | FR-INT-5 | Emacs+TUI | `emacs$status, emacs$context, emacs$read 를 부르는 턴` | 서버가 up, 버퍼의 내용이 보임 | 통과 |  |
| INT-10 | FR-INT-5 | Emacs+TUI | `emacs$edit 로 hello 를 HOWDY 로` | 버퍼만 바뀌고 저장되지 않음 | 통과 |  |
| INT-11 | FR-INT-5 | Emacs+TUI | `emacs$eval 로 (+ 40 2)` | auto 모드 판정을 거쳐 값 42 | 통과 |  |
| INT-12 | FR-INT-5 | Emacs+TUI | `파일 없는 수정된 버퍼를 보며 @here` | 모델에게 버퍼를 알리고 디스크의 파일을 말하지 않음 | 통과 | byj-1v78.50 |
| INT-13 | FR-INT-5 | Emacs+TUI | `없는 서버 이름으로 emacs$status` | up: false 와 안내 | 통과 |  |
| INT-14 | FR-INT-6 | Emacs+TUI | `M-x byj-ask` | *byj* 에 답, 세션 화면에도 그 턴 | 통과 |  |
| INT-15 | FR-INT-6 | Emacs+TUI | `M-x byj-review` | *byj-review* 에 마지막 턴의 diff | 통과 |  |
| INT-16 | FR-INT-6 | Emacs+TUI | `M-x byj-explain` | *byj* 에 설명 답 | 통과 |  |
| INT-17 | FR-INT-6 | Emacs+TUI | `세션을 끝낸 뒤 M-x byj-ask` | *byj* 에 답하지 못한 이유 | 통과 | byj-1v78.48 |
| INT-18 | FR-INT-4 | Emacs+TUI | `Emacs 31 에서 byj.el 을 load` | obsolete macro 경고가 없음 | 통과 | byj-1v78.49 |
| INT-08 | FR-INT-2 | 스크립트 | `jolt test:sdk` | exit 0 | 통과 |  |
| INT-07 | FR-INT-1 | 스크립트 | `dev/acp-interop.sh` | exit 0 | 통과 |  |

## 검증하지 않은 것

- `byj share` 와 웹 화면
- `emacs$org-*`, `emacs$xref`, `emacs$diagnostics` 등 나머지 Emacs 도구와 `/emacs coach`
