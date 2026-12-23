# 외부 연동

검증한 빌드: `byj v0.3.25-125-g42ceff4 (42ceff4, byj-self-test, 2026-12-24T04:06:26+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-INT-1 | 공식 ACP 클라이언트가 `byj acp` 를 구동할 수 있다 | RFC-053 | 통과 1/1 |
| FR-INT-2 | TypeScript·Python Agent SDK 가 `byj acp` 와 동작한다 | RFC-053 | 통과 1/1 |
| FR-INT-3 | Claude Code·Codex 의 PreToolUse hook 으로 설치되고 응답한다 | RFC-012 | 통과 4/4 |
| FR-INT-4 | Emacs 연동 파일을 설치하고 턴의 변경을 보여 준다 | RFC-067 | 통과 2/2 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| INT-01 | FR-INT-3 | CLI | `echo '{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"},"cw…` | exit 0 | 통과 |  |
| INT-02 | FR-INT-3 | CLI | `byj hook claude-settings` | exit 0, 출력 `PreToolUse` | 통과 |  |
| INT-03 | FR-INT-3 | CLI | `byj hook codex-flags` | exit 0, 출력 `PreToolUse` | 통과 |  |
| INT-04 | FR-INT-3 | CLI | `byj hook zzz` | exit 2, 출력 `unknown subcommand` | 통과 |  |
| INT-05 | FR-INT-4 | CLI | `byj emacs install-el` | exit 0, 출력 `byj\.el` | 통과 |  |
| INT-06 | FR-INT-4 | CLI | `byj emacs changes zzz` | exit 1, 출력 `zzz` | 통과 |  |
| INT-08 | FR-INT-2 | 스크립트 | `jolt test:sdk` | exit 0 | 통과 |  |
| INT-07 | FR-INT-1 | 스크립트 | `dev/acp-interop.sh` | exit 0 | 통과 |  |

## 검증하지 않은 것

- `byj share` 와 웹 화면
- Emacs 안에서의 실제 동작
