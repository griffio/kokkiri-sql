CREATE TABLE accounts (
    id bigint PRIMARY KEY,
    segment text NOT NULL
);

CREATE TABLE coupons (
    id bigint PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES accounts (id),
    code text NOT NULL,
    redeemed_at timestamptz
);
