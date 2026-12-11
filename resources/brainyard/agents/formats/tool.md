# An agent's tool

A tool of the agent's own is a Tool Lisp body over the tools the agent can
call, offered in its turns alone. The rule a business holds to (a refund is
no more than the order) belongs in one: the model can be asked, a tool is
obeyed.

## Where it lives

    .brainyard/agents/<agent>/tools/<name>.edn    ; what it is
    .brainyard/agents/<agent>/tools/<name>.clj    ; its body

Its id is `user$tool$<agent>$<name>`, and the agent is granted it whatever
its `:tools` say. A loop calls it with a `:tool/run` leaf; a ReAct turn's
model calls it by its id. A project's tools are `.brainyard/tools/`, as
`user$tool$<name>`, for every agent its `:tools` grant them to.

`<name>.edn`:

    {:name "issue-refund"
     :description "Record a refund of at most the order's amount."
     :input-schema [:map [:order_id :string] [:amount :int]]
     :output-schema [:or [:map [:refund-id :string]] [:map [:error-message :string]]]}

`<name>.clj` is one `(fn [args] …)`, below. Its body may call what the
agent's turns can call: its other tools, the project's tools it is granted,
and the primitives its `:tools` name. A person's body may also use, for that
call, a primitive the agent's allow list leaves out but nothing denies; one
a model writes (`tool$create :agent`) may not.

## Check it

    byj agent check <agent>     # every tool compiles, and calls only what it can reach
    byj agent test <agent>      # cases that call it

The language its body is written in follows, as the model reads it.

