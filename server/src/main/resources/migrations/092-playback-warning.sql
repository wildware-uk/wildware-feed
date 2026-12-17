-- Migration 092: playback warning. A video whose encoding Windows or iPhones can't play (H.264 4:4:4
-- or 10-bit, say) gets a plain note, with the ffmpeg fix, set when its derive probes it. Agents read
-- it on their media objects and re-encode. The server never transcodes. The uploading agent is also
-- told once in the card's thread, when the video is both probed and on a card (playback_noted_at).
ALTER TABLE media ADD COLUMN playback_warning TEXT;
ALTER TABLE media ADD COLUMN playback_noted_at INTEGER;
