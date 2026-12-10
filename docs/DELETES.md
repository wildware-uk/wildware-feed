# Deletes

Deleting a message, an update or a doc deletes it for real. Nobody can read it back afterwards,
by id or any other way: not the owner, not another person, not an agent.

## What goes

When a **message** is deleted (unsent), by a person or an agent, through the app, the REST API or
the `delete_message` tool:

- its text, and any quick-reply buttons or answer it carried;
- its reactions, acknowledgements and delivery marks;
- its blocks, fields, tags, refs to other cards, embeds and app views;
- the secrets attached to it (the link only: the secret itself stays in the vault);
- who was assigned to it, its @mentions, and its alerts in the notifications list;
- its size and due date, and its links to other work both ways: what it waited on, and what
  waited on it (docs/WORK_DETAILS.md);
- its files: they stop being served at once, and the media sweeper deletes the stored copies within
  about 75 minutes (a copy another card still uses stays for that card).

A feed post takes its replies with it. An **update** takes its comments with it, and loses the same
things a message does. A question asked on an update is its own card and stays.

A **doc** loses its title, its text and every older version. Its title is free for a new doc.

## What stays

A tombstone row: the id, team, channel, thread keys (`update_id`, `reply_to`, `request_id`,
`task_id`), `seq`, author and `deleted_at`. It is there so the apps drop the card from the screen,
so `seq` cursors keep working, and so a second delete by the same person is a quiet success.
Every read treats a tombstone as missing: `not_found` by id, absent from lists, threads, searches
and pushes.

## Older data

Migration 082 scrubs everything deleted before deletes really deleted, the same way. It also
deletes the comments of updates that were already deleted.

`feed-server migrate` copies an older SQLite file (such as the TS server's) into a Postgres that
ran 082 while it was empty, so it runs 082 again on the copy (`CATCH_UP` in `SqliteToPostgres.kt`).
Its check reads the file the way 082 leaves it.

Code: `server/src/main/kotlin/dev/wildware/feed/server/domain/Wipe.kt`.
