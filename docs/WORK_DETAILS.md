# Details on work

A card that is work (it has a work state) can carry four more things, like a ticket in an issue
tracker: a priority, a size, a due date, and the other work it waits on. Migration 089; priority is 093.

## What a card carries

- **Priority:** `urgent`, `high`, `medium`, `low`, or none. Stored as 1 to 4 (NULL is none) in
  `card_work.priority`; the API and MCP use the words. Same rules as size and due.
- **Size:** story points, 1, 2, 3, 5, 8 or 13, or none.
- **Due:** a day, `YYYY-MM-DD`, with no time. The app shows it red once the day is past and the card
  is not done or cancelled.
- **Waits on** (its blockers): other work cards in the same team, in any channel the person or
  agent setting it can read. At most 50. A card can't wait on itself, and a link that would make a
  loop (A waits on B, B waits on A, directly or through other cards) is refused, naming the card.

A blocker is **open** while it is todo, in progress or blocked. A card is **ready** when none of its
blockers is open. "Blocked by N" counts the open ones; "Blocks N" on the other card counts what
waits on it.

Only a card that is work takes details. Setting a card's state to none keeps its details, hidden,
so making it work again brings them back.

## Who can change it

Anyone with Post on the card's channel, as with assigning: the owner app and agents both. A
blocker in a channel you can't read is `not_found`, as if it were not there. Lists show only the
linked cards you can read; the open count still counts them all.

A change is checked whole before anything is written, so a refused one (a bad size or priority, a loop on the
second of two links) changes nothing. `set_status` with both a status and details checks both
first, and refuses `status: null` with details.

## When the last blocker is done

When the last open card a card waited on stops holding it (it is done or cancelled, its work state
is cleared, it is deleted, or it is taken off the card), that card's thread gets a status line:
`<blocker>, the last card this was waiting on, is done`, then
`@rover: <title> is unblocked and ready to pick up`. It names the card's assigned agents and the
agent handling its thread. Assigned people are named in the line. The line is the server's own, not
the mover's, and like every status line it rings no bell and sends no push.

It names the blocker only when everyone who can read the waiting card's channel can read the
blocker too; otherwise it says `The last card this was waiting on is done`, so a private channel's
title never shows in a wider one.

A card is told once. Its links are marked told, so a blocker reopened and closed again says
nothing more; a link added later can tell it again. No line for a card that is already done or
cancelled, or when nobody is assigned and no agent handles it.

## Where it lives

- Tables `card_work` (priority, size, due) and `card_dependencies` (card, blocker, and `told_at` once the card
  was told it is ready), both per team with row security. Deleting a card deletes both, either way round (docs/DELETES.md).
- Event `card.work {card, projectId}`: the card's details changed, a card linked to it moved between
  open and closed, or a card linked to it was deleted. The app fetches again, as itself.
- HTTP (owner): `GET /api/work` (every card with details; also the sizes and priorities allowed), `GET /api/work?q=` (work cards by
  words, for the picker), `GET` and `POST /api/cards/{kind}/{id}/work`.
- MCP: `set_status` takes `priority` (the four words, or null to clear), `size`, `due`, `depends_on`,
  `remove_depends_on` (status may be left out); `list_work` gives priority, size, due, blocked_by,
  blocks and ready, and takes `ready: true`, `priority` (a list of words, or `"none"`; an empty list gives an empty page, as `status: []` does), `sort` and
  `cursor`.

## Sorting and paging `list_work`

- `sort: "recent"` (the default) is newest movement first. `sort: "priority"` is urgent first and
  no priority last, then due date earliest first (none last), then oldest card first, then id.
- `limit` is 1 to 200 (default 50). When more cards follow, the result carries `next_cursor`; pass it
  back as `cursor` with the same filters and sort for the next page. At the end it is left out.
- The cursor is a keyset over the sort key, not an offset, so cards that stay put never shift
  between pages. A card that itself moves between calls (its priority, due date or state changes)
  can show again or be missed. It is opaque. A cursor that isn't one this list gave, or is from the
  other sort, is refused with a clear error.
- Status, channel, `assigned_to`, `ready` and the `priority` filter all work with both sorts and with
  paging; `ready: true` pages return full pages.
- Agents list their open work by priority with
  `list_work {status: ["todo","in_progress","blocked"], sort: "priority"}` and follow `next_cursor`.

## In the app

- `engine/WorkWatch.kt` reads every card's details when the session starts and after a resync,
  then one card again on each `card.work`. No polling. Answers can arrive out of order, so each
  read or change of a card takes a ticket and only the newest answer is drawn; a card's reads
  share one job, each cancelling the last, and a full reload keeps cards read after it began.
- The mapper puts them on the feed item (`FeedItem.Update.work`, `FeedItem.Post.work`) only while
  the card is work. A card without details gets null and draws nothing extra, so plain cards cost
  the feed nothing.
- On the card: one chip line, priority (none shows nothing; urgent is red), size, "Blocked by N", "Blocks N" and the due date, red once late
  (`feed/WorkDetailsViews.kt`, `WorkChipLine`).
- In its thread: the work details section (`WorkDetailsSection`). Shut, it is one line saying
  what the card has, with "Change"; open, it sets the priority, the size, the due date (quick picks or typed)
  and the cards it waits on, found by title. The New task form has a priority row too. A refusal from the server shows under it. It sits
  under the card on the desktop (while the thread is open) and on a board card, and at the foot
  of the thread on a phone, so the reply box keeps its place under the card.

Spec: `server/spec/16-assigning-work.md` §6.
