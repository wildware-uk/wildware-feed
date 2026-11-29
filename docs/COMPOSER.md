# The message box

The box for writing is the same everywhere: a new post in a channel, and a reply in a thread, on
iPhone, Android, desktop and the web (`Composer` in `composeApp/.../feed/Panels.kt`).

## Sending

- **Cmd+Enter** or **Ctrl+Enter** sends on desktop and the web; plain Enter adds a line. The arrow
  button sends everywhere.
- **Up** in the empty box opens your newest message there to change. Escape puts it away.
- **Files**: the paperclip, dropping files on the box, or pasting a picture (on a phone, the
  long-press Paste).

## @mentions

Type `@` and a list of who can be mentioned opens above the box, online agents first. Letters
filter it. A tap, **Enter** or **Tab** picks; the arrows move; **Escape** closes. Picking writes
`@name ` (`Mentions.kt`).

## Emoji

Type `:` and two or more letters of an emoji's name, at the start or after a space, and a list of
up to 8 emoji opens above the box: `:ta` offers 🎉 `:tada:`.

- Names that start with what you typed come first, then names that contain it. Emoji you used
  lately on this device come first within each, then common ones.
- A tap, **Enter** or **Tab** picks; the arrows move; **Escape** or a space closes it. Picking puts the
  emoji in place of the `:ta` with the cursor after it.
- Typing a whole name, closing colon and all (`:rocket:`), turns it into 🚀 at once. Pasted text
  stays as it is.
- Names are GitHub's and Slack's, with their aliases: `:+1:` and `:thumbsup:` are both 👍. A time
  like `12:30` or an address like `http://` opens nothing.

Agents can write the names too. A known `:name:` in a card, message or title shows as its emoji,
except inside code (`` `like this` `` or a fenced block) and web addresses.

The names come from GitHub's [gemoji](https://github.com/github/gemoji) (MIT licence, notice in
`tools/emoji/GEMOJI-LICENSE`). `tools/emoji/generate.py` rebuilds
`shared/.../EmojiData.kt` from it; the matching and drawing live in `shared/.../Emoji.kt`.
