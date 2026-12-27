# 권한과 설정

검증한 빌드: `byj v0.3.25-140-gfe49771 (fe49771, byj-self-test, 2026-12-24T17:40:23+09:00)`

2026-12-27: 끝에서 1개는 세 번째 회차(`3ddc27f` 에 `byj-1v78.93`–`.97` 을 더한 바이너리)다. 그 앞 1개는 두 번째 회차(`d4c10fb` 에 `byj-1v78.85`, `.88`–`.92` 를 더한 바이너리), 그 앞 6개는 첫 회차(`bbd2e21` 에 `byj-1v78.75`–`.87` 을 더한 바이너리)에서 실행했다.

## 기능 요구사항

| ID | 요구사항 | 명세 | 결과 |
|---|---|---|---|
| FR-PERM-1 | Shift+Tab 으로 권한 모드를 바꾼다 | RFC-012 | 통과 1/1 |
| FR-PERM-2 | 확인이 필요한 호출은 대화상자를 띄우고, 거절하면 실행하지 않는다. 답을 기다리는 백그라운드 작업은 기다린다고 알린다 | RFC-012 | 통과 3/3 |
| FR-PERM-3 | `--sandbox` 는 실행 중인 byj 를 샌드박스에서 다시 띄우고, 프로젝트 밖에는 쓰지 못한다 | RFC-012 | 통과 4/4 |
| FR-PERM-4 | 지키는 파일(에이전트 명세)은 이름을 찾는 명령은 확인 없이 돌고, 고치는 명령은 확인을 거친다 | RFC-012 | 통과 2/2 |
| FR-CFG-1 | `config set` 은 모르는 키와 잘못된 값을 거절한다 | RFC-013 | 통과 4/4 |
| FR-CFG-2 | `-C` 가 없는 디렉터리를 가리키면 만들지 않고 거절한다 | RFC-013 | 통과 2/2 |
| FR-CFG-3 | `env set` / `unset` 은 일반 파일과 비밀 파일(`--secret`)을 구분한다 | RFC-013 | 통과 3/3 |
| FR-CFG-4 | `profile`, `project` 명령은 데이터를 읽고 쓰며 잘못된 입력을 거절한다 | RFC-073, RFC-074 | 통과 4/4 |
| FR-CFG-5 | 설정 파일의 문제는 한 번만 알린다 | RFC-013 | 통과 2/2 |
| FR-PERM-5 | `--sandbox-no-network` 는 네트워크를 막고, 네트워크가 필요한 요청(웹 도구, 모델 호출, MCP 레지스트리 등)은 기다리지 않고 바로 그렇다고 답하며, 세션 채널이 없는 이유를 말한다 | RFC-012, RFC-007 | 통과 9/9 |
| FR-PERM-6 | `--sandbox-profile FILE` 은 생성한 프로필 대신 그 파일로 가두고, 파일이 없으면 실패한다 | RFC-012 | 통과 3/3 |
| FR-PERM-7 | `bypass` 모드는 사람이 플래그, 환경 변수, Shift+Tab 으로만 켠다. 묻지 않고 실행하되 막은 도구는 계속 막고, 결과가 모드를 말한다 | RFC-012 | 통과 11/11 |
| FR-PERM-8 | 권한 대화상자는 실행될 명령 전체를 보이고, 좁은 화면에서도 모든 답을 고를 수 있다 | RFC-012, RFC-028 | 통과 4/4 |
| FR-CFG-6 | 모르는 권한 모드와 환경 변수의 잘못된 값은 쓰지 않고 그렇다고 말한다 | RFC-012, RFC-013 | 통과 2/2 |
| FR-CFG-7 | 설정 쓰기는 읽을 수 없는 파일을 덮어쓰지 않고, 무엇이 무엇으로 바뀌었는지 말한다 | RFC-013 | 통과 3/3 |
| FR-CFG-8 | 사람이 친 `/config` 는 권한 설정도 쓴다. 느슨하게 하는 것은 먼저 묻고, `bypass` 는 거절한다 | RFC-013, RFC-012 | 통과 2/2 |

