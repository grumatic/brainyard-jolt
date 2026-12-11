# An agent's predictor

A predictor is one model call with a typed signature: named inputs in, named
outputs back, checked against their schemas. A loop runs one with a
`:predictor/run` leaf.

## Where it lives

    .brainyard/agents/<agent>/predictors/user/<agent>/<name>.edn

Its id is its path under `predictors/`, without `.edn`: `user/<agent>/<name>`.
The file's `:id` must say the same. A file outside `predictors/user/` is
reached by no id. Its compiled params, when `byj programs compile --agent
<agent>` makes them, go to `.brainyard/programs/user/<agent>/<name>.edn`.

## The file

    {:id "user/desk/classify"
     :strategy :predict                 ; or :cot, which adds a reasoning field first
     :description "what it is for, in a line"
     :instructions "What the model is to do, as it reads it."
     :inputs  [[:question {:desc "the customer's message"} :string]]
     :outputs [[:category {:desc "inquiry, refund or escalate"} [:enum "inquiry" "refund" "escalate"]]
               [:order-id {:desc "the order number, or empty"} :string]]}

- `:instructions` is text, or `{:resource "…"}`, or `{:file "…"}` (beside the
  spec file).
- Each field is a malli map entry, `[key {:desc "…"} schema]`: the
  description is what the model reads about the field.
- `:outputs` may not declare `:reasoning`; `:strategy :cot` adds it.
- `:tier` (`:light`, `:standard`, `:deep`) or `:params {:lm "provider/model"}` pick
  the model it runs on.
- `:params` may hold `:demos`, `[{:inputs {…} :outputs {…}}]`, examples the
  model is shown.

## In a loop

    [:action {:id :desk/classify :fn :predictor/run :predictor "user/desk/classify"
              :in  {:question :question}             ; input ← blackboard key
              :out {:category :category}             ; blackboard key ← output
              :retries 1}]                           ; ask again when a reply does not fit

A reply that does not fit the outputs' schemas fails the step: `:retries`
asks again with what was wrong, and a `:fallback` around the leaf decides what
happens after that.

## Check it

    byj agent check <agent>                       # every predictor file loads
    byj ask --agent <agent> --print-predictor user/<agent>/<name>
    byj agent test <agent>                        # cases script its replies by id
