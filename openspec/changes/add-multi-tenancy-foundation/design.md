## Context

The product documentation (`CLAUDE.md`) presents multi-tenancy as an implemented, automatic system. Direct inspection of this branch shows it is not:

- `MybatisPlusConfig` registers exactly two inner interceptors: `DataPermissionInterceptor(GlobalDataPermissionHandler)` and `PaginationInnerInterceptor` (PostgreSQL dialect). There is **no** `TenantLineInnerInterceptor`.
- There is **no** `TenantContextHolder`, **no** `crm_tenant` table, and `tenant_id` appears **zero** times in `crm_init_postgres.sql` or any `V*.sql` migration (head: `V43__im_phase3.sql`).
- `MyMetaObjectHandler.insertFill` stamps only `createTime`, `updateTime`, and `createUserId` (from `UserUtil.getUserIdOrNull()`); it does not stamp a tenant.
- The real isolation today is **row-level data permission**: `GlobalDataPermissionHandler` scopes `Customer`/`Contact`/`Task`/`FollowUp`/`Knowledge` by the actor's data-permission range (self / self+subordinates / dept / dept+sub / all). This is *intra-organization* visibility control, **not** tenant separation.
- Auth is a UUID session token in Redis (`TokenService`) carried in the `Manager-Token` header; `LoginUser` does not carry a tenant.
- Onboarding: `ExternalAuthServiceImpl` contains the only auto-provisioning logic; there is no `RegistrationService` and no tenant creation.
- The `tenant=common`/`tenant=` strings in `ExternalAuthServiceImpl`/`MailServiceImpl` are **Microsoft OAuth provider configuration**, not CRM tenant isolation. They are orthogonal to this change and remain unchanged.

So the "tenant" facts in `CLAUDE.md` describe the upstream commercial WK/kakarote lineage, not this open-source cut. The `add-plugin-marketplace-platform` change already anticipates this: its operational tables carry a **reserved nullable `tenant_id`** and go through an `InstanceScopeResolver` seam, so this change can switch them on without re-migrating.

This change is the **largest-blast-radius** item in the marketplace roadmap because tenant isolation must touch every tenant-owned table and the query path itself. It is therefore its own reviewed, separately-migrated change.

## Goals / Non-Goals

**Goals:**

- Introduce automatic, row-level **tenant isolation** via a MyBatis-Plus `TenantLineInnerInterceptor`, correctly ordered before data-permission and pagination.
- Add a `crm_tenant` registry and migrate all existing single-tenant data into one **default tenant** with zero data loss.
- Bind tenant to the session (`LoginUser.tenantId` → `TenantContextHolder`) and stamp it on every insert.
- Classify all tables as tenant-scoped or tenant-exempt and maintain an authoritative exempt list.
- Make non-request code paths (async, scheduled, plugin gateway, `sync_data`) tenant-safe.
- Activate the dual-track seams the plugin change reserved.

**Non-Goals:**

- Tenant-level billing/quota/credit accounting (no billing system exists; that is a separate change).
- Cross-tenant superadmin tooling beyond what the exempt list + `@InterceptorIgnore` provide.
- Schema-per-tenant or database-per-tenant isolation (this change is **shared-schema, discriminator-column** isolation).
- Re-architecting `GlobalDataPermissionHandler`; tenant isolation layers *above* it, unchanged.
- Per-tenant dynamic AI/config separation beyond adding `tenant_id` where applicable (the `crm_system_config` global vs per-tenant split, if desired, is a follow-up).

## Decisions

1. **Shared-schema isolation with a `tenant_id` discriminator column.**

   Every tenant-scoped table gets a `tenant_id BIGINT`; the `TenantLineInnerInterceptor` rewrites every `SELECT/UPDATE/DELETE` (and `INSERT` column) to include the current tenant. This is the lowest-friction model for an existing single-schema app and matches what the plugin change already reserved.

   Alternative considered: schema-per-tenant or DB-per-tenant. Rejected for the first iteration: it multiplies operational complexity (migrations × N schemas, connection routing) and is a poor fit for a codebase that currently assumes one schema; it can be revisited for large/regulated tenants later.

