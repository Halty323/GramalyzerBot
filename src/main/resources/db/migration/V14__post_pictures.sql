-- A channel post's picture as Telegram gave it to the bot (a photo's ~320px size, or a video's thumbnail), so the
-- website and the app can show it next to the post.
ALTER TABLE posts ADD COLUMN picture_file_id VARCHAR(255);
