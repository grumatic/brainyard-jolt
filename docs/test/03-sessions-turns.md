# 세션과 턴

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: 끝에서 2개는 네 번째 회차(`c715c8f` 와, 고친 뒤에는 `byj-1v78.98`–`.100` 을 더한 바이너리)다. 그 앞 1개는 세 번째 회차(`3ddc27f` 에 `byj-1v78.93`–`.97` 을 더한 바이너리)다. 그 앞 2개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리), 그 앞 2개는 첫 회차(`bbd2e21` 에 `byj-1v78.75`–`.87` 을 더한 바이너리)에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-SES-1 | 세션을 나열하고, 위치를 말하고, 이름을 바꾼다 | RFC-016 | 통과 6/6 |
| FR-SES-2 | 저장된 세션을 재개·초기화·재시작한다. 없는 세션은 거절한다 | RFC-016 | 통과 7/7 |
| FR-SES-3 | 라이브 세션·팀·위임 세션을 조회한다 | RFC-031, RFC-032 | 통과 10/10 |
| FR-SES-4 | 턴을 git 스냅샷으로 남기고 비교·되돌리기·분기한다 | RFC-069 | 통과 9/9 |
| FR-SES-5 | 에이전트 루프는 없는 도구 호출을 알리고, 하위 에이전트의 답을 받고(편집 에이전트는 파일을 고친다), 압축 요약을 다음 호출에 싣는다 | RFC-004 | 통과 5/5 |
| FR-SES-6 | 읽을 수 없는 모델 답은 다시 청하고, 계속 읽을 수 없으면 이유를 말하고 멈춘다. 그 호출들도 호출 수와 토큰에 들어간다 | RFC-004 | 통과 3/3 |
| FR-SES-7 | 팀원을 띄워 일을 맡기면 팀원이 받고, 상태를 보고, 닫으면 팀원이 끝난다. 팀원은 자기 git worktree 를 가질 수 있고, 리더를 다시 이은 뒤 `team$resume` 으로 되살린다 | RFC-032 | 통과 13/13 |
| FR-SES-8 | 끝난 세션도 마지막 질문으로 찾을 수 있고, `--sessions` 는 이어 갈 수 있는 세션만 보인다 | RFC-016, RFC-031 | 통과 3/3 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| SES-01 | FR-SES-1 | CLI | `byj session list` | exit 0 | 통과 |  |
| SES-02 | FR-SES-1 | CLI | `byj session path zzz` | exit 1 | 통과 |  |
| SES-03 | FR-SES-1 | CLI | `byj session rename zzz name` | exit 1, 출력 `zzz` | 통과 |  |
| SES-04 | FR-SES-2 | CLI | `byj run -r '' -p mock` | exit 2 | 통과 | byj-1v78.14 |
| SES-05 | FR-SES-2 | CLI | `byj run -r nosuchid -p mock` | exit 1, 출력 `no persisted session named 'nosuchid'` | 통과 | byj-1v78.28 |
| SES-19 | FR-SES-2 | CLI | `printf "/restart, /quit" \| byj -p mock` | 턴 없는 /restart 뒤 'could not resume' 가 없음 | 통과 | byj-1v78.30 |
| SES-06 | FR-SES-3 | CLI | `byj session teams` | exit 0, 출력 `no teams` | 통과 |  |
| SES-07 | FR-SES-3 | CLI | `byj session migrate` | exit 0, 출력 `0 moved` | 통과 |  |
| SES-08 | FR-SES-3 | CLI | `byj session watch zzz` | exit 1, 출력 `no live session` | 통과 |  |
| SES-09 | FR-SES-3 | CLI | `byj session delegates` | exit 0, 출력 `no delegated` | 통과 |  |
| SES-10 | FR-SES-3 | CLI | `byj session attach zzz` | exit 1, 출력 `no delegated session zzz` | 통과 |  |
| SES-11 | FR-SES-4 | CLI | `byj turns rewind zzz 1` | exit 1, 출력 `not kept` | 통과 |  |
| SES-12 | FR-SES-4 | CLI | `byj turns undo zzz` | exit 1, 출력 `no rewind` | 통과 |  |
| SES-13 | FR-SES-4 | CLI | `byj turns fork zzz 1` | exit 1, 출력 `no session zzz` | 통과 |  |
| SES-14 | FR-SES-1 | CLI | `byj session list` | exit 0, 출력 `1798101933629-edb443e1` | 통과 |  |
| SES-15 | FR-SES-4 | CLI | `byj turns list 1798101933629-edb443e1` | exit 0, 출력 `파일 작업` | 통과 |  |
| SES-16 | FR-SES-4 | CLI | `byj turns diff 1798101933629-edb443e1 1` | exit 0, 출력 `docs/새파일.md` | 통과 | byj-1v78.13 |
| SES-17 | FR-SES-4 | TUI(tmux) | `/rewind` | 화면에 `파일 작업` | 통과 |  |
| SES-20 | FR-SES-4 | TUI(tmux) | `/undo-turn 1` | 턴 1 이 만든 docs/새파일.md 가 없어짐 | 통과 |  |
| SES-18 | FR-SES-2 | TUI(tmux) | `/clear` | 화면에 `(?s).*` | 통과 |  |
| SES-21 | FR-SES-2 | TUI(tmux) | `전체 화면에서 /restart` | 입력창이 다시 뜨고 resume 오류 없음 | 통과 |  |
| SES-22 | FR-SES-5 | TUI(tmux) | `없는 도구를 부르는 턴` | 모델에게 `UNBOUND TOOL` 을 알리고 턴이 답으로 끝남 | 통과 |  |
| SES-23 | FR-SES-5 | TUI(tmux) | `agent$explore 를 부르는 턴` | 하위 에이전트의 답과 최종 답이 화면에 | 통과 |  |
| SES-24 | FR-SES-5 | TUI(tmux) | `/compact 뒤 질문` | 압축 요약이 다음 모델 호출에 실림 | 통과 |  |
| SES-25 | FR-SES-6 | TUI(tmux) | `읽을 수 없는 답 1번 뒤 정상 답` | 다시 청해 받은 답이 화면에 | 통과 |  |
| SES-26 | FR-SES-6 | TUI(tmux) | `읽을 수 없는 답 연속 3번` | `Agent stopped` 와 그 이유 | 통과 |  |
| SES-27 | FR-SES-6 | TUI(tmux) | `읽을 수 없는 답이 섞인 두 턴 뒤 /status` | 하단과 /status 의 턴·호출·토큰 수가 같음 | 통과 | byj-1v78.36 |
| SES-28 | FR-SES-5 | TUI(tmux) | `없는 도구만 부르는 답` | 안내가 없는 도구 호출은 세지 않는다고 말함 | 통과 | byj-1v78.37 |
| SES-29 | FR-SES-4 | TUI(tmux) | `/fork` | `forked as` 와 옆에 열렸다는 안내 | 통과 |  |
| SES-30 | FR-SES-4 | TUI(tmux) | `/fork 2` | 턴 2 전의 대화로 분기하고 파일도 그때로 돌아감 | 통과 |  |
| SES-31 | FR-SES-5 | TUI(tmux) | `agent$edit 를 부르는 턴` | 파일이 바뀌고 두 답이 화면에 | 통과 |  |
| SES-32 | FR-SES-7 | TUI(tmux) | `team$create, team$spawn, team$assign` | 팀원이 뜨고 맡긴 일이 팀원의 모델 입력에 감 | 통과 |  |
| SES-33 | FR-SES-7 | TUI(tmux) | `team$status` | 팀원 tester 가 살아 있음 | 통과 |  |
| SES-34 | FR-SES-7 | TUI(tmux) | `team$close` | 닫았다고 답하고 팀원 프로세스가 없음 | 통과 |  |
| SES-35 | FR-SES-3 | TUI(tmux) | `라이브 세션을 session watch 로 보며 한 턴을 돌리고 /quit` | 턴 시작과 답 이벤트가 나오고 세션이 끝나면 exit 0 | 통과 |  |
| SES-36 | FR-SES-7 | TUI(tmux) | `team$spawn 에 worktree: true` | 팀원이 자기 git worktree 를 가짐 | 통과 |  |
| SES-37 | FR-SES-7 | TUI(tmux) | `리더를 끝내고 -r 로 이은 뒤 team$status` | 팀원이 live 가 아니고 team$resume 를 안내 | 통과 |  |
| SES-38 | FR-SES-7 | TUI(tmux) | `team$resume` | 두 팀원이 같은 이름으로 다시 뜸 | 통과 |  |
| SES-39 | FR-SES-7 | TUI(tmux) | `되살린 뒤 team$assign` | 맡긴 일이 팀원의 모델 입력에 감 | 통과 |  |
| SES-40 | FR-SES-7 | TUI(tmux) | `팀원 둘인 팀의 team$close` | 팀원 프로세스가 없고 답이 화면에 | 통과 |  |
| SES-41 | FR-SES-3 | TUI | `/drive 뒤 /usage` | 비드 턴의 호출까지 세어 상태줄의 호출 수와 같음 | 통과 | byj-1v78.54 |
| SES-42 | FR-SES-3 | CLI | `첫 질문이 여러 줄인 세션의 byj session list` | 한 세션이 한 행 | 통과 | byj-1v78.55 |
| SES-43 | FR-SES-7 | TUI | `/assistant 로 worktree 팀원을 띄워 커밋을 맡김` | 커밋이 팀원 브랜치에만 생기고 master 는 그대로 | 통과 |  |
| SES-44 | FR-SES-7 | TUI | `커밋이 있는 팀원의 team$close` | 팀원은 끝나고 worktree 와 브랜치는 남음 | 통과 |  |
| SES-45 | FR-SES-7 | TUI | `/handover 새 세션` | 새 세션이 brief 를 받아 답하고 두 세션이 live | 통과 |  |
| SES-46 | FR-SES-8 | CLI | `이어 갈 세션이 없을 때 byj --sessions` | `no saved sessions` | 통과 | byj-1v78.65 |
| SES-47 | FR-SES-8 | TUI(tmux) | `session$list` | 행에 그 세션의 마지막 질문이 있음 | 통과 |  |
| SES-48 | FR-SES-8 | TUI(tmux) | `session$list 로 끝난 세션 찾기` | 끝난 세션이 마지막 질문과 함께 나옴 | 통과 |  |
| SES-49 | FR-SES-1 | CLI | `byj session list --json` | JSON | 통과 |  |
| SES-50 | FR-SES-2 | TUI(tmux) | `/restart` 두 번 뒤 `/quit` | `session closed` 는 한 줄, 재개 명령을 보임 | 통과 | byj-1v78.78 |
| SES-51 | FR-SES-2 | TUI(tmux) | `쓸 수 없는 HOME 에서 byj -p mock` | 어느 폴더에 쓸 수 없는지 한 줄, exit 1. `ask` 는 답함 | 통과 | byj-1v78.76 |
| SES-52 | FR-SES-3 | CLI(tmux) | `byj run --serve -q 첫째 -q 둘째` | 두 질문이 첫 두 턴으로 돌고, 안내는 `byj ask --attach` | 통과 | byj-1v78.88, byj-1v78.89 |
| SES-53 | FR-SES-3 | CLI(tmux) | `턴 중인 --serve 세션에 ask --attach, 턴 중 Ctrl-C` | 기다렸다 답함. Ctrl-C 는 턴을 취소하고 1초 안에 exit 0 | 통과 | byj-1v78.86 |
| SES-54 | FR-SES-1 | CLI, TUI(tmux) | `session.edn 이 깨진 세션을 session list, run -r ID 로 연다` | 목록이 읽지 못한 파일을 말하고, 새로 시작하되 그 파일은 `session.edn.unread-…` 로 남음 | 통과 | byj-1v78.96 |
| SES-55 | FR-SES-7 | TUI(tmux) | `팀 없이 부르기, 같은 이름의 팀원, 없는 팀원, 빈 일` | 저마다 이유와 다음에 할 일을 말함 | 통과 |  |
| SES-56 | FR-SES-7 | TUI(tmux) | `팀원 프로세스를 kill -9 한 뒤 team$status, team$assign, team$resume, team$close` | 죽은 것을 말하고 `team$resume` 을 알림. 되살아나고, 닫으면 프로세스가 남지 않음 | 통과 | byj-1v78.100 |

## 검증하지 않은 것

- 실제 모델로 하는 팀원의 작업 (대역만)
