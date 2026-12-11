ALTER TABLE mail ADD COLUMN dispatch_started_at TIMESTAMP(6) NULL;
CREATE INDEX ix_mail_dispatch_started ON mail(status, dispatch_started_at);
