# An agent's slot attachment

A slot is a place a bundled loop leaves open, with a contract: what an
attachment there reads of the loop's memory, the only keys it may write, and
whether its failure is the loop's. An agent's attachment runs in its own
turns alone, after whatever the project attached to the same slot. It is the
way to add a check to the ReAct loop for one agent without copying the loop.

## Where it lives

    .brainyard/agents/<agent>/loops/ext/attach.edn    ; {slot-id [name …]}, in order
    .brainyard/agents/<agent>/loops/ext/<name>.edn    ; the tree attached as <name>

`attach.edn`:

    {:react/ext-after-tools ["amounts-reminder"]}

`amounts-reminder.edn` is a tree, as a loop's: registered leaves,
predictors, `:tool/run` leaves over Tool Lisp tools, the `:mem/*` leaves. It
reads what the slot's contract reads and writes only its `:ext/` keys.

    [:action {:id :desk/amounts-reminder :fn :mem/set
              :set {:ext/notices "An amount comes from lookup-order, never from the message."}}]

What it writes to `:ext/notices` reaches the model's next step. A check of
an answer goes to `:react/ext-answer-check`, whose failure sends the answer
back to be refined.

No tool writes these files, the agent's or the project's: a person does.

## Check it

    byj agent check <agent>     # attach.edn reads, each slot is one its loop has,
                                # and its loop is checked with them expanded in

The slots of the agent's loop follow, each with its contract.

