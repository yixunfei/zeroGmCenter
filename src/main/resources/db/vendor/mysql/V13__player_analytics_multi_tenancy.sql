-- Tenant ownership and query indexes for players and analytics facts.
ALTER TABLE players ADD COLUMN tenant_id BIGINT;
UPDATE players SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE players MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE players ADD CONSTRAINT fk_players_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_players_tenant_id ON players(tenant_id, id);

ALTER TABLE player_events ADD COLUMN tenant_id BIGINT;
UPDATE player_events SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE player_events MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE player_events ADD CONSTRAINT fk_player_events_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_player_events_tenant_time ON player_events(tenant_id, event_time);
CREATE INDEX idx_player_events_tenant_filter ON player_events(tenant_id, channel, region, event_time);

ALTER TABLE payment_transactions ADD COLUMN tenant_id BIGINT;
UPDATE payment_transactions SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE payment_transactions MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE payment_transactions ADD CONSTRAINT fk_payment_transactions_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_payment_transactions_tenant_time ON payment_transactions(tenant_id, transaction_time);
CREATE INDEX idx_payment_transactions_tenant_filter ON payment_transactions(tenant_id, channel, region, transaction_time);

ALTER TABLE funnel_events ADD COLUMN tenant_id BIGINT;
UPDATE funnel_events SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE funnel_events MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE funnel_events ADD CONSTRAINT fk_funnel_events_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_funnel_events_tenant_time ON funnel_events(tenant_id, event_time);
CREATE INDEX idx_funnel_events_tenant_filter ON funnel_events(tenant_id, funnel_name, event_time);
