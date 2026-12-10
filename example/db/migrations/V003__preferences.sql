CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy', 'over the moon');

CREATE DOMAIN email_address AS text CHECK (VALUE LIKE '%@%');

CREATE TABLE preferences (
    user_id        bigint        NOT NULL PRIMARY KEY REFERENCES users (id),
    mood           mood          NOT NULL,
    tags           text[]        NOT NULL DEFAULT '{}',
    contact        email_address,
    session_length interval,
    settings       jsonb         NOT NULL DEFAULT '{}'::jsonb
);
