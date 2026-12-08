CREATE TABLE tenants (
    id   uuid PRIMARY KEY,
    slug text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{2,50}$'),
    name text NOT NULL
);
CREATE TABLE users (
    id            uuid PRIMARY KEY,
    email         text NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash text NOT NULL
);
CREATE TABLE tenant_memberships (
    tenant_id uuid NOT NULL REFERENCES tenants,
    user_id   uuid NOT NULL REFERENCES users,
    role      text NOT NULL CHECK (role IN ('TENANT_ADMIN','BILLING_MANAGER','DEVELOPER','VIEWER')),
    PRIMARY KEY (tenant_id, user_id)
);
-- One row per issued access/refresh token pair. Only SHA-256 hashes are stored.
CREATE TABLE refresh_tokens (
    id                 uuid PRIMARY KEY,
    family_id          uuid NOT NULL,
    tenant_id          uuid NOT NULL,
    user_id            uuid NOT NULL,
    refresh_hash       text NOT NULL UNIQUE,
    access_hash        text NOT NULL UNIQUE,
    access_expires_at  timestamptz NOT NULL,
    refresh_expires_at timestamptz NOT NULL,
    revoked_at         timestamptz,
    FOREIGN KEY (tenant_id, user_id) REFERENCES tenant_memberships (tenant_id, user_id)
);
CREATE INDEX refresh_tokens_family ON refresh_tokens (family_id);
CREATE TABLE api_keys (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    created_by uuid NOT NULL,
    name       text NOT NULL,
    key_hash   text NOT NULL UNIQUE,
    scope      text NOT NULL CHECK (scope = 'usage:write'),
    revoked_at timestamptz,
    FOREIGN KEY (tenant_id, created_by) REFERENCES tenant_memberships (tenant_id, user_id)
);
CREATE TABLE customer_accounts (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL REFERENCES tenants,
    external_ref text NOT NULL,
    name         text NOT NULL,
    UNIQUE (tenant_id, external_ref),
    UNIQUE (tenant_id, id)   -- lets later tables use a tenant-safe composite foreign key
);