2. **Interceptor order: tenant line first, then data permission, then pagination.**

   MyBatis-Plus applies inner interceptors in registration order, and the tenant-line interceptor must run **before** pagination (so the count/page queries are already tenant-scoped) and before data permission (tenant separates organizations; data permission scopes visibility *within* the tenant). `MybatisPlusConfig` will add `TenantLineInnerInterceptor` first, keeping the existing `DataPermissionInterceptor` and `PaginationInnerInterceptor` after it.

   Alternative considered: add the tenant interceptor last (least diff). Rejected: wrong ordering yields incorrect pagination counts and lets data-permission SQL run before tenant scoping.

3. **One default tenant; backfill all existing rows.**

   The migration seeds `crm_tenant` with a single default tenant (e.g. `tenant_id = 1`), backfills `tenant_id` on every tenant-scoped table to that id, and binds existing users to it. The instance stays behaviorally identical for the current single customer; multi-tenancy is dormant until a second tenant is created.

   Alternative considered: leave `tenant_id` nullable with NULL meaning "default". Rejected: a `TenantLineInnerInterceptor` with NULLs requires special-casing and is error-prone; an explicit default tenant id is clean and testable.

4. **Tenant is bound to the session and stamped on insert.**

   `LoginUser` carries `tenantId`, resolved at login (`TokenService`) and on external login (`ExternalAuthServiceImpl`). The auth filter sets `TenantContextHolder` per request and clears it together with `DataPermissionHolder` in `finally`. `MyMetaObjectHandler.insertFill` reads `TenantContextHolder` to stamp `tenantId`, so application code never sets it manually on the happy path.

   Alternative considered: derive tenant from a request header or subdomain. Rejected as the primary mechanism: it is spoofable and decouples tenant from the authenticated identity; subdomain routing can be added later as a convenience that still resolves to the session's tenant.

5. **Explicit tenant-exempt list for global tables.**

   Platform/global tables — `crm_tenant`, `manager_menu`, `crm_system_config`, `crm_custom_field_pool`, `crm_external_auth_identity`, `crm_access_log`, `crm_error_log`, `crm_operation_log`, `crm_oauth_client` — get **no** `tenant_id` and are registered in the `TenantLineHandler.ignoreTable(...)` set, with cross-tenant queries annotated `@InterceptorIgnore(tenantLine = "true")`. The authoritative list lives in `AGENTS.md`. Every other table is tenant-scoped; a task audits all ~51 tables to finalize the split.

   Alternative considered: make everything tenant-scoped including menus/config. Rejected: the global RBAC menu catalog and platform logs are intentionally shared; forcing a tenant on them breaks login bootstrap and cross-tenant operations.

6. **Non-request code paths set tenant context manually.**

   Registration (before a session exists), async tasks, scheduled jobs, the plugin **Extension Gateway**, and `sync_data` (direct JDBC, bypasses interceptors) must set `TenantContextHolder` (or write `tenant_id` directly, for `sync_data`) and clear it in `finally`. This mirrors the existing requirement to clear `DataPermissionHolder`. For the Extension Gateway the tenant is resolved from the installing actor's `LoginUser.tenantId`; cross-tenant plugin operation (a plugin acting across tenants) is out of scope and would need a future explicit "run as tenant X" override. For `sync_data`, the tenant comes from the company→tenant mapping (see proposal Impact; the mapping strategy is a task in the migration).

   Alternative considered: assume a request context everywhere. Rejected: it silently writes cross-tenant or unstamped rows from background paths — the classic multi-tenant data-leak bug.

7. **Activate the plugin change's dual-track seams.**

   When this change lands, the `InstanceScopeResolver` introduced by `add-plugin-marketplace-platform` switches from "single instance" to a tenant-backed resolver, and the per-instance unique indexes on the reserved-`tenant_id` plugin tables (e.g. `crm_ai_application.code`, `crm_plugin_install.plugin_id`) are recreated as `(tenant_id, ...)` composites. No plugin table is restructured — only indexes and the resolver change.

   Alternative considered: re-migrate the plugin tables. Rejected: unnecessary precisely because the plugin change reserved the column for this moment.

## Risks / Trade-offs

