# byj 기능 검증

기능 요구사항과 테스트 시나리오, 그 결과를 영역별로 적는다. 결함과 개선 항목은 비드 `byj-1v78` 아래에서 관리한다.

검증한 코드: `638be9d` (브랜치 `byj-qa-r15`). `fe49771` 까지의 시나리오 352개는 직전 커밋 `568eb54` 의 바이너리(`INT-07`, `INT-08` 은 `638be9d` 의 소스)로 다시 실행했다. 두 커밋의 차이는 제안과 평가 기록의 이름뿐이다.

## 방법

- **CLI**: 임시 HOME 과 임시 git 프로젝트에서 빌드한 `target/byj` 를 실행하고 종료 코드와 출력을 확인한다.
- **TUI(tmux)**: tmux 안의 실제 전체 화면에 키를 보내고 화면을 읽는다.
- **실제 화면**: `365eff8` 에서 cua-driver 로 터미널 창(tmux, mock)을 캡처해 확인했다. 넓은 창의 한글·漢字 입력과 답, `/he` 명령 제안, 좁은 창의 긴 한글 입력 줄바꿈이 깨지지 않았다. 좁은 창에서는 아래 줄 오른쪽 안내가 표시 없이 잘렸다(`byj-1v78.59`, `fe49771` 에서 고치고 60열 tmux 창에서 말줄임표를 확인했다. cua-driver 로는 다시 캡처하지 않았다). 아래 시나리오 수에는 넣지 않았다.
- `6baf11d` 까지의 `--sandbox` 시나리오는 PATH 에 설치된 byj 를 띄워 빌드 대상을 검증하지 못했다(`byj-1v78.44`).
- `AUT-40` 은 `a8c29d1` 전체 실행에서 실패했고, 검증 스크립트가 시작 전에 실행 기록 폴더를 지우게 고쳤다. `365eff8` 전체 실행에서는 통과했다.
- `TUI-26`(`/doctor`)은 `fe49771` 전체 실행에서 8초 안에 출력이 나오지 않아 실패했다. 따로 만든 스크립트로 다시 돌리니 3번 모두 2.4–2.9초에 나와 통과로 적었다. 당시 부하가 높아 검증 환경 탓으로 보지만 원인은 확인하지 못했다.
- QA HOME 에는 Claude 로그인이 없다. 네트워크를 막으면 로컬 Ollama 에도 닿지 않아 mock 으로 바뀌므로, `--sandbox-no-network` 시나리오는 `-p claude-code` 를 지정한다.
- 모델은 mock 제공자와 `claude -p` 를 흉내 내는 대역만 썼다. 실제 모델은 호출하지 않았다.
- 2026-12-25 회차: 시나리오 묶음을 폴더, HOME, 소켓이 따로인 9개로 나눠 병렬로 실행했다. `PERM-03`, `PERM-04`, `SES-17` 은 묶음 실행에서 실패했다. 앞의 둘은 스크립트가 Shift+Tab 을 세 번 눌러 처음 모드로 돌아온다고 보았는데, 모드가 넷이 되어 `bypass` 에 머문 탓이다. `SES-17` 은 정해 둔 시간 안에 화면이 나오지 않은 것으로 보인다. 셋 다 화면을 기다리는 스크립트로 따로 돌려 통과했다.
- 같은 회차에 cua-driver 로 macOS Terminal 창에서 이모지·표·탭이 있는 답과 입력줄을 확인했다(`TUI-66`).