## 테스트 시나리오

| ID | 요구사항 | 방법 | 입력 | 기대 | 결과 | 비드 |
|---|---|---|---|---|---|---|
| CFG-01 | FR-CFG-1 | CLI | `byj config set nope 1` | exit 1/2, 출력 `nope` | 통과 |  |
| CFG-02 | FR-CFG-1 | CLI | `byj config set max-iterations abc` | exit 1/2, 출력 `max-iterations` | 통과 |  |
| CFG-03 | FR-CFG-1 | CLI | `byj config set max-iterations -5` | exit 1/2, 출력 `max-iterations` | 통과 | byj-1v78.9 |
| CFG-04 | FR-CFG-1 | CLI | `byj config set max-iterations 0` | exit 1/2, 출력 `max-iterations` | 통과 | byj-1v78.10 |
| CFG-05 | FR-CFG-2 | CLI | `byj -C <qa>/nowhere-scen config set max-iterations 5` | exit 2, 디렉터리를 만들지 않음 | 통과 | byj-1v78.26 |
| CFG-06 | FR-CFG-2 | CLI | `echo v \| byj -C <qa>/nowhere-scen env set K` | exit 2, 디렉터리를 만들지 않음 | 통과 | byj-1v78.26 |
| CFG-07 | FR-CFG-3 | CLI | `echo v \| byj env set QA_SCEN --secret` | exit 0, 출력 `QA_SCEN` | 통과 |  |
| CFG-08 | FR-CFG-3 | CLI | `byj env unset QA_SCEN` | exit 1/2, 출력 `--secret` | 통과 | byj-1v78.19 |
| CFG-09 | FR-CFG-3 | CLI | `byj env unset QA_SCEN --secret` | exit 0, 출력 `QA_SCEN` | 통과 |  |
| CFG-10 | FR-CFG-4 | CLI | `echo 'not json' \| byj profile write` | exit 1, 출력 `not JSON` | 통과 |  |
| CFG-11 | FR-CFG-4 | CLI | `byj project list` | exit 0, 출력 `SLUG` | 통과 |  |
| CFG-12 | FR-CFG-4 | CLI | `byj project path zzz` | exit 1/2, 출력 `kind` | 통과 |  |
| PERM-01 | FR-PERM-3 | CLI | `byj --sandbox -p mock --prompt hi` | exit 0, 출력 `\(mock\) hi` | 통과 | byj-1v78.18 |
| PERM-02 | FR-PERM-1 | TUI(tmux) | `Shift+Tab` | 하단의 권한 모드 표시가 바뀜 | 통과 |  |
| PERM-03 | FR-PERM-2 | TUI(tmux) | `확인이 필요한 bash 호출에서 'n'` | 확인 대화상자가 뜨고 실행되지 않음 | 통과 |  |
| PERM-04 | FR-PERM-2 | TUI(tmux) | `확인이 필요한 bash 호출에서 'y'` | 확인 대화상자가 뜨고 실행됨 | 통과 |  |
| CFG-13 | FR-CFG-5 | TUI(tmux) | `잘못 놓인 키가 있는 config 로 턴 1개와 슬래시 명령 3개` | config 경고가 첫 턴에 대화상자로 한 번만 나옴(`byj-e4my` 부터 대화상자) | 통과 | byj-1v78.35 |
| PERM-05 | FR-PERM-4 | TUI(tmux) | `명세 파일을 find 로 찾는 bash 호출` | 확인 대화상자 없이 실행되고 답이 화면에 | 통과 | byj-1v78.38 |
| PERM-06 | FR-PERM-4 | TUI(tmux) | `명세 파일을 sed -i 로 고치는 bash 호출에서 'n'` | 확인 대화상자가 뜨고 파일이 그대로 | 통과 |  |
| PERM-07 | FR-PERM-2 | TUI(tmux) | `확인 대화상자를 답하지 않은 채 호출이 백그라운드 작업이 됨` | 모델에게 그 작업이 사람의 답을 기다린다고 알림 | 통과 | byj-1v78.39 |
| PERM-08 | FR-PERM-3 | TUI(tmux) | `--sandbox 에서 bash 로 안과 밖에 쓰기` | 안의 파일만 생기고 밖은 `Operation not permitted` | 통과 |  |
| PERM-09 | FR-PERM-3 | TUI(tmux) | `--sandbox 에서 write-file 로 밖에 쓰기` | 파일이 생기지 않고 실패를 말함 | 통과 |  |
| PERM-10 | FR-PERM-3 | TUI(tmux) | `'--sandbox' 의 자식 프로세스` | 실행 중인 바이너리가 다시 뜸 | 통과 | byj-1v78.44 |
| PERM-11 | FR-PERM-5 | TUI(tmux) | `'--sandbox' 에서 fetch-url (로컬 서버)` | `NET-OK` | 통과 |  |
| PERM-12 | FR-PERM-5 | TUI(tmux) | `'--sandbox --sandbox-no-network' 로 시작` | 세션 채널이 없는 이유를 말함 | 통과 | byj-1v78.42 |
| PERM-13 | FR-PERM-5 | TUI(tmux) | `bash 의 curl` | 연결 실패 `rc=7` | 통과 |  |
| PERM-14 | FR-PERM-5 | TUI(tmux) | `fetch-url 를 부르는 턴 (5초 안)` | 네트워크가 막혔다고 바로 답함 | 통과 | byj-1v78.41 |
| PERM-15 | FR-PERM-5 | TUI(tmux) | `web-search 를 부르는 턴 (5초 안)` | 네트워크가 막혔다고 바로 답함 | 통과 | byj-1v78.41 |
| PERM-16 | FR-PERM-6 | CLI | `byj --sandbox --sandbox-profile <qa>/prof3.sb -p mock --prompt hi` | exit 0, 출력 `\(custom\)` | 통과 |  |
| PERM-17 | FR-PERM-6 | CLI | `byj --sandbox --sandbox-profile <qa>/nosuch.sb -p mock --prompt hi` | exit 65, 출력 `No such file` | 통과 |  |
| PERM-18 | FR-PERM-6 | TUI(tmux) | `프로필이 막은 locked/ 와 그 밖에 bash 로 쓰기` | locked/ 에는 안 써지고 밖에는 써짐 | 통과 |  |
| PERM-19 | FR-PERM-5 | CLI | `byj --sandbox --sandbox-no-network -p anthropic --prompt hi (15초 안)` | 요청 없이 거절: `no request was made` | 통과 | byj-1v78.43 |
| PERM-20 | FR-PERM-5 | CLI | `byj --sandbox --sandbox-no-network -p openai --prompt hi (15초 안)` | 요청 없이 거절: `no request was made` | 통과 | byj-1v78.43 |
| PERM-21 | FR-PERM-5 | CLI | `byj --sandbox --sandbox-no-network -p bedrock --prompt hi (15초 안)` | 요청 없이 거절: `no request was made` | 통과 | byj-1v78.43 |
| PERM-22 | FR-PERM-5 | TUI(tmux) | `'--sandbox-no-network' 세션에서 /mcp find github` | 레지스트리를 묻지 않고 네트워크가 막혔다고 말함 | 통과 | byj-1v78.43 |
| PERM-23 | FR-PERM-7 | CLI | `byj ask --json --permission-mode bypass` | 물어야 할 명령이 돌고 JSON 이 `bypass` 를 말함 | 통과 |  |
| PERM-24 | FR-PERM-7 | CLI | `같은 명령을 기본 모드로` | 실행하지 않음 | 통과 |  |
| PERM-25 | FR-PERM-7 | CLI | `BY_PERMISSION_MODE=bypass` | bypass 로 돎 | 통과 |  |
| PERM-26 | FR-PERM-7 | CLI | `에이전트의 셸에서 --permission-mode bypass` | exit 2, 사람이 고른다고 말함 | 통과 |  |
| PERM-27 | FR-PERM-7 | CLI | `에이전트의 셸에서 BY_PERMISSION_MODE=bypass` | 쓰지 않음 | 통과 |  |
| PERM-28 | FR-PERM-7 | CLI | `config.edn 의 :permission-mode :bypass` | 쓰지 않고 그렇다고 말함 | 통과 |  |
| PERM-29 | FR-PERM-7 | CLI | `byj config set permission-mode bypass` | 거절 | 통과 |  |
| PERM-30 | FR-PERM-7 | CLI | `bypass 에서 :tool-deny-tools 의 도구` | 거절 | 통과 |  |
| PERM-31 | FR-PERM-7 | TUI(tmux) | `Shift+Tab 을 네 번` | bypass 를 포함해 네 모드를 돎 | 통과 |  |
| PERM-32 | FR-PERM-7 | TUI(tmux) | `bypass 에서 확인이 필요한 명령` | 대화상자 없이 돎 | 통과 |  |
| PERM-33 | FR-PERM-7 | TUI(tmux) | `bypass 를 나온 뒤 같은 명령` | 다시 물음 | 통과 |  |
| PERM-34 | FR-PERM-8 | TUI(tmux) | `70×20 에서 긴 명령의 확인` | 명령 전체를 스크롤해 볼 수 있고 제어 문자가 `^M` 으로 보임 | 통과 | byj-1v78.73 |
| PERM-35 | FR-PERM-8 | TUI(tmux) | `70×20 의 답 버튼` | 다섯 개가 두 줄로 모두 보임 | 통과 | byj-1v78.74 |
| PERM-36 | FR-PERM-8 | TUI(tmux) | `대화상자에서 Esc` | 실행하지 않음 | 통과 |  |
| PERM-37 | FR-CFG-6 | CLI | `byj -p mock --permission-mode zzz` | exit 2, 고를 수 있는 모드를 말함 | 통과 | byj-1v78.60 |
| PERM-38 | FR-CFG-6 | CLI | `BY_PERMISSION_MODE=zzz byj ask` | 경고하고 기본 모드로 돎 | 통과 | byj-1v78.60 |
| PERM-39 | FR-CFG-7 | CLI, TUI(tmux) | `괄호가 빠진 config.edn 에 config set / /config KEY VALUE` | 쓰지 않고 이유를 말함. 파일이 그대로임 | 통과 | byj-1v78.75 |
| PERM-40 | FR-CFG-5 | TUI(tmux) | `{:agnt {:config {:show-recap? false}}}` | 맞지 않는 절에 있다고 대화상자로 말함 | 통과 | byj-1v78.79 |
| PERM-41 | FR-CFG-7 | CLI, TUI(tmux) | `정해지지 않은 키의 set, unset` | `not set → 11`, `was not set` | 통과 | byj-1v78.81 |
| PERM-42 | FR-CFG-8 | TUI(tmux), --inline | `/config permission-mode auto-approve` 에서 거절 | 무엇이 느슨해지는지 묻고, 거절하면 쓰지 않음 | 통과 | byj-36u3 |
| PERM-43 | FR-CFG-8 | TUI(tmux), --inline | `/config permission-mode bypass` | 파일에는 둘 수 없다며 거절 | 통과 | byj-36u3 |
| PERM-44 | FR-PERM-8 | TUI(tmux) | `36열 16행에서 긴 한글 명령의 권한 대화상자, 100열로 키움` | 명령과 답 네 개가 모두 보이고 다시 그려짐 | 통과 |  |
| PERM-45 | FR-CFG-7 | CLI, TUI(tmux) | `주석이 있는 config.edn 에 /config 로 쓰기와 unset` | 그 값만 바뀌고 주석과 줄 모양이 그대로임 | 통과 | byj-1v78.85 |
| PERM-46 | FR-CFG-4 | CLI | `profile write 에 null, [], 5, 글` | 거절하고 프로필은 그대로 | 통과 | byj-1v78.94 |

## 검증하지 않은 것

- auto 모드의 실제 모델 판정 (가짜 claude 로 대신함)
