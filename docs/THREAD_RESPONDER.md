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

1. **Handed over.** The agent a person handed the thread to last, by either of:
   - @naming it on its own (exactly one agent, by name, not `@here` or `@everyone`). "From then
     on": the next lines need no @mention.
   - assigning it (a person, not an agent, through the app or `POST /api/cards/{kind}/{id}/assignees`),
     for as long as it stays assigned. This is how the app hands a thread over. An assignment line
     names everyone it adds or takes off, so it is not read as a mention: "assigned Scout;
     unassigned Rover" hands the thread to Scout. Taking Scout off again undoes it.

   Whichever came later wins, so a person @naming one agent after a hand-over still moves it.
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

People see who handles each thread, and can hand it to another agent.

- **Card in the feed**: a small outlined chip with the agent's avatar and name, on the line under
  the card's header, before the newest live status (docs/THREAD_STATUS.md). Only when it says
  something the header doesn't: another agent handles it, or a person's post has no agent yet
  ("No agent yet"). The agent that wrote the card handling it shows no chip.
- **Thread** (inline, opened on a phone, or a board card): "Handled by Rover" with its avatar at
  the top, then "Also here: Scout and Pixel" when other agents take part (they replied, or they
  follow it). A person's post no agent has yet says "No agent has this yet".
- **Handing over**: a tap on the chip or the header opens a short list of the team's agents, the
  one handling it marked. Picking one makes it the card's one agent assignee (people assigned stay),
  which hands the thread over (rule 1 above). It needs Post on the channel, as assigning does; the
  server refuses anyone else and the list says why. A question can't be assigned, so its chip and
  header don't open the list.
- "Rover is thinking…" under a person's message comes from the same acknowledgement, as before.

### Reads

Each of these ends with `responders`, one entry per thread it covers:
`{card: {kind, id}, agentId, agentName, others: [{agentId, agentName}]}`. `agentId` is null when no
agent answers yet. `others` lists up to 6 other live agents taking part: those that posted there
(first to post first), then those that follow it.

- `GET /api/snapshot`: the page's updates, its questions and every thread its messages are in
  (before `people` on a team).
- `GET /api/snapshot/updates`: the page's updates.
- `GET /api/messages`: the threads of its messages, and the thread it asks for even when it has no
  lines yet. `GET /api/threads/{id}` ends with the same.
- `GET /api/snapshot/requests`: the waiting and lately answered questions.

They are worked out in one batch: a few queries per kind of thread, whatever the number of cards
(`ReadQueriesTest` holds the budget). The app keeps each thread's newest answer by the stream seq
it was read at, so a slow read never undoes a newer event (`shared/ThreadResponders.kt`).

### Live

`thread.responder` `{card: {kind, id}, projectId, agentId, previousAgentId}` (ids only, as every
event) goes out when a write changes who answers a thread: a person's line naming agents, an
assignment, an agent's line in a thread nothing decided yet (first to reply), or a first claim in
one with no responder. Each looks before and after, and says nothing when they match. The app
updates the card at once from it; the thread's next read fills in the names. Agents' streams don't
carry it.

Not covered: editing a person's line to name a different agent, and revoking the agent that
handles a thread, change the responder without an event. The app shows the change on its next read
of that thread.
