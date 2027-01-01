CREATE TABLE checkout_requests (
    buyer_id uuid NOT NULL REFERENCES users,
    request_key varchar(100) NOT NULL,
    request_hash varchar(64) NOT NULL,
    order_id uuid NOT NULL UNIQUE REFERENCES orders,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (buyer_id,request_key)
);

CREATE TABLE mobile_payment_attempts (
    order_id uuid PRIMARY KEY REFERENCES orders,
    id uuid NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now()
);