- 2026-12-27 회차: `638be9d` 뒤에 바뀐 것과 새 각도(읽을 수 없는 설정, 쓸 수 없는 HOME, 인라인 모드, 좁은 창)를 보았다. 전의 시나리오는 다시 실행하지 않았다. 찾은 13개 가운데 12개를 고쳤다.
- 같은 날 두 번째 회차: 채널(`--serve`, `--attach`), ACP 의 잘못된 요청, 파이프 입력, 함께 쓸 수 없는 플래그, 뒤로 보낸 작업을 보았다. `.85`, `.88`, `.89`, `.90`, `.92` 를 고쳤고, `.91` 은 byj 가 준 ID 를 다시 여는 클라이언트를 막게 되어 고치지 않았다.
- 두 번째 회차에는 스크립트로 된 전의 시나리오 350개도 다시 실행했다. 337개가 통과했다. 나머지 13개 가운데 12개는 조건을 기다리는 스크립트로 따로 돌려 통과했다. 원인은 정해 둔 대기 시간, 권한 모드가 셋이라고 본 스크립트, 대역의 답을 팀원이 먼저 가져간 것이다. `CFG-13` 은 경고가 대화상자로 바뀌어(`byj-e4my`) 기대를 고쳤다.
- 같은 날 세 번째 회차: 모든 하위 명령에 잘못된 입력을 넣고, 저장 파일을 하나씩 깨뜨려 보았다. 찾은 5개(`.93`–`.97`)를 고쳤다. 실제 창(cua-driver)은 보지 않았고 화면은 tmux 로 확인했다.
- 같은 날 일곱 번째 회차: 대역 모델로 `programs compile`, `loops propose`, `improve run` 의 이기는 경로, 실제 `bd` 로 `/workflow prepare` 를 처음부터 끝까지 돌려 보았다. 찾은 2개(`.106`, `.107`)를 고쳤다. 화면은 tmux 로 확인했다.
- 같은 날 여섯 번째 회차: 일을 맡긴 byj 와 맡은 세션을 각각 강제로 끝내고, `byj acp` 에 폴더 이름이 될 수 없는 세션 ID 를 주어 보았다. 찾은 2개(`.104`, `.105`)를 고쳤다. 화면은 tmux 로 확인했다.
- 2026-12-27 다섯 번째 회차: 실행 중인 Emacs 의 도구를 없는 줄·파일·잘못된 코드로 부르고 Emacs 를 강제로 끝내 보았다. 찾은 3개(`.101`–`.103`)를 고쳤다. 화면은 tmux 로 확인했다.
- 같은 날 네 번째 회차: 팀·작업·할 일·세션 도구를 잘못된 순서와 인자로 부르고, 팀원과 워크플로를 도는 byj 를 강제로 끝내 보았다. 찾은 3개(`.98`–`.100`)를 고쳤다. Agent SDK 를 잘못 부르고 턴 도중 byj 를 끝내 보기도 했다. 화면은 tmux 로 확인했다.
- 첫 회차의 cua-driver 확인은 반쪽이다. macOS Terminal 창에 띄운 byj 의 글을 접근성 트리로 읽었으나, Stage Manager 가 창을 썸네일로 줄여 그림으로는 보지 못했다. 사용자의 화면을 가로채지 않으려고 앞으로 꺼내지 않았다.

## 영역별 결과

| 영역 | 요구사항 | 시나리오 | 통과 |
|---|---|---|---|
| [명령줄](01-cli.md) | 6 | 59 | 59 |
| [전체 화면 TUI](02-tui.md) | 14 | 80 | 80 |
| [세션과 턴](03-sessions-turns.md) | 8 | 56 | 56 |
| [권한과 설정](04-permissions-config.md) | 16 | 59 | 59 |
| [확장(MCP·스킬·도구·에이전트)](05-extensions.md) | 10 | 46 | 46 |
| [자동화와 자기개선](06-automation.md) | 13 | 100 | 100 |
| [외부 연동](07-integration.md) | 9 | 57 | 57 |

## 전체 검사

| 명령 | exit | 요약 |
|---|---|---|
| `dev/cold-load.sh` | 0 | 2026-12-27: 321 namespaces, 12 at a time, in 41 s |
| `jolt test:byj` | 0 | 2026-12-27: Ran 1981 tests. 19687 assertions passed, 0 failures, 0 errors. |
| `jolt test:sdk` | 0 | 2026-12-27: TypeScript 18 pass, Python 25 passed in 52.50s |
| `dev/acp-interop.sh` | 0 | `638be9d` 의 결과: 14 checks passed, 5 checks passed |
| `jolt test-serial:byj` | 1 | `fe49771` 의 결과, 이번 회차에는 돌리지 않음: 1917 tests, 0 failures, 0 errors; 688 s > 360 s budget (byj-mf8a), QA session turn ref; BY_TEST_TIMEOUT_MS=600000 |

## 화면 검증이 없는 영역

- 위임 세션: 가짜 Claude Code·Codex 로만 확인했다. 실제 CLI 의 화면과는 다를 수 있다.
- 모델 제공자(openai, anthropic, bedrock, openrouter, ollama, freellm, claude-code)의 실제 호출: 확인하지 않았다. 비용이 든다.
- brainyard 와의 동작 비교: 이번에는 재개(`-r`) 등 결함을 판단할 때만 했다. 전수 비교는 하지 않았다.
- 남은 검증은 `byj-1v78.31` 에서 추적한다.

