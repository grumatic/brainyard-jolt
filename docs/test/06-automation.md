# 자동화와 자기개선

검증한 빌드: `byj v0.3.25-127-g82f30f1 (82f30f1, byj-self-test, 2026-12-24T05:03:41+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-AUT-1 | 예약 작업을 조회하고 제거하며, 잘못된 세션 ID 는 거절한다 | RFC-019 | 통과 3/3 |
| FR-AUT-2 | workflow 실행 기록과 프로젝트 의존(deps)을 데이터로 다룬다 | RFC-075, RFC-076 | 통과 5/5 |
| FR-AUT-3 | loop 를 실행 없이 검사하고, 측정 명령은 잘못된 입력을 거절한다 | RFC-022, RFC-071 | 통과 6/6 |
| FR-AUT-4 | programs 와 improve 의 상태를 조회한다 | RFC-078 | 통과 5/5 |
| FR-AUT-5 | `/loop` 는 바로 턴을 돌고, 간격을 주면 예약해 그 시각에 다시 돈다. `/schedule` 로 보고 지운다 | RFC-004, RFC-019 | 통과 6/6 |
| FR-AUT-6 | 작업 슬래시 명령은 지시문이나 도구 호출로 바뀌고, 말이 필요한 명령은 인자가 없으면 사용법을 보인다 | RFC-004 | 통과 10/10 |
| FR-AUT-7 | 감시 예약은 파일이 바뀌거나 명령 출력이 맞을 때 턴을 돌린다 | RFC-019 | 통과 3/3 |
| FR-AUT-8 | `/workflow run` 은 단계를 차례로 돌려 넘기고, 멈추면 이유를 남기며, 실행 기록을 둔다. resume·review·again·prepare 와 worktree 실행을 지원한다 | RFC-076 | 통과 10/10 |
| FR-AUT-9 | `programs` 는 기록된 호출로 데이터셋을 만들어 측정·컴파일하고, 제안은 확인해야 적용하며, 잘못된 입력은 거절한다 | RFC-021 | 통과 10/10 |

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
| AUT-24 | FR-AUT-5 | TUI(tmux) | `/schedule remove qa-tick-word-1798057182455` | 작업을 지웠다고 알림 | 통과 |  |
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

## 검증하지 않은 것

- `/workflow prepare` 가 brief 이슈를 실제로 파일하는 것 (준비 지시가 모델에 가는 것까지만 확인), GitHub 이슈 tracker
- `improve run`, `loops eval` / `propose` 의 실제 측정
- `programs compile` 이 demo 를 실제로 바꾸는 경우 (대역에서는 모두 no-op)
