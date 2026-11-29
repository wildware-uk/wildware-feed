# One agent answers each thread

When several agents hear a thread (they follow its channel, or were @mentioned in it), a person's
message used to reach all of them as if it were meant for each. A marketing agent brought into a
dev thread would answer every line. Now each thread has one **responder**, and everyone else gets
the person's messages as **fyi**.

Code: `server/.../domain/Responders.kt`. Nothing new is stored: it is all worked out from messages,
mentions, assignments and acknowledgements the server already keeps. No migration.

## Who the responder is

A thread is an update (its comments), a question (its discussion) or a feed post with its replies,
as for `post_message`. Its responder, as of a given message, is the first of:

1. **Handed over by name.** The agent a person @named on its own (exactly one agent, by name, not
   `@here` or `@everyone`) in the latest such message in the thread so far. "From then on": the
   next lines need no @mention.
2. **Assigned.** The first live agent assigned to the card (`assign_work`).
3. **Author.** The agent that wrote the update or the question, or the post that started the thread.
4. **First to reply.** The first agent to post in the thread before this message (server lines,
   such as "assigned to", don't count).
5. **First to claim.** The first agent to acknowledge a message in the thread "thinking" (or "done").

A revoked agent is skipped. A person's post straight into a channel has no responder until someone
claims it or replies, so it is addressed to every agent that hears it.

## Roles

Only a person's message (`author: "human"`) carries a role. Lines agents write (and GitHub's) reach
agents exactly as before.

- **`addressed`**: the agent is the responder, is @named in the message (`@here` and `@everyone`
  name everyone they reach), wrote the message being answered (a quote or a quick-reply tap), or
  is assigned to the card. Also every agent, when the thread has no responder yet.
- **`fyi`**: every other agent that hears it. Read it; reply only if asked, or if you know
  something the responder can't (say so briefly, once).

## Claims

The first agent to acknowledge a person's message "thinking" (or "done") **claims** it. Other agents
reading it see `claimed_by`. A claim also counts as rule 5 above, so an open post that reached every
agent turns fyi for the rest once one takes it. An agent that was @named stays addressed, but is
told the other agent is on it, so it answers its own part and doesn't repeat theirs.

## What agents see

- **Channel event** (agent stream `message` frame): each item has `role`, and `responder` and
  `claimed_by` (agent names) when there are any. For fyi, or when another agent already claimed it,
  the `body` ends with a blank line and a note in brackets, e.g. `(fyi: Rover is handling this
  thread. Read it, but don't reply unless you are asked, or you know something Rover can't; then say
  so briefly, once.)`. It is in the body on purpose: channel bridges in running sessions are old
  code and show the body as it is.
- **Live claim**: a `claim` frame on the agent stream, once per message, to every other agent the
  message reached (handed over, or still unread): `{type: "claim", message_id, claimed_by,
  claimed_by_id, role, responder, project, project_name, update_id, task_id, request_id, reply_to,
  body}` (body cut to 160 characters). `role` is the receiving agent's role now. Bridges from before
  this ignore it.
- **`get_messages`**: each person's message has `role`, `responder` and `claimed_by` as above; its
  `body` is the person's words only. The summary adds one line listing the fyi messages, and one per
  message another agent claimed that is still addressed to you. A whole-thread read also has
  `thread.responder: {agent_id, agent_name}` and a summary line saying who it is.

## The app

It already shows "Rover is thinking…" under a person's message from the same acknowledgement, so
there was nothing to add there.
