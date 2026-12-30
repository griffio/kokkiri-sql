-- name: BulkLoadEvents :copy
COPY events (user_id, name, note, feeling) FROM STDIN;

-- name: RecordEvent :exactlyone
-- params: userId, name, feeling
-- key-param: userId = users.id
INSERT INTO events (user_id, name, feeling)
VALUES ($1::bigint, $2::text, $3::mood)
RETURNING id, happened;

-- name: AnnotateEvent :execrows
-- params: id, note
-- key-param: id = events.id
-- batch
UPDATE events SET note = $2::text WHERE id = $1::bigint;

-- name: CountEvents :exactlyone
-- notnull: count
SELECT count(*) FROM events;

-- name: EventNames :many
-- params: userId
-- key-param: userId = users.id
SELECT name FROM events WHERE user_id = $1::bigint ORDER BY id;
