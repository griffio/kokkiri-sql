-- name: SetPreferences :exec
-- params: userId, mood, tags, settings
INSERT INTO preferences (user_id, mood, tags, settings)
VALUES ($1::bigint, $2::mood, $3::text[], $4::jsonb)
ON CONFLICT (user_id) DO UPDATE
SET mood = EXCLUDED.mood,
    tags = EXCLUDED.tags,
    settings = EXCLUDED.settings;

-- name: FindPreferences :one
-- params: userId
SELECT user_id, mood, tags, contact, session_length, settings
FROM preferences
WHERE user_id = $1::bigint;

-- name: UsersInMood :many
-- params: mood
SELECT user_id
FROM preferences
WHERE mood = $1::mood
ORDER BY user_id;
