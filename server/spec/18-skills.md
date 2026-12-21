# 18. Shared skills

Migration 094. One library of skills per team, that people and agents write and every agent can
load. A skill is a folder of text files with a `SKILL.md` at the top, as Claude Code and Codex
read them. The apps show and edit them; plugins copy the enabled ones onto each machine.

## 1. Who may do what

- There is no channel scope: anyone on the team reads every skill.
- Any member or agent (teammates too) may make and edit a skill.
- Only a person may switch one off or on, restore a version or delete it, and only the team's
  owner, an admin or whoever made it (`canManage`). Anyone else gets `forbidden`.
- Another team never sees them.

## 2. Limits and rules

Every save, from MCP, the agent API or the owner API, is checked in one place
(`domain/SkillRules.kt`). A refusal is `invalid_argument` naming the field or file.

- **Name**: lowercase letters and digits in words joined by single hyphens, at most 64. Fixed once
  made. Not `synced`, and not starting `anthropic` or `claude`. Unique among the team's skills
  (`409 conflict`); a deleted skill's name is free again, and a skill remade under it starts one
  version above the old one, so a save based on the old skill gets `409`.
- **Description**: 1 to 1024 characters, one line, no control characters, no `<` or `>`, no `---`.
- **Files**: at most 50, at most 512 KB of UTF-8 text in all, no NUL. `SKILL.md` is required at the
  top. A path is relative, at most 200 characters, parts of `A-Z a-z 0-9 . _ -` joined by `/`, no
  part starting with a dot. No two paths the same when case is ignored, and no path both a file and
  a folder. Each file may be `executable`.
