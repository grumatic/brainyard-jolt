# 세션과 턴

검증한 빌드: `byj v0.3.25-103-gdffbb17 (dffbb17, byj-self-test, 2026-12-23T22:34:27+09:00)`

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-SES-1 | 세션을 나열하고, 위치를 말하고, 이름을 바꾼다 | RFC-016 | 통과 4/4 |
| FR-SES-2 | 저장된 세션을 재개·초기화·재시작한다. 없는 세션은 거절한다 | RFC-016 | 통과 5/5 |
| FR-SES-3 | 라이브 세션·팀·위임 세션을 조회한다 | RFC-031, RFC-032 | 통과 5/5 |
| FR-SES-4 | 턴을 git 스냅샷으로 남기고 비교·되돌리기·분기한다 | RFC-069 | 통과 7/7 |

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
| SES-14 | FR-SES-1 | CLI | `byj session list` | exit 0, 출력 `1798033097514-25442798` | 통과 |  |
| SES-15 | FR-SES-4 | CLI | `byj turns list 1798033097514-25442798` | exit 0, 출력 `파일 작업` | 통과 |  |
| SES-16 | FR-SES-4 | CLI | `byj turns diff 1798033097514-25442798 1` | exit 0, 출력 `docs/새파일.md` | 통과 | byj-1v78.13 |
| SES-17 | FR-SES-4 | TUI(tmux) | `/rewind` | 화면에 `파일 작업` | 통과 |  |
| SES-20 | FR-SES-4 | TUI(tmux) | `/undo-turn 1` | 턴 1 이 만든 docs/새파일.md 가 없어짐 | 통과 |  |
| SES-18 | FR-SES-2 | TUI(tmux) | `/clear` | 화면에 `(?s).*` | 통과 |  |
| SES-21 | FR-SES-2 | TUI(tmux) | `전체 화면에서 /restart` | 입력창이 다시 뜨고 resume 오류 없음 | 통과 |  |

## 검증하지 않은 것

- 라이브 세션 `watch` 의 성공 경로
- 팀 구성과 재개
- Claude Code·Codex 위임 세션
- `/fork` 의 성공 경로
