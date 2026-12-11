CREATE TABLE business_user_incarnation_registry (
    incarnation VARCHAR(36) PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    CONSTRAINT uq_identity_registry_tenant UNIQUE (incarnation, tenant_id),
    CONSTRAINT ck_identity_registry_v4 CHECK (
        CHAR_LENGTH(incarnation) = 36 AND OCTET_LENGTH(incarnation) = 36
        AND REGEXP_LIKE(incarnation, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c')
    )
);

ALTER TABLE users ADD CONSTRAINT uq_identity_user_tenant UNIQUE (id, tenant_id);

CREATE TABLE business_user_identity (
    user_id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    incarnation VARCHAR(36) NOT NULL UNIQUE,
    CONSTRAINT ck_identity_binding_v4 CHECK (
        CHAR_LENGTH(incarnation) = 36 AND OCTET_LENGTH(incarnation) = 36
        AND REGEXP_LIKE(incarnation, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c')
    ),
    CONSTRAINT fk_identity_binding_user FOREIGN KEY (user_id, tenant_id) REFERENCES users (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT fk_identity_binding_registry FOREIGN KEY (incarnation, tenant_id)
        REFERENCES business_user_incarnation_registry (incarnation, tenant_id)
);

CREATE TRIGGER gm_identity_binding_stmt BEFORE INSERT ON business_user_identity
    CALL 'com.gmweb.identity.store.h2.H2InsertStatementGuard';
CREATE TRIGGER gm_identity_binding_row BEFORE INSERT ON business_user_identity FOR EACH ROW
    CALL 'com.gmweb.identity.store.h2.H2BindingRowGuard';
CREATE TRIGGER gm_identity_registry_stmt BEFORE INSERT ON business_user_incarnation_registry
    CALL 'com.gmweb.identity.store.h2.H2InsertStatementGuard';
CREATE TRIGGER gm_identity_registry_row BEFORE INSERT ON business_user_incarnation_registry FOR EACH ROW
    CALL 'com.gmweb.identity.store.h2.H2RegistryRowGuard';
CREATE TRIGGER gm_identity_users_update BEFORE UPDATE ON users FOR EACH ROW
    CALL 'com.gmweb.identity.store.h2.H2UserUpdateGuard';
