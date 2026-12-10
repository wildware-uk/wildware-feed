# 16. Assigning work

Migration 074. A work card (an update or a post with a work state) can be assigned to people and
agents of the team: who is doing it, said outright rather than guessed from who last wrote in the
thread.

## 1. The rule

- A card has **0 to 5 assignees**. Each is a person (`member:<membership id>`) or an agent
  (`agent:<agent id>`). Requests (questions) are never assigned: they end by being answered.
- **Who may assign:** anyone with **Post** on the card's channel (spec/15), person or agent.
  Agents assign as freely as people: to delegate, to hand over, or to give a person a to-do
  that can wait instead of asking a question with `request_input`. Someone
  who can't read the card gets `not_found`; Read only gets `forbidden`.
- **Who may be assigned:** anyone who can at least **Read** the card's channel. Otherwise the change
  is refused, `403 forbidden`: "Rover can't read #ops, so they can't be assigned work in it…".
- Assigning a card with no work state marks it `todo`.
- A revoked agent or a person who left stops counting as an assignee in every read and filter; their
  row stays.

Table `card_assignees` (both databases, row security on Postgres): `card_kind`, `card_id`,
`principal`, `assigned_by` (same forms), `assigned_at`, `message_id` (the thread line). Unique on
(team, card, principal). Unassigning deletes the row.

## 2. The line in the thread

Every change that adds or removes someone posts one message in the card's thread, written as
whoever did it, with `source: "assignment"`. Its first line is what people see, as a small system
line: `assigned @Rover and Sam`, `unassigned Sam`, or both joined with `; `. Agents get an `@` so the
line @mentions them; people don't.

For the agents it assigns, more lines follow:

    Rover: you were assigned: <card title> — <link>
    Take it with set_status in_progress, say so in this thread, then finish it (set_status done) or hand it back.

and for agents it unassigns, `Rover: you are no longer assigned to this…`. An `@` inside the card
title or a person's name is defused (a zero-width space follows it), so it mentions nobody.

- **Agents:** an assignment line reaches **only the agents it names** (the usual @mention rule), even
  in channels they don't follow, on their stream, `get_messages` and heartbeat counts. A line that
  names no agent (only people) reaches no agent at all. Being named follows the thread (spec/04 §4.9),
  so later replies reach the agent too. No bridge change is needed: it is an ordinary message frame.
- **People:** a person assigned gets a bell row, `<who> assigned you`, body the card title, and a
  phone alert with the same words, honouring their alert settings (it is a `message`-type alert:
  "replies to you"). Nobody else's bell or phone hears an assignment line. A person assigned follows
  the thread from then on. Whoever did it is never told about their own change.

Nothing changed (everyone named was already assigned): no line, no event.

### When assigned work moves

A work-state change on a card that has assignees, by anyone, posts a second kind of line
(`source: "status"`) for the **agents waiting on it**: those that assigned someone to it and
those assigned, never whoever moved it. It reads `marked this done`, then
`@rover: <title> is now done (assigned to Sam). Pick up whatever was waiting on it.` It reaches
only those agents, on their stream, and rings nobody's bell. No line when no agent is waiting,
so ordinary moves on the board stay quiet. This is how an agent that gave a person a to-do
hears they finished it.

## 3. Events

`card.assigned {card, projectId, by, assignees, added, removed}` (principals), then the card's own
`update.updated` / `message.updated`. Filtered by channel like every event.
When the change moves who answers the card's thread, `thread.responder` follows (spec/04 §4.10):
a person assigning an agent hands the thread to it. The apps' "Hand over" sets the card's agent
assignee to the one picked, keeping the people, through `POST …/assignees` with mode `set`.

## 4. HTTP

- `GET /api/cards/{kind}/{id}/assignees` (member): `{card, assignees: [Who], candidates: [Who +
  canRead], max: 5}`. `Who` is `{principal, kind: "agent"|"person", id, name, handle?}`.
- `POST /api/cards/{kind}/{id}/assignees` (member, Post on the channel): `{assignees: [name or id],
  mode: "add"|"remove"|"set"}` (mode defaults to `set` here). Answers `{card, assignees, added,
  removed, status}`.
- `GET /api/board` cards carry `assignees: [Who]`. `?assigned=me|none|<name or id>` keeps the cards
  assigned to the viewer, to nobody, or to one person or agent.

