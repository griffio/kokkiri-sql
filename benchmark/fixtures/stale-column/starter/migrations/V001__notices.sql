CREATE TABLE notices (
    id bigint PRIMARY KEY,
    recipient text,
    body text,
    sent_at timestamptz
);
