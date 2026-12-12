-- Views for every own channel, private ones included. Besides the public web preview, view counts now come from
-- Telegram's full API through the views reader (views-reader/), which also gives forwards. channels.views_source says
-- where the last reading came from: telegram (exact, any channel the bot is in), preview (public page) or none.
ALTER TABLE posts ADD COLUMN forwards INTEGER;
ALTER TABLE channels ADD COLUMN views_source VARCHAR(16);
ALTER TABLE channels ADD COLUMN views_checked_at TIMESTAMP WITH TIME ZONE;
-- the last time every stored post (not only the newest) had its views read
ALTER TABLE channels ADD COLUMN views_full_at TIMESTAMP WITH TIME ZONE;
