CREATE TABLE IF NOT EXISTS orders (
    id           VARCHAR(20) PRIMARY KEY,
    customer     VARCHAR(50) NOT NULL,
    placed_on    DATE NOT NULL,
    expected_on  DATE NOT NULL,
    delivered_on DATE,
    shipping     DECIMAL(10, 2) NOT NULL,
    note         VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS items (
    id         VARCHAR(20) PRIMARY KEY,
    order_id   VARCHAR(20) NOT NULL REFERENCES orders,
    name       VARCHAR(100) NOT NULL,
    category   VARCHAR(20) NOT NULL,
    price      DECIMAL(10, 2) NOT NULL,
    final_sale BOOLEAN NOT NULL
);

CREATE TABLE IF NOT EXISTS refunds (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- One refund for each item, ever. The database enforces it, even if two requests arrive together.
    item_id          VARCHAR(20) NOT NULL UNIQUE REFERENCES items,
    reason           VARCHAR(20) NOT NULL,
    amount           DECIMAL(10, 2) NOT NULL,
    customer_message VARCHAR(1000) NOT NULL,
    status           VARCHAR(10) NOT NULL,
    requested_at     TIMESTAMP NOT NULL,
    decided_by       VARCHAR(50),
    decided_at       TIMESTAMP
);

-- Pretend payments. The primary key means a refund can only be paid once.
CREATE TABLE IF NOT EXISTS payments (
    refund_id BIGINT PRIMARY KEY REFERENCES refunds,
    amount    DECIMAL(10, 2) NOT NULL,
    paid_at   TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS activity (
    id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at     TIMESTAMP NOT NULL,
    who    VARCHAR(50) NOT NULL,
    action VARCHAR(30) NOT NULL,
    detail VARCHAR(500) NOT NULL
);
