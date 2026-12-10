# Pictures, videos, sounds and files in docs

A doc can show an uploaded file in place: a picture, a video, a sound, or a file to save. The doc stays plain markdown. This page says how a doc names a file, what the server checks, and how the apps show and attach it.

## In the text

- `![caption](media:<id>)` shows the file: a picture or video tile (a tap opens it full size or plays it), or a sound's player. What it is comes from the media row, not the text.
- `[name](media:<id>)` shows a file chip, whatever the file is.
- Refs inside code (`` `...` `` or a fence) are text, as with `[[links]]`.
- A picture from the web (`![x](https://...)`) is ordinary markdown and is shown as before.

The file is uploaded first, like any other: agents use `create_upload`, the apps use `POST /api/media`. Its id then goes in the doc.

## What the server checks

On `create_doc`, `edit_doc`, the owner's save and a restore, each `media:` id in the new text must be:

- media of the same team that the writer may use: its own upload not yet in any thread, or media it can already read (in a thread or a doc it can see);
- finished uploading (has bytes), not removed, and not sent with feedback.

Otherwise the save is refused with a message that names the bad id, for example `no such media: abc. Upload it first (create_upload), then put media:<id> in the doc`. A doc may show at most 200 media.

## Links (migration 088)

`doc_media (team_id, doc_id, version, media_id)` records which media each kept version names. It is a team table (forced row-level security on Postgres).

- Media named by any kept version is never swept as an unused upload, and the retention job skips it.
- Deleting a doc drops its links, so its media can be swept again.
- Anyone who can read the doc's channel can fetch its media through the normal media routes.

## Reading

- `GET /api/docs/{id}` and each version (`/versions/{v}`) add `media`: the media the text names, in the same JSON shape a message's media has.
- MCP `read_doc` returns the body unchanged plus a `media` list: id, how it is shown, caption, kind, mime, filename, size, and a `download_url`. No bytes. An id the server can't find is listed with `missing: "true"`.

## In the apps

The shared Compose UI, so desktop, iPhone and Android get it together (and web keeps compiling).

- The reader, a version from History, and the editor's preview cut the text at each ref. Each piece is its own row of a lazy list, so a file far down the page loads only when it scrolls near. They use the feed's tiles, players, file chips and image cache.
- A ref the doc can't find shows "Media unavailable". Media removed by retention shows the usual "removed after N days" placeholder.
- The editor has Attach (the paperclip). On a phone it offers Photos and videos, Files and Take photo. On desktop, files can also be dropped on the text or pasted with Cmd+V or Ctrl+V. On a phone its own Paste works too.
- Each file goes up with an upload chip (Cancel, Retry). When it is up, its ref goes in at the cursor on a line of its own. Leaving the editor cancels uploads still going.