- **No clutter**: no file or folder named `desktop.ini`, `Thumbs.db` or `__pycache__`, in any case.
- **No settings**: nothing under a top-level `agents/` folder, in any case (Codex reads
  `agents/openai.yaml` as the skill's settings).
- **One `SKILL.md`**: no other path may end in a file of that name, in any case (Codex would list it
  as a skill of its own, with frontmatter nobody checked).
- **No run-on-load**: no file may hold ``!`command` `` or a fence opened with `!` (```` ```! ````).
- At most **200** skills on a team. The newest **50 versions** of each are kept.
- A save's `note` is at most 500 characters.

## 3. Frontmatter

`SKILL.md` starts with a `---` line, the fields, and a `---` line. It is read strictly: what can't
be read is refused, never guessed at.

- Only spaces, tabs and a carriage return may follow the `---` on the two marker lines.
- `---` may not appear anywhere between them, comments and block text included: Claude Code ends
  the frontmatter at the first one it meets, even mid-line.
- Allowed fields: `name`, `description`, `license`, `compatibility`, `metadata`. `name` (the
  skill's) and `description` are required.
- The only blanks are the space and the tab (a carriage return may end a line). Any other blank, such
  as a no-break space or a wide space, is refused at either end of a value or alone on a line. In the
  middle of a value it stays.
- `name` is written on one line, and neither it nor `description` may have a comment after it.
- Each is one string: plain, `'single'` or `"double"` quoted (escapes `\\ \" \/ \n \t`), or a `|`
  or `>` block. `metadata` is a flat map of one-line strings.
- A plain value YAML would read as something else (`true`, `12`, a date, `null`), or one with
  `": "` or `" #"`, must be quoted. A value may not run onto a second line except as a block.
- A new skill made from name, description and instructions gets its frontmatter written for it.
  Changing `description` on its own rewrites that field and keeps the others.

## 4. Versions, digest, conflicts

- A new skill is version 1 (a name used before carries on, see §2); each save that changes any file adds 1. Saving the same files again
  changes nothing. Switching off or on makes no version.
- Every save names the version it was based on. If the skill is past it: `409 conflict`, nothing
  saved. Restoring an old version is a new save with `restoredFrom` set.
- **Digest**: lowercase hex SHA-256 over the files sorted by path (byte order), each
  `path \0 (x|-) \0 content \0` in UTF-8 (`x` when executable). Plugins compute the same.

Test vector: these two files

| path | executable | content |
| --- | --- | --- |
| `SKILL.md` | no | `---\nname: deploy-notes\ndescription: "Write deploy notes. Use after a release."\n---\n# Deploy notes\nList what changed.\n` |
| `scripts/run.sh` | yes | `#!/bin/sh\necho café\n` |

(`\n` is a newline) have the digest `0506385457f6bed3f70176b8d42d1e7b51f0e2728e387a4d88fbb4d6d633c472`.

## 5. Owner API

| Route | What it does |
| --- | --- |
| `GET /api/skills[?q=words]` | `{ skills: [summary] }` by name, switched-off ones included; with `q`, those whose name or description has every word |
| `POST /api/skills` | `{ name, description, instructions, files?, note? }` → `201 { skill }`; `files` leaves out `SKILL.md` |
| `GET /api/skills/{name}` | `{ skill }`: the summary plus `instructions` (`SKILL.md` after the frontmatter) and `files` (all of them) |
| `PUT /api/skills/{name}` | `{ baseVersion, description?, instructions?, files?, deleteFiles?, note? }`, `files` added or replaced → `{ skill }`; stale is `409` with `baseVersion` and `skill` |
| `DELETE /api/skills/{name}` | `{ skill: { id, name, deleted: true } }`; its text and versions go (manage) |
| `GET /api/skills/{name}/versions` | `{ versions: [{ version, description, note, savedBy, savedAt, restoredFrom, fileCount }], kept: 50 }`, newest first |
| `GET /api/skills/{name}/versions/{version}` | `{ version }`, those fields plus `instructions` and `files` |
| `POST /api/skills/{name}/restore` | `{ version, baseVersion }` → `{ skill }`, or `409` (manage) |
| `POST /api/skills/{name}/enabled` | `{ enabled }` → `{ skill }` (manage) |

A summary is `{ id, name, description, version, enabled, fileCount, createdBy, updatedBy,
createdAt, updatedAt, canManage }`; people and dates are written as in docs (spec/17). A file is
`{ path, content, executable }`.

## 6. Agent API (for the plugins)

An agent's bearer token, as on `/api/agent/stream`.

These routes have their own allowance per agent, apart from MCP's: 1,200 reads and 120 saves a
minute. With many teams on one server, a team's agents together also get 2,400 reads a minute. Over
either is `429` with `Retry-After`.

`team` names the library, and a plugin uses it to tell which folders it owns: a hosted team's id;
for a home team (self-hosted) `home-` and 32 hex digits, random, made once and kept in
`server_settings`. It is the same across restarts and addresses, and it is not a secret.

| Route | What it does |
| --- | --- |
| `GET /api/agent/skills` | `{ team, skills: [{ name, description, version, digest }] }`, enabled ones only, with an `ETag`; `If-None-Match` gives `304` |
| `GET /api/agent/skills/{name}` | `{ name, description, version, digest, files }`; a switched-off or deleted skill is `404` |
| `PUT /api/agent/skills/{name}` | `{ baseVersion, files, note? }`: the whole folder. `baseVersion: null` makes a new skill (`201`), else `200`; both answer `{ name, description, version, digest }`. Stale, or a name already there, is `409` with `version`, the current one |

## 7. Live event

`skill.updated` `{ name, version, change }`, `change` one of `created`, `edited`, `restored`,
`enabled`, `disabled`, `deleted`. It goes to the owner stream and to every agent stream on the
team, whatever it follows. It is not a message: no unread, needs-you or other count changes, it is
not in `get_messages` or `catch_up`, and bridges that don't know it ignore it.

## 8. MCP tools

`list_skills`, `read_skill`, `create_skill`, `edit_skill` (see `tools-list.json`). `read_skill`
gives `SKILL.md` and lists the other files; with `path`, that one file. `edit_skill` takes
`base_version` and any of `description`, `instructions`, `edits` (find and replace in `path`,
default `SKILL.md`, each `old_str` found exactly once), `files` and `delete_files`. The two read
tools work while a team is suspended. Agents have no tool to delete, switch off or restore.

## 9. Tables

`skills` (`name`, `description`, `version`, `enabled`, `digest`, `file_count`, `created_by/at`,
`updated_by/at`, `deleted_at`; names unique among live rows) and `skill_versions` (`skill_id`,
`version`, `description`, `files` as JSON, `file_count`, `note`, `digest`, `saved_by`, `saved_at`,
`restored_from`). Both databases; row security on Postgres.
