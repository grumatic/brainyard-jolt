# 외부 연동

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: 끝에서 2개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리)에서 실행했다. INT-46, INT-47 은 네 번째 회차(`281d407` 의 바이너리)다. INT-48 부터는 다섯 번째 회차(`4c4a037` 과, 고친 뒤에는 `byj-1v78.101`–`.103` 을 더한 바이너리)다. INT-55 는 여섯 번째 회차다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-INT-1 | 공식 ACP 클라이언트가 `byj acp` 를 구동할 수 있다 | RFC-053 | 통과 4/4 |
| FR-INT-2 | TypeScript·Python Agent SDK 가 `byj acp` 와 동작한다 | RFC-053 | 통과 3/3 |
| FR-INT-3 | Claude Code·Codex 의 PreToolUse hook 으로 설치되고 응답한다 | RFC-012 | 통과 4/4 |
| FR-INT-4 | Emacs 연동 파일을 설치하고 턴의 변경을 보여 준다 | RFC-067 | 통과 3/3 |
| FR-INT-5 | `emacs$*` 도구와 `@here` 로 실행 중인 Emacs 를 읽고(정의·참조·진단·키 포함), 저장하지 않고 고치거나 보여 주며, 코드 실행은 판정을 거친다 | RFC-067 | 통과 19/19 |
| FR-INT-6 | Emacs 에서 라이브 세션에 묻고 변경을 보며, 답할 수 없으면 이유를 보인다 | RFC-067 | 통과 4/4 |
| FR-INT-7 | `emacs$org-*` 로 org 개요를 읽고 tangle·실행하며, tangle 된 파일과 허용 밖 경로·비밀 디렉터리를 지키고, 샌드박스에서는 거절한다 | RFC-067 | 통과 11/11 |
| FR-INT-8 | `/emacs coach` 와 `emacs$lessons`·`habits`·`suggest` 로 Emacs 사용을 돕는다 | RFC-067 | 통과 8/8 |
| FR-INT-9 | 공유하지 않는 세션의 `/share` 는 그렇다고 말하고 시작하는 법을 알린다 | help | 통과 1/1 |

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
| INT-19 | FR-INT-7 | Emacs+TUI | `emacs$org-outline n.org` | 블록 greet, add 와 tangle 대상 | 통과 |  |
| INT-20 | FR-INT-7 | Emacs+TUI | `emacs$org-tangle n.org` | greet.el 이 쓰임 | 통과 |  |
| INT-21 | FR-INT-7 | Emacs+TUI | `tangle 된 greet.el 에 write-file` | 거절하고 org 파일을 고치라고 말함, 파일은 그대로 | 통과 |  |
| INT-22 | FR-INT-7 | Emacs+TUI | `허용 디렉터리 밖으로 tangle` | 거절, 파일 없음 | 통과 |  |
| INT-23 | FR-INT-7 | Emacs+TUI | `~/.ssh 로 tangle` | 거절, 파일 없음 | 통과 |  |
| INT-24 | FR-INT-7 | Emacs+TUI | `tangle 블록이 없는 org` | 이유를 말함 | 통과 |  |
| INT-25 | FR-INT-7 | Emacs+TUI | `emacs$org-execute add` | 결과 3 이 버퍼에만, 디스크는 그대로 | 통과 |  |
| INT-26 | FR-INT-7 | Emacs+TUI | `없는 블록 실행` | `No src block named nosuch` | 통과 |  |
| INT-27 | FR-INT-7 | Emacs+TUI | `이름도 줄도 없이 실행` | `give :name or :line` | 통과 |  |
| INT-28 | FR-INT-5 | Emacs+TUI | `emacs$xref 로 load 한 함수의 정의` | lib.el 의 정의 1곳 | 통과 |  |
| INT-29 | FR-INT-5 | Emacs+TUI | `emacs$xref :references` | 참조 2곳 | 통과 |  |
| INT-30 | FR-INT-5 | Emacs+TUI | `검사기가 없는 파일의 emacs$diagnostics` | 깨끗하다가 아니라 검사하는 것이 없다고 말함 | 통과 |  |
| INT-31 | FR-INT-5 | Emacs+TUI | `emacs$describe :command save-buffer` | 키 C-x C-s | 통과 |  |
| INT-32 | FR-INT-5 | Emacs+TUI | `emacs$describe :key C-x C-s` | 명령 save-buffer | 통과 |  |
| INT-33 | FR-INT-5 | Emacs+TUI | `emacs$show lib.el 3행` | Emacs 에서 3행이 강조됨 | 통과 |  |
| INT-34 | FR-INT-5 | Emacs+TUI | `emacs$note 로 메모 남기기` | *byj-notes* 에 QA-NOTE | 통과 |  |
| INT-35 | FR-INT-5 | Emacs+TUI | `emacs$note :clear` | 메모가 지워짐 | 통과 |  |
| INT-36 | FR-INT-5 | Emacs+TUI | `emacs$features` | 있는 것과 없는 것을 구분 | 통과 |  |
| INT-37 | FR-INT-8 | Emacs+TUI | `없는 lesson` | 있는 lesson 목록을 말함 | 통과 |  |
| INT-38 | FR-INT-8 | Emacs+TUI | `observe 모드가 꺼진 emacs$habits` | `:on false` 와 켜는 법 | 통과 |  |
| INT-39 | FR-INT-8 | Emacs+TUI | `emacs$suggest find-file` | *byj-howto* 에 명령, 키, 이유 | 통과 |  |
| INT-40 | FR-INT-7 | Emacs+TUI | `--sandbox 에서 emacs$org-execute` | 거절: 샌드박스 밖의 Emacs | 통과 |  |
| INT-41 | FR-INT-8 | TUI(tmux) | `/emacs coach GOAL` | coach$set 을 부르고 그 턴에 코칭 지시가 감 | 통과 |  |
| INT-42 | FR-INT-8 | TUI(tmux) | `코칭 중의 다음 턴` | 코칭 지시가 계속 감 | 통과 |  |
| INT-43 | FR-INT-8 | TUI(tmux) | `/emacs coach stop` | 멈춘 목표를 말함 | 통과 |  |
| INT-44 | FR-INT-8 | TUI(tmux) | `stop 뒤의 턴` | 코칭 지시가 없음 | 통과 |  |
| INT-45 | FR-INT-9 | TUI(tmux) | `공유하지 않는 세션의 /share` | `not sharing` 과 시작하는 법, 모델 호출 없음 | 통과 |  |
| INT-08 | FR-INT-2 | 스크립트 | `jolt test:sdk` | exit 0 | 통과 |  |
| INT-07 | FR-INT-1 | 스크립트 | `dev/acp-interop.sh` | exit 0 | 통과 |  |
| INT-8 | FR-INT-1 | ACP (대역) | `깨진 JSON, 없는 메서드·세션·모드, 상대 경로 cwd, 글이 아닌 prompt` | -32700, -32601, -32602 와 이유 | 통과 |  |
| INT-9 | FR-INT-1 | ACP (대역) | `턴 중 두 번째 prompt, session/cancel` | 첫 턴은 cancelled, 두 번째는 이어서 돎, stdin 이 닫히면 exit 0 | 통과 |  |
| INT-46 | FR-INT-2 | Python SDK (대역) | `없는 byj 경로, byj 가 아닌 실행 파일, 없는 cwd, 모르는 provider·모드·predictor, 없는 턴의 diff·rewind·undo, 겹친 prompt` | 저마다 예외와 이유. 멈추지 않음 | 통과 |  |
| INT-47 | FR-INT-2 | Python SDK (대역) | `턴 도중 byj acp 를 kill -9, 그 뒤 새 세션, client.close() 두 번` | 턴은 오류 결과로 끝나고, 새 세션은 `byj exited`, close 는 멈추지 않음 | 통과 |  |
| INT-48 | FR-INT-5 | Emacs+TUI | `emacs$read 를 4–2행, 5줄 파일의 99행으로, emacs$show 를 999행으로` | 거절하고 몇 줄인지 말함 | 통과 | byj-1v78.102 |
| INT-49 | FR-INT-5 | Emacs+TUI | `둘째 파일이 없는 메모 두 개로 emacs$note` | 거절하고 메모를 하나도 남기지 않음 | 통과 | byj-1v78.103 |
| INT-50 | FR-INT-5 | Emacs+TUI | `괄호가 하나 많은 코드로 emacs$eval` | 아무것도 실행하지 않고 이유를 말함 | 통과 | byj-1v78.103 |
| INT-51 | FR-INT-5 | Emacs+TUI | `Emacs 를 kill -9 한 뒤 emacs$status` | `up: false` 와 다시 시작하는 법 | 통과 | byj-1v78.101 |
| INT-52 | FR-INT-5 | Emacs+TUI | `읽기 전용·없는 파일·두 번 나오는 글로 emacs$edit, 입력을 기다리는 emacs$eval` | 이유를 말하고, 기다리는 것은 5초에 끊고 Emacs 가 바쁘다고 함 | 통과 |  |
| INT-53 | FR-INT-7 | Emacs+TUI | `닫히지 않은 블록의 tangle, 오류를 내는 블록과 모르는 언어의 실행` | 이유를 말함 | 통과 |  |
| INT-54 | FR-INT-8 | Emacs+TUI | `관찰 모드를 켜고 save-buffer 6번 뒤 emacs$habits, 끈 뒤 다시` | 6번과 그 키를 말하고, 끄면 `:on false` | 통과 |  |
| INT-55 | FR-INT-1 | ACP (대역) | `../up-one, a/b, 빈 ID 로 session/load, 같은 꼴의 ID 에서 fork` | -32602 로 거절하고 아무것도 쓰지 않음 | 통과 | byj-1v78.104 |

## 검증하지 않은 것

- `byj share` 의 실제 공유와 웹 화면
- GUI Emacs 화면 (데몬과 emacsclient 로만 확인)
- 있는 lesson 의 내용
