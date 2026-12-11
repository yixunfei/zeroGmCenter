CREATE TABLE player_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  player_id VARCHAR(100) NOT NULL,
  event_name VARCHAR(100) NOT NULL,
  event_time TIMESTAMP NOT NULL,
  channel VARCHAR(100),
  region VARCHAR(100)
);
CREATE INDEX idx_player_events_time ON player_events(event_time);
CREATE INDEX idx_player_events_filter ON player_events(channel, region, event_time);

CREATE TABLE payment_transactions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  transaction_id VARCHAR(150) NOT NULL UNIQUE,
  player_id VARCHAR(100) NOT NULL,
  amount DECIMAL(19,4) NOT NULL,
  currency VARCHAR(10) NOT NULL DEFAULT 'USD',
  status VARCHAR(30) NOT NULL,
  transaction_time TIMESTAMP NOT NULL,
  channel VARCHAR(100),
  region VARCHAR(100)
);
CREATE INDEX idx_payment_transactions_time ON payment_transactions(transaction_time);

CREATE TABLE funnel_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  player_id VARCHAR(100) NOT NULL,
  funnel_name VARCHAR(100) NOT NULL,
  step_name VARCHAR(100) NOT NULL,
  step_order INT NOT NULL,
  event_time TIMESTAMP NOT NULL,
  channel VARCHAR(100),
  region VARCHAR(100)
);
CREATE INDEX idx_funnel_events_time ON funnel_events(event_time);
CREATE INDEX idx_funnel_events_funnel ON funnel_events(funnel_name, event_time);
