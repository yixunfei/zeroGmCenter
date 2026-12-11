CREATE TABLE page_publications (
  page_id BIGINT NOT NULL PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  route VARCHAR(500) NOT NULL,
  revision BIGINT NOT NULL,
  CONSTRAINT uq_page_publication_route UNIQUE (tenant_id, route),
  CONSTRAINT fk_page_publication_page FOREIGN KEY (page_id) REFERENCES page_definitions(id) ON DELETE CASCADE,
  CONSTRAINT fk_page_publication_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id)
);

ALTER TABLE config_revisions ADD COLUMN page_release_command_id BIGINT;
ALTER TABLE config_revisions ADD CONSTRAINT uq_page_release_command UNIQUE (page_release_command_id);
ALTER TABLE page_definitions ADD COLUMN draft_revision BIGINT;
