# 전체 화면 TUI

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

마지막 5개는 2026-12-27 회차에 `bbd2e21` 과 `byj-1v78.75`–`.87` 의 수정으로 만든 바이너리에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-TUI-1 | 실행하면 입력창과 상태 줄이 뜬다 | RFC-028 | 통과 1/1 |
| FR-TUI-2 | 질문하면 도구 호출과 답이 보이고 도구의 효과가 작업 트리에 남는다. 한글이 깨지지 않는다 | RFC-028 | 통과 1/1 |
| FR-TUI-3 | 슬래시 명령은 결과를 보여 주고, 잘못된 인자는 이유를 말한다 | RFC-004, RFC-028 | 통과 32/32 |
| FR-TUI-4 | 입력창에서 Tab 완성, Alt+Enter 여러 줄, Ctrl-U 삭제가 된다 | RFC-028 | 통과 3/3 |
| FR-TUI-5 | 좁은 터미널(40열)에서도 명령이 동작한다 | RFC-028 | 통과 2/2 |
| FR-TUI-6 | Ctrl-C 는 진행 중인 턴을 취소하고, 안내는 순서에 맞는 자리에 나온다 | RFC-004, RFC-028 | 통과 4/4 |
| FR-TUI-7 | 긴 붙여넣기는 표시로 접히고 전체 내용이 모델에 간다 | RFC-028 | 통과 3/3 |
| FR-TUI-8 | 휠로 대화 기록을 위로 올리고 다시 아래로 내린다 | RFC-028 | 통과 2/2 |
| FR-TUI-9 | 붙여넣은(끌어다 놓은) 이미지 파일 경로는 첨부가 되어 이미지가 모델에 간다 | RFC-028 | 통과 2/2 |
| FR-TUI-10 | 마우스로 대화 기록을 끌어 복사하고, 접힌 출력과 레일을 누르고, 레일 가장자리를 끈다 | RFC-028 | 통과 7/7 |
| FR-TUI-11 | `/login` `/logout` 은 대상의 상태를 보여 주고 터미널을 넘겨 로그인한다. 넘겨받은 프로그램(로그인, ctrl-o 편집기)의 ctrl-c 는 byj 를 끝내지 않는다 | RFC-006, RFC-028 | 통과 11/11 |
| FR-TUI-12 | ctrl+v 는 클립보드의 이미지를 첨부하고, 없으면 글을 붙여 넣으며, 너무 큰 이미지는 이유를 말한다 | RFC-028 | 통과 4/4 |
| FR-TUI-13 | 화면의 줄은 끝까지 보인다. 넓은 이모지, 탭, 제어 문자가 있어도 글자가 잘리지 않고 커서가 제자리에 있다 | RFC-028 | 통과 4/4 |
| FR-TUI-14 | 창 크기를 바꾸거나 터미널이 죽어도 대화를 잃지 않고, 턴 중에 보낸 말은 차례를 기다렸다 돈다 | RFC-028, RFC-016 | 통과 4/4 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| TUI-01 | FR-TUI-1 | TUI(tmux) | `byj 실행` | 입력창 `ask something` | 통과 |  |
| TUI-02 | FR-TUI-2 | TUI(tmux) | `파일 작업 — 한글 폭 확인` | write-file 호출과 답이 화면에, 파일 생성 | 통과 |  |
| TUI-03 | FR-TUI-3 | TUI(tmux) | `/status` | 화면에 `Runtime:\s+jolt v\d` | 통과 | byj-1v78.4 |
| TUI-04 | FR-TUI-3 | TUI(tmux) | `/help` | 화면에 `/workflow` | 통과 |  |
| TUI-05 | FR-TUI-3 | TUI(tmux) | `/zzz-no-command` | 화면에 `unknown command /zzz-no-command` | 통과 |  |
| TUI-06 | FR-TUI-3 | TUI(tmux) | `/history` | 화면에 `파일 작업` | 통과 |  |
| TUI-07 | FR-TUI-3 | TUI(tmux) | `/usage` | 화면에 `turn\(s\)` | 통과 |  |
| TUI-08 | FR-TUI-3 | TUI(tmux) | `/config` | 화면에 `type to filter` | 통과 |  |
| TUI-09 | FR-TUI-3 | TUI(tmux) | `/config max-iterations 0` | 화면에 `max-iterations` | 통과 | byj-1v78.10 |
| TUI-10 | FR-TUI-3 | TUI(tmux) | `/model` | 화면에 `type to filter` | 통과 |  |
| TUI-11 | FR-TUI-3 | TUI(tmux) | `/effort zzz` | 화면에 `not an effort level` | 통과 |  |
| TUI-12 | FR-TUI-3 | TUI(tmux) | `/tools` | 화면에 `tools · \d+` | 통과 |  |
| TUI-13 | FR-TUI-3 | TUI(tmux) | `/todo zzz` | 화면에 `no checklist zzz` | 통과 | byj-1v78.16 |
| TUI-14 | FR-TUI-3 | TUI(tmux) | `/memory` | 화면에 `/init` | 통과 | byj-1v78.8 |
| TUI-15 | FR-TUI-3 | TUI(tmux) | `/mcp` | 화면에 `esc closes` | 통과 | byj-1v78.6 |
| TUI-16 | FR-TUI-3 | TUI(tmux) | `/rename QA 이름` | 화면에 `QA 이름` | 통과 |  |
| TUI-17 | FR-TUI-3 | TUI(tmux) | `/compact abc` | 화면에 `KEEP` | 통과 | byj-1v78.17 |
| TUI-18 | FR-TUI-3 | TUI(tmux) | `/login zzz` | 화면에 `no sign-in target zzz` | 통과 |  |
| TUI-19 | FR-TUI-3 | TUI(tmux) | `/logout zzz` | 화면에 `no sign-in target zzz` | 통과 |  |
| TUI-20 | FR-TUI-3 | TUI(tmux) | `/allow-path /nonexistent-x` | 화면에 `(?i)not a directory\|no such\|does not exist\|not there` | 통과 |  |
| TUI-21 | FR-TUI-3 | TUI(tmux) | `/schedule remove zzz` | 화면에 `(?i)no schedule` | 통과 |  |
| TUI-22 | FR-TUI-3 | TUI(tmux) | `/task zzz` | 화면에 `(?i)no .*zzz\|zzz` | 통과 |  |
| TUI-23 | FR-TUI-3 | TUI(tmux) | `/proposals show zzz` | 화면에 `zzz` | 통과 |  |
| TUI-24 | FR-TUI-3 | TUI(tmux) | `/rewind 99` | 화면에 `99` | 통과 |  |
| TUI-25 | FR-TUI-3 | TUI(tmux) | `/fork 99` | 화면에 `99` | 통과 |  |
| TUI-26 | FR-TUI-3 | TUI(tmux) | `/doctor` | 화면에 `git` | 통과 |  |
| TUI-27 | FR-TUI-4 | TUI(tmux) | `/comp + Tab` | `/compact` 로 완성 | 통과 |  |
| TUI-28 | FR-TUI-4 | TUI(tmux) | `Alt+Enter 여러 줄 입력` | 두 줄이 입력창에 | 통과 |  |
| TUI-31 | FR-TUI-4 | TUI(tmux) | `두 줄 초안에서 Ctrl-U 세 번` | 입력창이 비워짐 | 통과 | byj-1v78.29 |
| TUI-29 | FR-TUI-5 | TUI(tmux) | `/status` | 화면에 `Session` | 통과 |  |
| TUI-30 | FR-TUI-6 | TUI(tmux) | `긴 도구 실행 중 Ctrl-C` | 취소 안내가 도구 호출 아래에 | 통과 | byj-1v78.11 |
| TUI-32 | FR-TUI-3 | TUI(tmux) | `/capture cap.md` | 화면에 `cap`, cap.md 파일 생성 | 통과 |  |
| TUI-33 | FR-TUI-3 | TUI(tmux) | `/share` | 화면에 `/share start` | 통과 | byj-1v78.34 |
| TUI-34 | FR-TUI-7 | TUI(tmux) | `60줄 붙여넣기` | 입력창에 `[paste #1 +60 lines]` | 통과 |  |
| TUI-35 | FR-TUI-7 | TUI(tmux) | `붙여넣은 뒤 Enter` | 60줄 모두가 모델에 가고 답이 화면에 | 통과 |  |
| TUI-36 | FR-TUI-8 | TUI(tmux) | `80줄 답 뒤 휠 위로 6번` | 앞쪽 줄이 보이고 `jump to bottom` 안내 | 통과 |  |
| TUI-37 | FR-TUI-8 | TUI(tmux) | `휠 아래로 20번` | 마지막 줄이 보이고 안내가 사라짐 | 통과 |  |
| TUI-38 | FR-TUI-9 | TUI(tmux) | `공백이 있는 png 경로를 붙여넣기` | `[image #1]` 표시 | 통과 |  |
| TUI-39 | FR-TUI-9 | TUI(tmux) | `그대로 보내기` | 모델 입력에 image 블록이 있고 답이 화면에 | 통과 |  |
| TUI-40 | FR-TUI-10 | TUI(tmux) | `답 두 줄을 왼쪽 버튼으로 끌어 놓기` | `copied N bytes` 안내, tmux 버퍼에 두 줄 | 통과 |  |
| TUI-41 | FR-TUI-10 | TUI(tmux) | `접힌 도구 출력의 '+32 lines' 줄 클릭` | 출력이 펼쳐지고 `click to fold` 안내 | 통과 |  |
| TUI-42 | FR-TUI-10 | TUI(tmux) | `오른쪽 레일의 보기 이름 'Source' 클릭` | `[Source]` 보기와 Changes 목록 | 통과 |  |
| TUI-43 | FR-TUI-10 | TUI(tmux) | `Source 보기의 바뀐 a.txt 클릭` | 대화 기록에 `git diff` 와 바뀐 줄 | 통과 |  |
| TUI-44 | FR-TUI-10 | TUI(tmux) | `레일 클릭 뒤에 글자 입력` | 키는 입력창에 남음 | 통과 |  |
| TUI-45 | FR-TUI-10 | TUI(tmux) | `레일 구분선을 30열 왼쪽으로 끌기` | 구분선이 30열 옮겨짐 | 통과 |  |
| TUI-46 | FR-TUI-10 | TUI(tmux) | `구분선을 화면 왼쪽 끝, 그다음 오른쪽 끝으로 끌기` | 가운데 60열과 레일 최소 폭에서 멈춤 | 통과 |  |
| TUI-47 | FR-TUI-11 | TUI | `/login` | 대상마다 로그인 상태를 보여 줌 | 통과 |  |
| TUI-48 | FR-TUI-11 | TUI | `/login claude 뒤 코드 입력` | 터미널을 넘겨 로그인하고 `now signed in` | 통과 |  |
| TUI-49 | FR-TUI-11 | TUI | `로그인된 대상에 다시 /login claude` | `Already signed in` 이고 다시 실행하지 않음 | 통과 |  |
| TUI-50 | FR-TUI-11 | TUI | `/logout claude` | 로그아웃하고 `now not signed in` | 통과 |  |
| TUI-51 | FR-TUI-11 | TUI | `/login codex 프롬프트에서 ctrl-c` | 로그인만 중단되고 byj 는 화면을 되찾음 | 통과 | byj-1v78.57 |
| TUI-52 | FR-TUI-11 | TUI | `중단 뒤 다음 질문` | 턴이 정상으로 답함 | 통과 | byj-1v78.57 |
| TUI-53 | FR-TUI-11 | TUI | `/login openai` | 키를 둘 곳을 말하고 아무것도 쓰지 않음 | 통과 |  |
| TUI-54 | FR-TUI-11 | TUI | `/login nope` | `no sign-in target nope` | 통과 |  |
| TUI-55 | FR-TUI-11 | TUI (--inline) | `/login codex 프롬프트에서 ctrl-c` | 로그인만 중단되고 byj 는 계속됨 | 통과 | byj-1v78.57 |
| TUI-56 | FR-TUI-11 | TUI (--inline) | `넘겨받기가 끝난 뒤 프롬프트에서 ctrl-c` | 전처럼 byj 가 130 으로 끝남 | 통과 | byj-1v78.57 |
| TUI-57 | FR-TUI-11 | TUI | `ctrl-o 로 연 편집기에서 ctrl-c` | 편집기만 끝나고 byj 는 화면을 되찾음 | 통과 | byj-1v78.57 |
| TUI-58 | FR-TUI-12 | TUI | `글이 있는 클립보드에서 ctrl+v` | 입력창에 그 글이 들어감 | 통과 |  |
| TUI-59 | FR-TUI-12 | TUI | `이미지가 있는 클립보드에서 ctrl+v` | `[image #1]` 표시 | 통과 |  |
| TUI-60 | FR-TUI-12 | TUI | `그대로 보내기` | 모델 입력에 image 블록이 있고 답이 옴 | 통과 |  |
| TUI-61 | FR-TUI-12 | TUI | `줄여도 3.75MB 를 넘는 이미지에서 ctrl+v` | 붙이지 않고 이유를 말함 | 통과 |  |
| TUI-62 | FR-TUI-5 | TUI(tmux) | `60열 창의 아래 줄 도움말` | 잘린 도움말은 `…` 로 끝나고 창 폭을 넘지 않음 | 통과 | byj-1v78.59 |
| TUI-63 | FR-TUI-13 | TUI(tmux) | `도구 출력과 답에 ✅ ❌ ⭐, 탭, ANSI 색, CR` | 줄 10개가 모두 끝까지 보임 | 통과 | byj-1v78.70 |
| TUI-64 | FR-TUI-13 | TUI(tmux) | `입력창에서 a ✅ b 를 고침` | 커서가 ✅ 바로 뒤 칸 | 통과 | byj-1v78.70 |
| TUI-65 | FR-TUI-13 | TUI(tmux) | `60열 입력창에 ✅ 40개` | 40개가 모두 보임 | 통과 | byj-1v78.70 |
| TUI-66 | FR-TUI-13 | 실제 화면(cua-driver) | `macOS Terminal 80×24, 이모지·표·탭이 있는 답` | 표가 정렬되고 줄 끝이 보임 | 통과 | byj-1v78.70 |
| TUI-67 | FR-TUI-3 | TUI(tmux) | `/loop 0m hi` | 사용법을 보이고 모델을 부르지 않음 | 통과 | byj-1v78.67 |
| TUI-68 | FR-TUI-3 | TUI(tmux) | `/loop every 20m` | 사용법을 보이고 모델을 부르지 않음 | 통과 | byj-1v78.67 |
| TUI-69 | FR-TUI-3 | TUI(tmux) | `/loop 5m 상태 확인` | 5분마다 예약 | 통과 | byj-1v78.67 |
| TUI-70 | FR-TUI-7 | TUI(tmux) | `탭과 이모지가 있는 40줄 붙여넣기` | 표시로 접히고 40줄이 모두 모델에 감 | 통과 |  |
| TUI-71 | FR-TUI-6 | TUI(tmux) | `sleep 명령이 도는 턴에서 Ctrl-C` | 명령이 남지 않고 다음 턴이 됨 | 통과 |  |
| TUI-72 | FR-TUI-14 | TUI(tmux) | `긴 답이 있는 화면의 크기를 여러 번 바꿈` | 답과 입력창이 남음 | 통과 |  |
| TUI-73 | FR-TUI-14 | TUI(tmux) | `턴 중에 보낸 질문` | 그 턴 뒤에 돎 | 통과 |  |
| TUI-74 | FR-TUI-14 | TUI(tmux) | `턴 중에 byj 를 kill -9 하고 -r 로 이음` | 앞 대화가 보이고 다음 턴이 됨 | 통과 |  |
| TUI-75 | FR-TUI-14 | TUI(tmux) | `SIGTERM` | byj 가 끝남 | 통과 |  |
| TUI-76 | FR-TUI-3 | TUI(tmux) | `/help` | 명령 이름이 길어도 설명이 한 열에서 시작 | 통과 | byj-1v78.80 |
| TUI-77 | FR-TUI-3 | TUI(tmux) | `/effort high` (받지 않는 모델) | 받지 않는다고 한 번만 말함 | 통과 | byj-1v78.82 |
| TUI-78 | FR-TUI-3 | TUI(tmux) | 제안이 없을 때 `/proposals` | 꺼진 제안 설정만 모두 말함 | 통과 | byj-1v78.83 |
| TUI-79 | FR-TUI-6 | TUI (--inline) | `턴 중 Ctrl-C, 다음 질문` (`/restart` 전과 뒤) | 턴만 취소되고 다음 질문에 답함 | 통과 | byj-1v78.86 |
| TUI-80 | FR-TUI-6 | TUI (--inline) | `프롬프트에서 Ctrl-C, TERM, /quit 뒤 stty -a` | 셸의 echo 와 icanon 이 켜져 있음 | 통과 | byj-1v78.87 |

## 검증하지 않은 것

- 실제 시스템 클립보드의 ctrl+v (`osascript`·`pbpaste` 대역으로 확인)
- `/agent-author` `/share` 의 실제 실행
- 실제 `claude`·`codex`·`gh`·`aws` 로그인 (대역만)
