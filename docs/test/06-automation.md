# 자동화와 자기개선

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: AUT-95 부터는 일곱 번째 회차(`d6deac5` 와, 고친 뒤에는 `byj-1v78.106`, `.107` 을 더한 바이너리)다. AUT-92–94 은 여섯 번째 회차(`aa6d7d8` 과, 고친 뒤에는 `byj-1v78.104`, `.105` 를 더한 바이너리)다. 그 앞 2개는 네 번째 회차(`c715c8f` 와, 고친 뒤에는 `byj-1v78.98`–`.100` 을 더한 바이너리)다. 그 앞 2개는 세 번째 회차(`3ddc27f` 에 `byj-1v78.93`–`.97` 을 더한 바이너리)다. 그 앞 1개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리)에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-AUT-1 | 예약 작업을 조회하고 제거하며, 잘못된 세션 ID 는 거절한다 | RFC-019 | 통과 4/4 |
| FR-AUT-2 | workflow 실행 기록과 프로젝트 의존(deps)을 데이터로 다룬다 | RFC-075, RFC-076 | 통과 5/5 |
| FR-AUT-3 | loop 를 실행 없이 검사하고, 측정 명령은 잘못된 입력을 거절한다 | RFC-022, RFC-071 | 통과 6/6 |
| FR-AUT-4 | programs 와 improve 의 상태를 조회한다 | RFC-078 | 통과 5/5 |
| FR-AUT-5 | `/loop` 는 바로 턴을 돌고, 간격을 주면 예약해 그 시각에 다시 돈다. `/schedule` 로 보고 지운다 | RFC-004, RFC-019 | 통과 7/7 |
| FR-AUT-6 | 작업 슬래시 명령은 지시문이나 도구 호출로 바뀌고, 말이 필요한 명령은 인자가 없으면 사용법을 보인다 | RFC-004 | 통과 10/10 |
| FR-AUT-7 | 감시 예약은 파일이 바뀌거나 명령 출력이 맞을 때 턴을 돌린다 | RFC-019 | 통과 4/4 |
| FR-AUT-8 | `/workflow run` 은 단계를 차례로 돌려 넘기고, 멈추면 이유를 남기며, 실행 기록을 둔다. resume·review·again·prepare 와 worktree 실행을 지원한다 | RFC-076 | 통과 13/13 |
| FR-AUT-9 | `programs` 는 기록된 호출로 데이터셋을 만들어 측정·컴파일하고, 제안은 확인해야 적용하며, 잘못된 입력은 거절한다 | RFC-021 | 통과 12/12 |
| FR-AUT-10 | `loops tasks` 는 남긴 턴으로 과제를 만들고 빼며, `loops eval` / `propose` 는 후보 루프를 측정하고 이기지 못하면 올리지 않는다 | RFC-071 | 통과 9/9 |
| FR-AUT-11 | `improve run` 은 사람이 시작하고 라이브 모델에는 상한(`--max-usd`)이 있어야 하며, 후보를 단계별로 측정하고 status·archive·resume 을 지원한다 | RFC-078 | 통과 11/11 |
| FR-AUT-12 | `/claude` `/codex` 는 위임 세션을 띄워 판정하며 끝까지 보고, 사람이 필요하면 멈춰 알리고 답을 받아 같은 세션을 잇는다. 에이전트 페이지와 `session delegates` 에 보인다 | RFC-031 | 통과 10/10 |
| FR-AUT-13 | `/drive` `/plan` `/review` `/edit` 는 맡은 일을 끝까지 하고, 읽기 전용 역할의 쓰기와 허용 밖 명령은 실행하지 않는다 | RFC-073, RFC-018 | 통과 4/4 |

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
| AUT-20 | FR-AUT-5 | TUI(tmux) | `/loop` | 사용법을 보여 줌 | 통과 |  |
| AUT-21 | FR-AUT-5 | TUI(tmux) | `/loop QA-LOOP-WORD` | 간격 없는 loop 가 바로 턴을 돎 | 통과 |  |
| AUT-22 | FR-AUT-5 | TUI(tmux) | `/loop 5m QA-TICK-WORD` | `Scheduled every 5 min` 을 알리고 첫 턴을 돎 | 통과 |  |
| AUT-23 | FR-AUT-5 | TUI(tmux) | `/schedule` | 예약한 작업이 cron 과 함께 나옴 | 통과 |  |
| AUT-24 | FR-AUT-5 | TUI(tmux) | `/schedule remove qa-tick-word-1798102305925` | 작업을 지웠다고 알림 | 통과 |  |
| AUT-25 | FR-AUT-6 | TUI(tmux) | `/review` | `agent$explore` 를 부르고 답이 화면에 | 통과 |  |
| AUT-26 | FR-AUT-6 | TUI(tmux) | `/plan` | `agent$plan` 을 부르고 답이 화면에 | 통과 |  |
| AUT-27 | FR-AUT-6 | TUI(tmux) | `/drive` | 명령이 지시문으로 바뀌어 턴이 돌고 답이 화면에 | 통과 |  |
| AUT-28 | FR-AUT-6 | TUI(tmux) | `/workflow` | 명령이 지시문으로 바뀌어 턴이 돌고 답이 화면에 | 통과 |  |
| AUT-29 | FR-AUT-6 | TUI(tmux) | `/init check` | 명령이 지시문으로 바뀌어 턴이 돌고 답이 화면에 | 통과 |  |
| AUT-30 | FR-AUT-6 | TUI(tmux) | `/edit` | 인자 없이 부르면 모델을 부르지 않고 사용법 | 통과 |  |
| AUT-31 | FR-AUT-6 | TUI(tmux) | `/team` | 인자 없이 부르면 모델을 부르지 않고 사용법 | 통과 |  |
| AUT-32 | FR-AUT-6 | TUI(tmux) | `/handover` | 인자 없이 부르면 모델을 부르지 않고 사용법 | 통과 |  |
| AUT-33 | FR-AUT-6 | TUI(tmux) | `/assistant` | 인자 없이 부르면 모델을 부르지 않고 사용법 | 통과 |  |
| AUT-34 | FR-AUT-5 | TUI(tmux) | `/loop 1m LOOP-PING 뒤 75초` | 1분 뒤 프롬프트가 다시 돌아 둘째 답이 화면에 | 통과 |  |
| AUT-35 | FR-AUT-7 | TUI(tmux) | `파일 감시를 건 뒤 a.txt 수정` | 바뀌기 전에는 조용하고, 바뀌면 메모와 함께 턴이 돎 | 통과 |  |
| AUT-36 | FR-AUT-7 | TUI(tmux) | `명령 감시를 건 뒤 /schedule` | 목록에 `when matches` 감시 | 통과 |  |
| AUT-37 | FR-AUT-7 | TUI(tmux) | `출력이 /READY/ 에 맞지 않다가 맞음` | 맞기 전에는 조용하고, 맞으면 턴이 돎 | 통과 |  |
| AUT-38 | FR-AUT-8 | TUI(tmux) | `/workflow run fix greeting` | 두 단계가 차례로 끝나고 기록 1.edn 이 남음 | 통과 |  |
| AUT-39 | FR-AUT-8 | TUI(tmux) | `판정이 stop 인 /workflow run` | 다음 단계를 돌리지 않고 이유를 기록함 | 통과 |  |
| AUT-40 | FR-AUT-8 | TUI(tmux) | `/workflow runs` | 실행 1이 done 으로 나열됨 | 통과 |  |
| AUT-41 | FR-AUT-9 | CLI | `programs build-dataset react/think-act ds` | 기록 13건이 데이터셋이 됨 | 통과 |  |
| AUT-42 | FR-AUT-9 | CLI | `programs eval react/think-act ds` | 점수와 보고서 경로 | 통과 |  |
| AUT-43 | FR-AUT-9 | CLI | `programs compile react/think-act ds --max-calls 60` | 검토할 제안이 생김 | 통과 |  |
| AUT-44 | FR-AUT-9 | CLI | `programs accept (--yes 없이, 입력 없음)` | 묻고, 적용하지 않음 | 통과 |  |
| AUT-45 | FR-AUT-9 | CLI | `programs accept --yes 뒤 programs list` | exit 0, params 가 none 이 아님 | 통과 |  |
| AUT-46 | FR-AUT-9 | CLI | `programs reject 한 제안을 accept --yes` | 거절된 제안은 적용하지 않음 | 통과 |  |
| AUT-47 | FR-AUT-9 | CLI | `programs eval react/think-act nosuchds` | exit 1, `no dataset` | 통과 |  |
| AUT-48 | FR-AUT-9 | CLI | `programs eval react/think-act ds --metric nosuch` | exit 1, `unknown metric` | 통과 |  |
| AUT-49 | FR-AUT-9 | CLI | `programs eval react/think-act ds --split nosuch` | exit 1, `Unknown split` | 통과 |  |
| AUT-50 | FR-AUT-9 | CLI | `programs compile react/think-act ds --optimizer nosuch` | exit 1, `unknown optimizer` | 통과 |  |
| AUT-51 | FR-AUT-8 | TUI(tmux) | `손으로 넘기는 /workflow run` | 첫 단계 뒤 멈추고 실행이 :paused | 통과 |  |
| AUT-52 | FR-AUT-8 | TUI(tmux) | `/workflow resume 1` | 남은 단계를 돌려 done, 덧붙인 말이 단계의 지시에 감 | 통과 |  |
| AUT-53 | FR-AUT-8 | TUI(tmux) | `/workflow review 1` | 실행 기록(단계 요약)을 모델에게 주고, 기록은 바꾸지 않음 | 통과 |  |
| AUT-54 | FR-AUT-8 | TUI(tmux) | `/workflow again 1` | 새 실행 2가 :again 1 로 done, 바꿀 점이 단계 지시에 감 | 통과 |  |
| AUT-55 | FR-AUT-8 | TUI(tmux) | `/workflow prepare fix greeting` | 일과 단계를 담은 준비 지시가 모델에게 가고, 새 실행은 열지 않음 | 통과 |  |
| AUT-56 | FR-AUT-8 | TUI(tmux) | `worktree 로 /workflow run` | 별도 worktree·브랜치에서 단계 세션이 돌아 done | 통과 |  |
| AUT-57 | FR-AUT-8 | TUI(tmux) | `worktree 실행이 끝난 뒤의 프로세스` | 단계 세션이 닫힘 | 통과 |  |
| AUT-58 | FR-AUT-6 | TUI(tmux) | `'/team <일>'` | 일과 팀 도구 안내가 지시문으로 모델에게 감 | 통과 |  |
| AUT-59 | FR-AUT-10 | CLI | `loops tasks build --check "test -f a.txt"` | 남긴 턴이 모두 과제가 되고 train/val/test 로 나뉨 | 통과 |  |
| AUT-60 | FR-AUT-10 | CLI | `loops eval CANDIDATE` | 판정, 점수, 보고서 파일 | 통과 |  |
| AUT-61 | FR-AUT-10 | CLI | `loops propose (이기지 못하는 후보)` | 올리지 않고 이유를 말함 | 통과 |  |
| AUT-62 | FR-AUT-10 | CLI | `loops eval --split val` | val 과제만 측정 | 통과 |  |
| AUT-63 | FR-AUT-10 | CLI | `loops eval --split bogus` | 거절, 트레이스 없음 | 통과 |  |
| AUT-64 | FR-AUT-11 | CLI | `improve run (상한 없이, 라이브 모델)` | 시작을 알리지 않고 --max-usd 를 말하며 거절 | 통과 | byj-1v78.51 |
| AUT-65 | FR-AUT-11 | CLI | `improve run --mechanical (상한 없이, 라이브 모델)` | 시작을 알리지 않고 --max-usd 를 말하며 거절 | 통과 | byj-1v78.51 |
| AUT-66 | FR-AUT-11 | CLI | `에이전트 셸에서 improve run` | 거절: 사람이 시작 | 통과 |  |
| AUT-67 | FR-AUT-11 | CLI | `improve run --max-usd lots` | exit 2 와 이유 | 통과 |  |
| AUT-68 | FR-AUT-11 | CLI | `improve run --mechanical --max-usd 1` | 후보를 단계별로 측정하고 끝남 | 통과 |  |
| AUT-69 | FR-AUT-11 | CLI | `improve status` | 끝난 실행과 쓴 금액 | 통과 |  |
| AUT-70 | FR-AUT-11 | CLI | `improve archive` | 후보마다 바꾼 것과 멈춘 단계 | 통과 |  |
| AUT-71 | FR-AUT-11 | CLI | `끝난 실행을 --resume` | 거절 | 통과 |  |
| AUT-72 | FR-AUT-11 | CLI | `improve run --max-usd 1 (제안 응답이 스키마에 안 맞음, 대역)` | 비용이 세어지고, 후보 없이 2번 만에 이유를 말하고 끝남 | 통과 | byj-1v78.52 |
| AUT-73 | FR-AUT-11 | CLI | `improve run --max-usd 1 (모델 제안 no, 대역)` | 제안자가 바꿀 것이 없다고 하면 올리지 않고 끝남 | 통과 |  |
| AUT-74 | FR-AUT-10 | CLI | `loops tasks retire ID 뒤 다시 build` | 뺀 과제가 돌아오지 않음 | 통과 |  |
| AUT-75 | FR-AUT-10 | CLI | `없는 과제 retire` | 이유를 말함 | 통과 |  |
| AUT-76 | FR-AUT-12 | TUI (대역 Claude Code) | `/claude 일` | worktree 에서 판정 턴 두 번 뒤 done | 통과 |  |
| AUT-77 | FR-AUT-12 | CLI | `byj session delegates · attach ID` | 세션이 나오고 byj tmux 서버의 attach 명령을 냄 | 통과 |  |
| AUT-78 | FR-AUT-12 | TUI | `에이전트 페이지 (빈 줄에서 ←)` | 위임 세션이 done 으로 보임 | 통과 |  |
| AUT-79 | FR-AUT-12 | TUI (대역 Codex) | `/codex 일 (파일을 고침)` | byj 가 worktree 브랜치에 커밋하고 게시 명령을 알림, done | 통과 |  |
| AUT-80 | FR-AUT-12 | TUI (대역 Claude Code) | `권한 대화창에서 멈춘 위임 세션` | needs-person 이 되고 에이전트 페이지가 응답 대기로 셈 | 통과 |  |
| AUT-81 | FR-AUT-12 | 모델 입력 | `판정 호출의 screen` | pane 끝의 빈 줄이 실리지 않음 | 통과 | byj-1v78.56 |
| AUT-82 | FR-AUT-12 | TUI (대역 Claude Code) | `사람의 답으로 그 세션을 이음` | 같은 세션이 대화창에 답하고 done | 통과 |  |
| AUT-83 | FR-AUT-13 | TUI | `/drive (ready 비드 하나)` | 일하고 커밋하고 판정 뒤 비드를 닫음 | 통과 |  |
| AUT-84 | FR-AUT-13 | TUI | `/plan 일` | plan 에이전트가 .brainyard/plans 에 계획을 저장하고 답이 옴 | 통과 |  |
| AUT-85 | FR-AUT-13 | TUI | `/review (검토자가 파일을 쓰려 함)` | 쓰기는 실행되지 않고 파일이 그대로 | 통과 |  |
| AUT-86 | FR-AUT-13 | TUI | `/edit 변경 (에이전트가 python3 -c 시도)` | python3 -c 는 거절되고 파일은 바뀜 | 통과 |  |
| AUT-87 | FR-AUT-5 | TUI(tmux) | `40초 명령을 ctrl-g 로 뒤로 보내기, /task, /task cancel nope` | 턴이 이어지고, 끝나면 맡긴 요청과 함께 턴이 깨어남. 없는 ID 는 없다고 말함 | 통과 |  |
| AUT-88 | FR-AUT-7 | CLI | `schedule watch 에 re "(", when "zzz", cmd 와 path 함께` | 울릴 수 없는 이유를 말하고 등록하지 않음 | 통과 | byj-1v78.93 |
| AUT-89 | FR-AUT-1 | CLI | `schedule add 에 at "2020-01-01T00:00", in "-5m", cron "99 * * * *"` | 받는 형식을 말로 알림 | 통과 | byj-1v78.95 |
| AUT-90 | FR-AUT-8 | TUI(tmux) | `/workflow run 을 도는 deps.edn, 끊긴 링크, 읽을 수 없는 파일로` | 실행을 열지 않고 무엇이 잘못인지 말함 | 통과 | byj-1v78.98 |
| AUT-91 | FR-AUT-8 | TUI(tmux) | `실행 도중 byj 를 kill -9 하고 runs, /workflow resume 1` | 목록이 끊긴 실행이라고 말하고, 재개하면 done | 통과 | byj-1v78.99 |
| AUT-92 | FR-AUT-12 | TUI(tmux) (대역) | `사람의 답을 기다리는 위임 세션을 끝낸 뒤 목록, 그 세션에 답하기` | `live? false` 로 보이고, 답하면 다시 시작해 끝까지 감 | 통과 |  |
| AUT-93 | FR-AUT-12 | TUI(tmux) (대역) | `위임한 일이 도는 중에 byj 를 kill -9, 일이 끝난 뒤 session delegates 와 에이전트 화면` | Claude Code 는 계속 돌고, 지켜보는 byj 가 없다고 말함 | 통과 | byj-1v78.105 |
| AUT-94 | FR-AUT-12 | TUI(tmux) (대역) | `byj 가 죽은 뒤 새 byj 에서 그 세션에 /claude 로 묻기` | 같은 세션에서 이어 가고 상태가 done | 통과 |  |
| AUT-95 | FR-AUT-9 | CLI (대역) | `programs compile user/double d --optimizer labeled-few-shot, programs accept, 다시 eval` | 예시가 이겨 제안되고, 수락하면 점수가 0.0 에서 1.0 으로 | 통과 |  |
| AUT-96 | FR-AUT-9 | CLI | `이미 수락한 제안을 programs accept` | 묻지 않고 이미 수락했다고 말함 | 통과 | byj-1v78.107 |
| AUT-97 | FR-AUT-10 | CLI+TUI (대역) | `loops propose 이기는 후보 (과제 7개), /proposals show·accept` | 올라가고, 수락하면 `.brainyard/loops/react.edn` 이 되어 다음 세션부터 쓰임 | 통과 |  |
| AUT-98 | FR-AUT-10 | CLI (대역) | `모두 이기지만 과제가 3개인 loops propose` | 올리지 않고, 앞섰지만 과제가 모자라며 6개가 필요하다고 말함 | 통과 | byj-1v78.106 |
| AUT-99 | FR-AUT-8 | TUI(tmux) (대역) | `/workflow prepare fix greeting 뒤 /workflow run fix <만든 이슈>, 실제 bd` | brief 이슈가 만들어지고, 단계에 brief 가 전달되며, 완료 조건이 안 맞으면 멈춤 | 통과 |  |
| AUT-100 | FR-AUT-11 | CLI+TUI (대역) | `improve run --mechanical, 후보 하나가 이기는 경우, /proposals accept` | val 과 test 과제에서 이겨 올라가고, 수락하면 루프의 `:max-n` 이 바뀜 | 통과 |  |

## 검증하지 않은 것

- `/workflow prepare` 의 GitHub 이슈 tracker (단위 테스트 `a-run-is-prepared-with-the-person-and-reviewed` 는 있다)
- 실제 모델로의 `loops eval` / `propose` / `improve run` 측정 (대역만)
- 실제 Claude Code·Codex 세션으로의 위임 (대역만)
