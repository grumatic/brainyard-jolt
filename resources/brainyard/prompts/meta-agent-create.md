Author a reusable, PERSISTENT agent from prose. It survives restarts, registers
as `agent$<name>`, and is callable as a first-class agent in the SAME turn it is
created.

You shape it through two blocks of prose:

- `instruction` — who it is and how it works. This replaces the default
  instruction for its turns, so write the whole persona: what it is for, how it
  should proceed, what it must not do, and what its answer should contain.
  Remember it starts every turn with no memory of any conversation but its own.
- `tool-context` — optional; which of its tools to reach for, and when.

With prose alone it inherits the palette of whoever dispatches it. What it may
do and which model it runs on — `tools`, `deny-tools`, `config`, `lm` — are
the person's to decide: a call that writes any of them is put to the person
first, every time, and refused where nobody can answer. Write them when the
person asked for them or agreed to them, and say why each one is there;
narrow `tools` to what the work needs rather than widen it.

Define an agent when a kind of work will recur and is worth isolating — its own
context, its own answer. Do not define one for a task you are doing once: just
do it. An agent that only rephrases the loop's own instructions costs a
delegation and returns less than doing the work yourself.

Creating a name that already exists REPLACES it and bumps its version.
