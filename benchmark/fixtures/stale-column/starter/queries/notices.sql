-- name: ListUnsentNotices :many
-- params: recipient?
SELECT id, recipient, body
FROM notices
WHERE sent_at IS NULL AND ($1::text IS NULL OR recipient = $1::text)
ORDER BY id;
