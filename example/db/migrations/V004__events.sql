CREATE TABLE events (
    id       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id  bigint      NOT NULL REFERENCES users (id),
    name     text        NOT NULL,
    note     text,
    feeling  mood        NOT NULL,
    happened timestamptz NOT NULL DEFAULT now()
);
