-- Analytics query indexes. V12 is already the multi-tenancy migration in this repository;
-- this follow-up keeps Flyway version history immutable.
CREATE INDEX idx_player_events_tenant_time_event ON player_events(tenant_id, event_time, event_name, player_id);
CREATE INDEX idx_player_events_tenant_dimensions ON player_events(tenant_id, channel, region, event_time, player_id);
CREATE INDEX idx_payment_transactions_tenant_time_status ON payment_transactions(tenant_id, transaction_time, status, player_id);
CREATE INDEX idx_payment_transactions_tenant_dimensions ON payment_transactions(tenant_id, channel, region, transaction_time, status);
CREATE INDEX idx_funnel_events_tenant_time_funnel ON funnel_events(tenant_id, funnel_name, event_time, step_order, player_id);