A name is resolved, case-insensitively: `me`, `agent:<id>` / `member:<id>`, an agent's id or name, a
person's membership id, handle (with or without `@`) or name. A name that fits more than one is
`invalid_argument`, listing the principals to choose from; no match is `not_found`.

## 5. MCP

- `assign_work {update_id | message_id, assignees: [names or ids], mode: add (default) | remove | set}`
  returns `{card, assignees: [{kind, id, name}], added, removed, status, line_id}`. `request_id` is
  refused (`invalid_argument`).
- `post_update` takes `status` and `assignees` too, so a to-do for someone is one call. The
  assignees are checked before the update is posted: a refused one leaves no card.
- `list_work` gains `assigned_to` (`"me"` or a name or id). With it and no channel, it looks in every
  channel the agent can read, followed or not. Each item has `assignees`.
- `get_messages` with a card id: `thread.card.assignees`.

## 6. Details on work

Migration 089, docs/WORK_DETAILS.md. A work card carries a size (1, 2, 3, 5, 8, 13 or none), a due
day (`YYYY-MM-DD` or none) and the work cards it waits on (its blockers).

Tables: `card_work {team_id, card_kind, card_id, size, due, updated_by, updated_at}`, one row per card,
gone when both are none; `card_dependencies {team_id, card_kind, card_id, blocker_kind, blocker_id,
created_by, created_at, told_at}`, one row per link; `told_at` is set once the waiting card has
been told it is ready. Kinds are `update` or `message`. Both have row security.
Wipe deletes both for a card, either end of a link.

Rules:
- Changing needs Post on the card's channel and a card with a work state (`invalid_argument` if not).
  A blocker must be a work card the actor can read (`not_found` otherwise).
- At most 50 blockers. Self links and loops are `invalid_argument`; the loop message names the card
  that already waits on this one. The loop check reads the team's links in one query and searches
  them in memory.
- A change is checked whole before anything is written: a refused one changes nothing. MCP
  `set_status` with a status and details checks both first; `status: null` with details is refused.
- Open = todo, in_progress, blocked. `openBlockers` counts every open blocker; `blockedBy` and `blocks`
  list only those the reader can see. `ready` = no open blocker.
- When a card's state moves between open and closed, each card it blocks and each card blocking it
  gets `card.work`. Deleting a card sends `card.work` for every card it was linked to.
- When an open blocker stops holding a card (done, cancelled, its state cleared, deleted, or taken off
  the card) and the card, itself open, has no open blocker left, that card's thread gets a status line
  (`source: "status"`, the server's own, author `human`) naming its assigned agents and its responder
  agent: `<blocker title>, the last card this was waiting on, is done`, then
  `@rover: <title> is unblocked and ready to pick up (Sam, it is yours).` The blocker's title is said
  only when everyone who can read the card's channel can read the blocker's; otherwise it reads
  `The last card this was waiting on is done`. Once told, the card's links are marked (`told_at`), so a
  blocker reopened and closed again says nothing more; only a link added later can tell it again.
  None when nobody is there to tell.

Event: `card.work {card, projectId}`, filtered by channel.

HTTP (member):
- `GET /api/work`: `{details: [Details], sizes}` for every readable work card with any detail.
- `GET /api/work?q=<words>&limit=<1..50, default 20>`: `{work: [{card, projectId, status, title}]}`,
  work cards whose title or text holds the words, newest movement first.
- `GET /api/cards/{kind}/{id}/work`: `Details`.
- `POST /api/cards/{kind}/{id}/work` (Post on the channel): `{size?, due?, add?: [{kind, id}],
  remove?: [{kind, id}]}`. A key left out keeps its value; `null` clears it. Answers `Details`.

`Details` is `{card, projectId, status, size, due, blockedBy: [Linked], blocks: [Linked],
openBlockers, ready}`; `Linked` is `{kind, id, projectId, title, status, open}`.

MCP:
- `set_status` takes `size`, `due`, `depends_on`, `remove_depends_on` ([{kind, id}]). `status` may be
  left out to change only details; with neither it is `invalid_argument`. With details it also
  returns `work: {size, due, blocked_by, blocks, open_blockers, ready}`.
- `list_work` takes `ready: true` (only cards with no open blocker). Each item adds `size`, `due`,
  `blocked_by`, `blocks` (each `[{kind, id, project_id, title, status, done}]`) when set, and `ready`.
- `get_messages` with a card id: `thread.card.work` when the card has details.