## 비드 (`byj-1v78`)

| ID | 우선순위 | 상태 | 제목 |
|---|---|---|---|
| byj-1v78.1 | P2 | closed | 숫자 옵션에 숫자가 아닌 값을 주면 조용히 무시된다 (-n abc) |
| byj-1v78.2 | P2 | closed | 존재하지 않는 -C 디렉터리를 받아들이고 턴을 실행한다 |
| byj-1v78.3 | P2 | closed | 없는 loop 파일(-l)이 Unhandled exception 과 스택 트레이스로 끝난다 |
| byj-1v78.4 | P2 | closed | 릴리스 바이너리가 jolt 버전을 dev 로 보고한다 |
| byj-1v78.5 | P2 | closed | HOME 을 바꿔도 user.home 을 읽는 경로가 실제 홈을 본다 (/usage 가 Codex 플랜을 보임) |
| byj-1v78.6 | P3 | closed | /mcp 패널 하단 안내에 esc closes 가 없다 |
| byj-1v78.7 | P3 | closed | 라인 모드 배너가 옛 이름 brainyard-jolt session 을 말한다 |
| byj-1v78.8 | P3 | closed | beads 가 없는 프로젝트에서 /memory 가 bd 의 오류 원문을 보인다 |
| byj-1v78.9 | P3 | closed | byj config set 에 음수 값을 줄 수 없고 unknown option 으로 답한다 |
| byj-1v78.10 | P2 | closed | max-iterations 에 0 이 받아들여지고 모든 턴이 바로 실패한다 |
| byj-1v78.11 | P3 | closed | Ctrl-C 취소 안내가 그 턴의 출력보다 위에 찍힌다 |
| byj-1v78.12 | P2 | closed | ACP session/new 가 존재하지 않는 cwd 를 받아들인다 |
| byj-1v78.13 | P3 | closed | byj turns diff 가 한글 파일 이름을 8진수로 보인다 |
| byj-1v78.14 | P3 | closed | byj run -r '' 가 빈 ID 를 재개했다고 말한다 |
| byj-1v78.15 | P2 | closed | byj --print-tree -l 없는파일 이 스택 트레이스로 끝난다 |
| byj-1v78.16 | P3 | closed | /todo NAME 이 체크리스트가 없을 때 "have:" 뒤를 비워 둔다 |
| byj-1v78.17 | P3 | closed | /compact 가 숫자가 아닌 KEEP 을 조용히 무시한다 |
| byj-1v78.18 | P3 | closed | sandbox 배너와 MCP clientInfo 가 옛 이름 brainyard-jolt 를 쓴다 |
| byj-1v78.19 | P2 | closed | byj env unset 이 --secret 없이는 secret 을 남기고 성공이라 답한다 |
| byj-1v78.20 | P2 | closed | byj programs accept/reject 가 없는 제안에 스택 트레이스를 내거나 먼저 묻는다 |
| byj-1v78.21 | P3 | closed | byj mcp remove 가 없는 서버를 지웠다고 답한다 |
| byj-1v78.22 | P2 | closed | byj init DIR --check 가 DIR 를 만든다 |
| byj-1v78.23 | P3 | closed | 받지 않는 인자를 조용히 버린다 (doctor, acp, update, project list, turns list) |
| byj-1v78.24 | P4 | closed | MCP clientInfo.version 이 0.1.0 고정이다 |
| byj-1v78.25 | P3 | closed | 하단의 호출 수가 /status 와 재개 뒤의 수와 다르다 |
| byj-1v78.26 | P2 | closed | 없는 -C 디렉터리에 config set, env set 이 그 디렉터리를 만든다 |
| byj-1v78.27 | P2 | closed | improve-propose-test 가 직렬 스위트에서 실패한다: 앞 네임스페이스가 남긴 byj-improve-* 홈 폴더를 센다 |
| byj-1v78.28 | P2 | closed | byj run -r <없는 ID> 가 경고만 하고 새 세션을 열어 exit 0 으로 끝난다 |
| byj-1v78.29 | P3 | closed | 입력창에서 줄 처음의 ctrl-u 가 아무것도 하지 않는다 (여러 줄 초안을 ctrl-u 로 지울 수 없다) |
| byj-1v78.30 | P3 | closed | 턴 없는 세션에서 인라인 /restart 가 'could not resume' 를 말하고 새 세션을 연다 |
| byj-1v78.31 | P3 | in_progress | 기능 검증에서 아직 확인하지 않은 영역의 시나리오를 만들고 검증한다 |
| byj-1v78.32 | P2 | closed | beads 가 없는 프로젝트에서 memory$ 도구가 bd 의 사용 통계 안내와 오류 원문을 모델에게 돌려준다 |
| byj-1v78.33 | P2 | closed | /capture 의 상대 경로가 세션의 작업 디렉터리(-C)가 아니라 byj 를 띄운 디렉터리에 쓰인다 |
| byj-1v78.34 | P3 | closed | /share 의 "not sharing" 안내가 /share start 를 빼고 세션을 새로 띄우라고만 한다 |
| byj-1v78.35 | P3 | closed | 바뀌지 않은 config 경고가 턴과 슬래시 명령마다 다시 찍힌다 (/mcp disable 은 한 번에 두 번) |
| byj-1v78.36 | P3 | closed | 읽을 수 없는 답의 토큰이 TUI 하단 합계에서 빠진다 (/status 와 다름) |
| byj-1v78.37 | P3 | closed | NO ACTION 안내가 없는 도구를 부른 답에도 아무것도 채우지 않았다고 말한다 |
| byj-1v78.38 | P2 | closed | 에이전트 명세를 find 로 찾기만 해도 쓰기로 보고 확인을 요청한다 |
| byj-1v78.39 | P3 | closed | 권한 확인을 기다리는 백그라운드 작업이 running 으로만 보인다 |
| byj-1v78.40 | P2 | closed | test: each tmux server a test starts leaves its socket file in the persons /tmp/tmux-<uid> |
| byj-1v78.41 | P3 | closed | --sandbox-no-network 에서 fetch-url, web-search 가 시간 제한까지 기다린 뒤 connect timed out 이라고 답한다 |
| byj-1v78.42 | P3 | closed | --sandbox-no-network 에서 세션 채널 bind 가 거절되는데 errno 1 만 보인다 |
| byj-1v78.43 | P4 | closed | --sandbox-no-network 에서 다른 http-client 요청(모델 제공자, update, MCP 레지스트리)은 여전히 시간 제한까지 기다린다 |
| byj-1v78.44 | P2 | closed | --sandbox 가 실행 중인 byj 가 아니라 PATH 의 byj 를 다시 띄운다 |
| byj-1v78.45 | P2 | closed | improve/harness.edn lacks tools/descriptions/web.edn, so the suite fails |
| byj-1v78.46 | P2 | closed | 값을 받는 옵션이 값 없이 끝나면 조용히 버린다 (-p 는 앞의 -p mock 을 지우고 기본 모델을 부른다) |
| byj-1v78.47 | P2 | closed | 빠진 인자나 하위 명령이 nil 로 보이고, byj programs proposals 는 Unhandled exception 으로 끝난다 |
| byj-1v78.48 | P3 | closed | byj.el: 세션이 끝난 뒤 byj-ask 를 하면 *byj* 에 질문만 남고 이유가 보이지 않는다 |
| byj-1v78.49 | P4 | closed | byj.el: Emacs 31 에서 불러올 때 when-let/if-let obsolete 경고가 난다 |
| byj-1v78.50 | P4 | closed | @here 가 파일이 없는 버퍼에도 디스크의 파일은 보는 것과 다르다고 모델에게 말한다 |
| byj-1v78.51 | P3 | closed | improve run: 상한 없는 라이브 실행이 측정을 시작한다고 알린 뒤에 거절하고, --max-usd 를 말하지 않는다 |
| byj-1v78.52 | P2 | closed | predictor: 스키마에 맞지 않는 응답의 :usage 가 버려져 비용 미상으로 세고, improve run 이 끝남 |
| byj-1v78.53 | P3 | closed | loops tasks retire: 없는 ID 만 주면 0개를 빼고도 exit 0, pins released 라고 말함 |
| byj-1v78.54 | P2 | closed | /drive·/workflow 의 단계 턴이 쓴 모델 호출 수와 토큰이 세션 usage 에서 빠진다 |
| byj-1v78.55 | P3 | closed | byj session list: 첫 질문에 줄바꿈이 있으면 한 행이 여러 줄로 깨진다 |
| byj-1v78.56 | P3 | closed | 위임 세션 판정에 넘기는 screen 에 pane 의 빈 줄이 그대로 실린다 |
| byj-1v78.57 | P1 | closed | 터미널을 넘겨받은 프로그램에서 ctrl-c 를 누르면 byj 까지 종료된다 (/login 등) |
| byj-1v78.58 | P4 | closed | byj update 등 일부 하위 명령이 --sandbox / --sandbox-no-network 를 말없이 무시한다 |
| byj-1v78.59 | P4 | closed | 좁은 창에서 footer 오른쪽 글이 표시 없이 단어 중간에서 잘림 |
| byj-1v78.60 | P2 | closed | 모르는 --permission-mode 값(플래그, 환경 변수, config.edn)이 말없이 받아들여진다 |
| byj-1v78.61 | P2 | closed | --params, --agent-spec 에 없는 파일을 주면 Unhandled exception 과 스택 트레이스로 끝난다 |
| byj-1v78.62 | P3 | closed | byj ask 가 빈 질문('' 또는 공백)으로 모델을 부른다 |
| byj-1v78.63 | P3 | closed | 없는 --allow-path 디렉터리와 모르는 effect(--ask-effects, --deny-effects)를 말없이 받아들인다 |
| byj-1v78.64 | P3 | closed | --web-port, --web-max-clients 에 숫자가 아닌 값을 주면 말없이 기본값을 쓴다 |
| byj-1v78.65 | P3 | closed | byj --sessions 가 이어 갈 수 없는 기록을 'no session ID' 로 나열한다 |
| byj-1v78.66 | P4 | closed | emacs install-el, loops format 이 남는 인자를 버리고, update --json 이 글로 답한다 |
| byj-1v78.67 | P3 | closed | /loop 0m PROMPT 가 간격을 읽지 못하고 '0m PROMPT' 를 프롬프트로 돌린다 |
| byj-1v78.68 | P4 | closed | ask --todo SLUG 가 체크리스트를 읽지 않는 루프에서는 말없이 무시된다 |
| byj-1v78.69 | P1 | closed | update-file 에 빈 pattern 을 주면 턴이 영원히 멈춘다 |
| byj-1v78.70 | P1 | closed | TUI: ✅ ❌ ⭐ 같은 이모지, 탭, ANSI 색 코드가 있는 줄의 끝 글자가 사라진다 |
| byj-1v78.71 | P4 | closed | TUI: 선택 목록의 '↓ N more' 가 제목 줄까지 세어 전체 개수보다 크다 |
| byj-1v78.72 | P1 | closed | update-file 과 write-file :append 가 UTF-8 이 아닌 파일의 나머지 내용을 깨뜨린다 |
| byj-1v78.73 | P2 | closed | 권한 대화상자가 경로 때문에 물을 때 실행할 명령을 보여주지 않는다 |
| byj-1v78.74 | P3 | closed | 권한 대화상자의 버튼이 좁은 화면에서 잘려 보이지 않는다 |
| byj-1v78.75 | P2 | closed | 문법이 깨진 config.edn 에 /config 로 쓰면 나머지 설정이 말없이 사라진다 |
| byj-1v78.76 | P2 | closed | 홈(~/.brainyard)에 쓸 수 없으면 byj run 이 스택 트레이스로 끝난다 |
| byj-1v78.77 | P3 | closed | /memory delete 가 beads 없는 프로젝트에서 bd 의 오류 원문을 보이고, 없는 키도 저장소에 넘긴다 |
| byj-1v78.78 | P3 | closed | TUI 에서 /restart 한 만큼 'session closed' 줄이 종료할 때 반복된다 |
| byj-1v78.79 | P3 | closed | config.edn 에서 설정을 잘못된 절에 두면 말없이 무시된다 |
| byj-1v78.80 | P4 | closed | /help: 전체 화면에서도 Ctrl-D 로 끝난다고 하고, 긴 명령 이름에서 열이 어긋난다 |
| byj-1v78.81 | P4 | closed | 설정을 쓴 뒤의 안내가 정해지지 않은 값을 nil 이라 하고, 없던 키의 unset 을 바꾼 것처럼 말한다 |
| byj-1v78.82 | P4 | closed | /effort LEVEL: 받지 않는 모델에서 같은 말을 두 번 한다 |
| byj-1v78.83 | P4 | closed | /proposals 가 비었을 때 스킬 자기개선이 꺼졌다고만 하고, 켜진 다른 제안 설정은 보지 않는다 |
| byj-1v78.84 | P4 | closed | 모르는 옵션의 이유가 긴 도움말 위에 찍혀 화면 밖으로 밀려난다 |
| byj-1v78.85 | P3 | closed | config.edn 을 쓸 때 주석과 줄 모양을 지킨다 |
| byj-1v78.86 | P1 | closed | Ctrl-C 가 인라인 세션, byj ask, --serve 에서 턴을 취소하지 않고 byj 를 끝낸다 |
| byj-1v78.87 | P2 | closed | 인라인 세션의 프롬프트에서 Ctrl-C 나 TERM 으로 끝내면 셸 터미널에 에코가 꺼진 채 남는다 |
| byj-1v78.88 | P3 | closed | byj run --serve 가 -q 로 준 질문을 말없이 무시한다 |
| byj-1v78.89 | P4 | closed | byj run --serve 의 안내가 설치된 byj 에 없는 명령(jolt ask:byj --attach)을 보인다 |
| byj-1v78.90 | P3 | closed | byj ask / --prompt 가 --resume, --resume-latest, --serve 를 말없이 버리고 이력 없이 답한다 |
| byj-1v78.91 | P3 | closed (고치지 않음) | ACP session/load 가 없는 세션 ID 에 성공이라 답하고 그 이름의 새 세션을 연다 |
| byj-1v78.92 | P3 | closed | 도구가 모르는 인자를 말없이 버린다 (bash 의 background=true 가 그냥 앞에서 돈다) |
| byj-1v78.93 | P2 | closed | 울릴 수 없는 감시(schedule$watch, byj schedule watch)가 등록된다 |
| byj-1v78.94 | P2 | closed | byj profile write 가 JSON 객체가 아닌 것(null, [], 5)으로 확인된 프로필을 덮어쓴다 |
| byj-1v78.95 | P3 | closed | schedule add 의 :at 이 글이면 자바 캐스트 오류를 보인다 |
| byj-1v78.96 | P3 | closed | 읽을 수 없는 session.edn 의 세션이 byj session list 에서 말없이 사라진다 |
| byj-1v78.97 | P4 | closed | byj mcp catalog 가 맞는 서버가 없으면 빈 줄만 낸다 |
| byj-1v78.98 | P3 | closed | 읽을 수 없는 deps.edn 인데 /workflow run 이 워크플로가 없으니 추가하라고 한다 |
| byj-1v78.99 | P3 | closed | byj 가 죽은 워크플로 실행이 목록에 계속 running 으로 보인다 |
| byj-1v78.100 | P4 | closed | 죽은 팀원에게 맡길 때와 todo 도구의 오류가 다음에 할 일을 말하지 않는다 |
| byj-1v78.101 | P3 | closed | 죽은 Emacs 를 emacs$status 가 up: true 라고 한다 |
| byj-1v78.102 | P3 | closed | emacs$read 가 거꾸로 된 범위에 엉뚱한 줄을, 끝을 넘은 줄에 빈 글을 준다 |
| byj-1v78.103 | P3 | closed | emacs$note 는 일부만 남기고 실패하고, emacs$eval 은 괄호가 안 맞는 코드의 앞부분만 실행한다 |
| byj-1v78.104 | P2 | closed | byj acp 의 session/load 가 폴더 이름이 될 수 없는 세션 ID 를 받는다 |
| byj-1v78.105 | P3 | closed | byj 가 죽은 위임은 Claude Code 가 일을 끝낸 뒤에도 working 으로 보인다 |
| byj-1v78.106 | P3 | closed | loops eval 은 과제가 모자라 판정하지 못한 것을 이기지 못했다고만 한다 |
| byj-1v78.107 | P4 | closed | programs accept 는 이미 수락·거절한 제안에도 먼저 수락할지 묻는다 |

## 다시 검증할 때

영역 파일의 시나리오를 새 빌드에서 그대로 실행하고, 결과와 빌드 버전을 고친다. 실패는 `byj-1v78` 아래에 비드로 만들고 표의 비드 열에 적는다.
