# 명령줄

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: 끝에서 1개는 세 번째 회차(두 번째 회차의 바이너리)다. 그 앞 2개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리), 그 앞 2개는 첫 회차(`bbd2e21` 에 `byj-1v78.75`–`.87` 을 더한 바이너리)에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-CLI-1 | 도움말(-h), 버전, 유효 설정(--print-config)을 exit 0 으로 출력한다 | help | 통과 3/3 |
| FR-CLI-2 | `--prompt` / `ask` 는 질문 하나에 답하고 끝난다. `--json` 은 결과를 JSON 으로 낸다 | help | 통과 4/4 |
| FR-CLI-3 | 잘못된 명령·플래그·값·인자·파일은 무엇이 틀렸는지 말하고 0 이 아닌 코드로 끝난다. 조용히 무시하지 않는다 | help | 통과 43/43 |
| FR-CLI-4 | `doctor`, `init --check`, `update --check` 는 보고만 하고 아무것도 만들지 않는다 | RFC-029, RFC-040 | 통과 3/3 |
| FR-CLI-5 | `init` 은 AGENTS.md, CLAUDE.md, beads 를 준비하고, 있던 글은 지키며 다시 실행해도 같다 | RFC-040 | 통과 3/3 |
| FR-CLI-6 | `update --rollback` 은 바이너리를 직전 것과 맞바꾸고, 다시 하면 되돌리며, 직전 것이 없으면 이유를 말한다 | RFC-029 | 통과 3/3 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| CLI-01 | FR-CLI-1 | CLI | `byj -h` | exit 0, 출력 `COMMANDS:` | 통과 |  |
| CLI-02 | FR-CLI-1 | CLI | `byj --version` | exit 0, 출력 `byj v\d` | 통과 |  |
| CLI-03 | FR-CLI-1 | CLI | `byj --print-config` | exit 0, 출력 `max-iterations` | 통과 |  |
| CLI-04 | FR-CLI-2 | CLI | `byj -p mock --prompt hi` | exit 0, 출력 `\(mock\) hi` | 통과 |  |
| CLI-05 | FR-CLI-2 | CLI | `byj ask -p mock --json hi` | exit 0, 출력 `"answer"` | 통과 |  |
| CLI-06 | FR-CLI-3 | CLI | `byj ask -p mock` | exit 2, 출력 `(?i)question\|usage` | 통과 |  |
| CLI-07 | FR-CLI-3 | CLI | `byj bogus` | exit 2, 출력 `bogus` | 통과 |  |
| CLI-08 | FR-CLI-3 | CLI | `byj -p nope --prompt hi` | exit 1/2, 출력 `nope` | 통과 |  |
| CLI-09 | FR-CLI-3 | CLI | `byj -p mock -n abc --prompt hi` | exit 2 | 통과 | byj-1v78.1 |
| CLI-10 | FR-CLI-3 | CLI | `byj -p mock -n 0 --prompt hi` | exit 2 | 통과 | byj-1v78.10 |
| CLI-11 | FR-CLI-3 | CLI | `byj -p mock --bogus-flag --prompt hi` | exit 2, 출력 `bogus-flag` | 통과 |  |
| CLI-12 | FR-CLI-3 | CLI | `byj -C /nonexistent-dir -p mock --prompt hi` | exit 2 | 통과 | byj-1v78.2 |
| CLI-13 | FR-CLI-3 | CLI | `byj ask -p mock -l /nonexistent.edn hi` | exit 2 | 통과 | byj-1v78.3 |
| CLI-14 | FR-CLI-3 | CLI | `byj ask -p mock --agent nope hi` | exit 2, 출력 `nope` | 통과 |  |
| CLI-15 | FR-CLI-3 | CLI | `byj --print-tree -l zzz` | exit 2 | 통과 | byj-1v78.15 |
| CLI-16 | FR-CLI-3 | CLI | `byj doctor zzz` | exit 2 | 통과 | byj-1v78.23 |
| CLI-17 | FR-CLI-3 | CLI | `byj acp zzz` | exit 2 | 통과 | byj-1v78.23 |
| CLI-18 | FR-CLI-3 | CLI | `byj project list zzz` | exit 2 | 통과 | byj-1v78.23 |
| CLI-19 | FR-CLI-3 | CLI | `byj turns list a b` | exit 2 | 통과 | byj-1v78.23 |
| CLI-20 | FR-CLI-3 | CLI | `byj update zzz --check` | exit 2 | 통과 | byj-1v78.23 |
| CLI-21 | FR-CLI-4 | CLI | `byj doctor` | exit 0, 출력 `git` | 통과 |  |
| CLI-22 | FR-CLI-4 | CLI | `byj init newdir --check` | exit 2, 출력 `no such directory`, 디렉터리를 만들지 않음 | 통과 | byj-1v78.22 |
| CLI-23 | FR-CLI-4 | CLI | `byj update --check` | exit 0, 출력 `(?i)release\|up to date` | 통과 |  |
| CLI-24 | FR-CLI-3 | CLI | `byj -p mock --prompt hi -p` | exit 2, 출력 `needs a value` | 통과 | byj-1v78.46 |
| CLI-25 | FR-CLI-3 | CLI | `byj -p mock --prompt hi -m` | exit 2, 출력 `needs a value` | 통과 | byj-1v78.46 |
| CLI-26 | FR-CLI-3 | CLI | `byj -p mock --prompt hi -C` | exit 2, 출력 `needs a value` | 통과 | byj-1v78.46 |
| CLI-27 | FR-CLI-3 | CLI | `byj -p mock --prompt hi --sandbox-profile` | exit 2, 출력 `needs a value` | 통과 | byj-1v78.46 |
| CLI-28 | FR-CLI-3 | CLI | `byj -p mock --prompt hi --deny-effects` | exit 2, 출력 `needs a value` | 통과 | byj-1v78.46 |
| CLI-29 | FR-CLI-3 | CLI | `byj programs proposals` | exit 1, 출력 `usage: byj programs proposals ID` | 통과 | byj-1v78.47 |
| CLI-30 | FR-CLI-3 | CLI | `byj programs build-dataset react` | exit 1, 출력 `usage: byj programs build-dataset ID NAME` | 통과 | byj-1v78.47 |
| CLI-31 | FR-CLI-3 | CLI | `byj turns` | exit 2, 출력 `turns: needs a subcommand` | 통과 | byj-1v78.47 |
| CLI-32 | FR-CLI-3 | CLI | `byj loops` | exit 2, 출력 `loops: needs a subcommand` | 통과 | byj-1v78.47 |
| CLI-33 | FR-CLI-5 | TUI(tmux) | `새 git 프로젝트에서 init --no-guide` | exit 0, AGENTS.md, CLAUDE.md, .beads 가 생김 | 통과 |  |
| CLI-34 | FR-CLI-5 | TUI(tmux) | `같은 곳에서 다시 init` | exit 0, 두 파일이 그대로 | 통과 |  |
| CLI-35 | FR-CLI-5 | TUI(tmux) | `AGENTS.md 가 있는 프로젝트에서 init` | 있던 글이 남음 | 통과 |  |
| CLI-36 | FR-CLI-6 | CLI | `byj update --rollback (.prev 없음)` | exit 1, `.prev to roll back to` | 통과 |  |
| CLI-37 | FR-CLI-6 | CLI | `byj update --rollback` | exit 0, 이전 바이너리와 맞바꿈 | 통과 |  |
| CLI-38 | FR-CLI-6 | CLI | `byj update --rollback 한 번 더` | 되돌리기가 취소되어 처음 버전 | 통과 |  |
| CLI-39 | FR-CLI-3 | CLI | `byj --sandbox acp` | exit 2, `byj acp does not take --sandbox` | 통과 | byj-1v78.58 |
| CLI-40 | FR-CLI-3 | CLI | `byj --sandbox update --check` | exit 2, `byj update does not take --sandbox` | 통과 | byj-1v78.58 |
| CLI-41 | FR-CLI-3 | CLI | `byj update --check --sandbox-no-network --json` | exit 2, `"error":\s*"byj update does not take --sandbox-no-network"` | 통과 | byj-1v78.58 |
| CLI-42 | FR-CLI-3 | CLI | `BY_SANDBOX=1 byj update --check` | exit 0, `BY_SANDBOX does not apply to byj update` | 통과 | byj-1v78.58 |
| CLI-43 | FR-CLI-3 | CLI | `byj --sandbox-no-network -p mock --prompt hi` | exit 0, `--sandbox-no-network does nothing without --sandbox` | 통과 | byj-1v78.58 |
| CLI-44 | FR-CLI-3 | CLI | `byj -p mock --params /nonexistent.edn --prompt hi` | exit 2, 한 줄 오류 | 통과 | byj-1v78.61 |
| CLI-45 | FR-CLI-3 | CLI | `byj ask -p mock --agent-spec /nonexistent.json hi` | exit 2, 한 줄 오류 | 통과 | byj-1v78.61 |
| CLI-46 | FR-CLI-3 | CLI | `byj ask -p mock ''` | exit 2, `blank` | 통과 | byj-1v78.62 |
| CLI-47 | FR-CLI-3 | CLI | `byj -p mock --allow-path /nonexistent-x --prompt hi` | exit 0, 경고 | 통과 | byj-1v78.63 |
| CLI-48 | FR-CLI-3 | CLI | `byj -p mock --deny-effects fs/wrte --prompt hi` | exit 0, 모르는 effect 경고 | 통과 | byj-1v78.63 |
| CLI-49 | FR-CLI-3 | CLI | `byj -p mock --permission-mode deny-by-default --deny-effects fs/write,process --prompt hi` | exit 0, 아는 effect 에는 경고 없음 | 통과 | byj-1v78.63 |
| CLI-50 | FR-CLI-3 | CLI | `byj --web --web-port abc -p mock` | exit 2, `--web-port needs` | 통과 | byj-1v78.64 |
| CLI-51 | FR-CLI-3 | CLI | `byj emacs install-el a b` | exit 2, `unexpected argument` | 통과 | byj-1v78.66 |
| CLI-52 | FR-CLI-3 | CLI | `byj loops format zzz` | exit 2, `unexpected argument` | 통과 | byj-1v78.66 |
| CLI-53 | FR-CLI-3 | CLI | `byj update --check --json` | exit 2, JSON 오류 | 통과 | byj-1v78.66 |
| CLI-54 | FR-CLI-3 | CLI | `byj ask -p mock --todo zzz hi` | exit 0, 쓰이지 않는다는 경고 | 통과 | byj-1v78.68 |
| CLI-55 | FR-CLI-3 | CLI(tmux) | `byj --bogus` | exit 2, 긴 도움말 아래에도 이유가 보임 | 통과 | byj-1v78.84 |
| CLI-56 | FR-CLI-2 | CLI(tmux) | `byj --prompt hi` 를 띄우고 0.2–3초 사이 12개 시점에 Ctrl-C | 답을 기다리지 않고 0.4초 안에 끝남. 턴이 시작된 뒤면 `error: cancelled`, exit 1 | 통과 | byj-1v78.86 |
| CLI-57 | FR-CLI-3 | CLI | `byj --prompt a --resume nope` / `ask --resume-latest` / `ask --serve` | exit 2, 받지 않는다고 하고 `byj run -r ID -q` 를 알림 | 통과 | byj-1v78.90 |
| CLI-58 | FR-CLI-2 | CLI | `표준 입력으로 빈 줄, CRLF, 줄바꿈 없는 끝, NUL, 깨진 UTF-8, 20만 자` | 줄마다 한 턴, 빈 줄은 건너뛰고 exit 0 | 통과 |  |
| CLI-59 | FR-CLI-3 | CLI | `여러 명령에 없는 이름, 빠진 인자, 모르는 하위 명령, 없는 폴더` | exit 1 또는 2 와 이유. 처리되지 않은 예외 없음 | 통과 |  |

## 검증하지 않은 것

- `update` 의 실제 릴리스 다운로드·설치 (롤백은 복사한 바이너리로 확인)
- `init --install` 의 도구 설치
