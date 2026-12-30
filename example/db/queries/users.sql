-- name: FindActiveUsers :many
-- params: since
SELECT u.id, u.email, u.display_name, o.total_cents
FROM users u
LEFT JOIN orders o ON o.user_id = u.id
WHERE u.active AND u.created_at > $1::timestamptz
ORDER BY u.created_at DESC;

-- name: FindUserByEmail :one
-- params: email
SELECT id, email, display_name, created_at
FROM users
WHERE email = $1::text;

-- name: FindUserById :one
-- params: userId
-- key-param: userId = users.id
SELECT id, email, display_name, created_at
FROM users
WHERE id = $1::bigint;

-- name: SearchUsers :many
-- Every user whose email contains the fragment, or every user when it is NULL.
-- A nullable parameter is the honest form of an optional filter: no sentinel.
-- params: emailFragment?
SELECT id, email
FROM users
WHERE $1::text IS NULL OR email LIKE '%' || $1::text || '%'
ORDER BY id;

-- name: ListUsers :many
-- params: active, resultLimit
-- predicate: byContact(value) = u.email = $1 OR u.display_name = $1
-- predicate: byId(id) = u.id = $1
-- key-param: byId.id = users.id
SELECT u.id, u.email
FROM users u
WHERE (u.active = $1) AND /* pgd:filter */ TRUE
ORDER BY u.id
LIMIT $2;

-- name: InsertUser :one
-- params: email, displayName
INSERT INTO users (email, display_name)
VALUES ($1::text, $2::text)
RETURNING id, created_at;

-- name: DeactivateStaleUsers :execrows
-- params: cutoff
UPDATE users
SET active = false
WHERE created_at < $1::timestamptz;