- **Largest blast radius in the roadmap.** Every tenant-scoped table, the interceptor chain, the auth path, and the audit handler change at once. A single missed table = a silent cross-tenant leak. Mitigation: the table-classification audit (task 1.1) is a gate, and isolation tests cover representative mappers.
- **ThreadLocal leakage.** `TenantContextHolder` not cleared on a pooled thread leaks one tenant's context into the next request. Mitigation: clear in `finally` alongside `DataPermissionHolder`, and test set/clear explicitly.
- **Background-path leaks.** Async/scheduled/registration/gateway/`sync_data` code that forgets to set the tenant writes unstamped or cross-tenant rows. This is the classic multi-tenant bug; task 4.4 audits every such path.
- **Interceptor ordering fragility.** If a future interceptor is registered before the tenant line, scoping breaks. Mitigation: document the required order in `MybatisPlusConfig` and assert it in a test.
- **NULL-distinctness gotcha during transition.** Activating the plugin composite unique indexes `(tenant_id, code)` only enforces uniqueness once `tenant_id` is non-NULL; the backfill (default tenant) must complete before the composite indexes are created.
- **Performance.** A `tenant_id` predicate + index on every query is cheap, but the extra column/index across ~45 tables has a non-zero storage/write cost. Acceptable for shared-schema isolation.
- **Shared-schema ceiling.** One noisy/huge tenant affects others; per-schema or per-DB sharding is the future-state escape hatch (Decision 1 / Open Questions), not built here.

## Migration Plan

1. **Prerequisite:** complete the table-classification audit (task 1.1) and freeze the tenant-exempt list; ship the plugin change's `V44` first (so its reserved `tenant_id` columns exist).
2. **Code, behind data:** add `TenantContextHolder`, `crm_tenant` entity/service, and the `TenantLineHandler` (with the exempt set) — inert until the interceptor is wired.
3. **Wire interceptor + stamp:** register `TenantLineInnerInterceptor` first in `MybatisPlusConfig`; extend `MyMetaObjectHandler` to stamp `tenantId`.
4. **Bind session:** add `tenantId` to `LoginUser`, set/clear `TenantContextHolder` in the auth filter, onboarding creates a tenant.
5. **Schema migration:** in one Flyway file — create `crm_tenant`, seed default tenant `1`, add `tenant_id` + **non-unique** index to each tenant-scoped table, backfill to `1`; defer `NOT NULL`/`DEFAULT 1` to a follow-up after backfill is verified; activate the plugin composite indexes.
6. **Satellite:** update `sync_data` to write `tenant_id`; verify `mcp_server` inherits context via the backend API.
7. **Rollback:** because the default tenant owns all existing rows, the change is behaviorally inert for the current single customer; rollback = remove the interceptor and (optionally) drop `tenant_id` columns, with no data loss.

## Open Questions

- Is request-scoped `TenantContextHolder` (ThreadLocal + manual clear) sufficient, or should tenant be enforced at a transaction/container boundary?
- `sync_data` company→tenant mapping: 1:1 company-per-tenant or many-to-one? Where is the mapping stored — `sync_company_binding`, `crm_tenant`, or a parameter? (Drives task 6.1.)
- Should superadmin/platform operations get a sanctioned "run as tenant X" override, and how is it audited?
- Multi-tenant user assignment: for non-registration flows, is there an admin "add existing user to tenant" path, and can one identity belong to multiple tenants?
- When should `CLAUDE.md`/`AGENTS.md` be updated to reflect that multi-tenancy is now real (it currently over-claims) — with this change or after it stabilizes?
- Expected max tenants per instance before per-schema sharding is warranted?

## Appendix: migration sketch

```sql
-- 1. tenant registry + default tenant
CREATE TABLE IF NOT EXISTS crm_tenant (
    tenant_id   BIGINT NOT NULL,
    name        VARCHAR(150) NOT NULL,
    status      SMALLINT NOT NULL DEFAULT 1,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id)
);
INSERT INTO crm_tenant (tenant_id, name) VALUES (1, 'Default') ON CONFLICT DO NOTHING;

-- 2. per tenant-scoped table (repeat for each)
ALTER TABLE crm_customer ADD COLUMN IF NOT EXISTS tenant_id BIGINT;
UPDATE crm_customer SET tenant_id = 1 WHERE tenant_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_customer_tenant ON crm_customer (tenant_id);
-- (after backfill, a follow-up can add NOT NULL / DEFAULT 1 if desired)

-- 3. activate plugin dual-track composites
DROP INDEX IF EXISTS uq_ai_application_code;
CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_application_tenant_code ON crm_ai_application (tenant_id, code);
```

The full migration enumerates every tenant-scoped table from the finalized classification task.
