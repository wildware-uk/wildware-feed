-- Migration 087: an agent can fix what a voice note's transcript got wrong (fix_transcript). The message
-- body becomes the fixed words; transcript_fix is JSON ({ original, by, byName, at, state }): the
-- transcript as first heard, who fixed it, when, and whose words the body now holds ("agent", or "owner"
-- once the person edited it). Null on any message nobody fixed, or whose fix the person declined.
ALTER TABLE messages ADD COLUMN transcript_fix TEXT;
