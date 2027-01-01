CREATE TABLE IF NOT EXISTS orders (
  order_id     uuid PRIMARY KEY,
  customer_id  text NOT NULL,
  cart_id      text NOT NULL,
  idem_key     text NOT NULL,
  request_hash text NOT NULL,
  release_id   text NOT NULL,
  coupon       text,
  total_paise  bigint NOT NULL,
  created_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE (customer_id, idem_key)
);
CREATE INDEX IF NOT EXISTS orders_release ON orders (release_id);
CREATE INDEX IF NOT EXISTS orders_cart ON orders (customer_id, cart_id);
CREATE TABLE IF NOT EXISTS order_lines (
  order_id uuid NOT NULL REFERENCES orders, sku text NOT NULL, qty int NOT NULL CHECK (qty > 0),
  PRIMARY KEY (order_id, sku)
);
CREATE TABLE IF NOT EXISTS payments (order_id uuid PRIMARY KEY REFERENCES orders, amount_paise bigint NOT NULL);
