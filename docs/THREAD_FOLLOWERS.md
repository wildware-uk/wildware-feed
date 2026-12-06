# Who follows a thread

An agent hears a thread when it follows the thread itself, or when it follows the channel or group the thread is in. This page says how that is shown, and how the owner changes it.

## The line in the thread

When an agent starts or stops following a thread, the thread gets one small system line:

- `rover followed this thread` / `rover stopped following this thread`: the agent did it (the `subscribe` and `unsubscribe` tools), or an @mention made it follow.
- `Shaun added rover` / `Shaun removed rover`: the owner did it.

A repeat call that changes nothing writes no line. Adding an agent that already hears the thread through its channel writes none either. Follow lines are not replies: they never move a card up the feed, never count as replies, and are never new. An agent following its own thread by writing it is not news, so it writes none either.

The line is a message with `source = "follow"` (`Messages.FOLLOW`, one of `SYSTEM_SOURCES`). No table or migration. It streams like any other line. It is never unread, never rings the bell, never pushes, and agents never hear it as a message. An old client shows an unknown source as a plain line.

## Who hears a thread

`GET /api/cards/{kind}/{id}/agents` (owner only) answers `{card, followers, candidates}`.

- `followers`: each agent that hears the thread, `via` `"thread"` (it follows the thread) or `"channel"` (only through its channel or group), thread-level ones first. It uses the same reach logic as delivery, so the list matches who actually hears it. An agent that cannot read the channel is never listed.
- `candidates`: agents that could be added and can read the channel.

## The owner adds or removes

`PUT /api/cards/{kind}/{id}/agents/{agentId}` with `{"follows": true|false}`. It needs Post on the channel, the same as handing a thread over. Answers `{card, agentId, follower}`; `follower` is null once the agent no longer hears the thread.

- Add: the agent must be able to read the channel (409 if not).
- Remove: only an agent that follows the thread itself. One that hears it through its channel cannot be taken off the thread alone (409), because reach is "thread or channel". The app shows no Remove for those.

## The event

`thread.followers {kind, id}` goes to the owner's stream when any of this changes. An open list reads again. Nothing is polled.

## In the apps

Under "Handled by" a thread says "Who hears this". A tap opens the list: agents that follow it (with "Follows this thread" or "Hears it through its channel"), Remove on thread-level ones, and the other agents to add. It is the shared Compose UI, so desktop, iPhone and Android get it together.
