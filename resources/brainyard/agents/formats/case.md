# An agent's test case

A case is one turn of the agent on a scripted model, run by `byj agent test
<agent>` in a scratch copy of the project and held to what it expects. It
costs nothing: no model is called.

## Where it lives

    .brainyard/agents/<agent>/tests/<id>.edn

## The file

    {:question "A-1001 환불해 주세요"
     :copy     ["data"]                              ; project paths the turn needs
     :given    {"data/note.txt" "…"}                 ; files written there first
     :config   {:max-iterations 5}                   ; config keys, for this turn
     :replies  {"user/desk/classify" [{:category "refund"}]
                "react/think-act"   [{:tool-calls [{:name "user$tool$lookup-order"
                                                    :args {:order_id "A-1001"}}]}
                                     {:answer "접수되었습니다"}]}
     :expect   {:answered true
                :answer "접수"                        ; a regex the answer matches
                :failure-node nil                     ; the node the turn fails at, nil for none
                :called ["user$tool$issue-refund"]
                :not-called ["write-file"]
                :files {"data/refunds/A-1001.json" "189000"}   ; path → regex its text matches
                :no-files []
                :max-llm-calls 3}}

- `:question` is the only key a case must have. With no `:expect` it is held
  to `{:answered true}`.
- `:replies` is per predictor id, in order, the last repeating. A reply is a
  map, sent as JSON — `react/think-act`'s is filled out with what its schema
  asks and the map leaves out, so a case writes the tool calls or the answer
  — or a string, sent as it is: how a case gives a reply that does not fit.
  A predictor the case scripts nothing for fails its call, saying so.
- The scratch copy holds the project's `.brainyard/` (its `.env` and
  `.secrets.env` left out), what `:copy` names and what `:given` writes. The
  turn asks nobody and reaches nothing beyond the machine: a call `:config`
  says to ask about (`:tool-approval-patterns`) is refused, so set that only
  in a case that expects the refusal, with the tool in `:not-called`.

## Make one, run them

    byj agent record <agent> <id>       # a case you wrote the :question of, run once on a live
                                        # model, its replies (and an :expect) written into it
    byj agent test <agent> [<id> …]     # exit 1 when one fails
    byj agent eval <agent> --against <other>   # both agents on these cases, on a live model
