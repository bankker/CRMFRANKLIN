## 1. Table Classification

- [ ] 1.1 Audit all ~51 tables (`crm_init_postgres.sql` + every `V*.sql`) and classify each as tenant-scoped or tenant-exempt, producing an authoritative list.
- [ ] 1.2 Record the tenant-exempt set (`crm_tenant`, `manager_menu`, `crm_system_config`, `crm_custom_field_pool`, `crm_external_auth_identity`, `crm_access_log`, `crm_error_log`, `crm_operation_log`, `crm_oauth_client`) in `AGENTS.md` and `CLAUDE.md` as the single source of truth.
- [ ] 1.3 Confirm the per-tenant RBAC tables (`manager_user`, `manager_role`, `manager_user_role`, `manager_role_menu`, `manager_dept`, `manager_user_ui_preferences`) are tenant-scoped while `manager_menu` (global menu/permission catalog) stays exempt.

## 2. Tenant Registry And Context

- [ ] 2.1 Add a `crm_tenant` registry table (`tenant_id`, `name`, `status`, timestamps) plus entity/mapper/service.
- [ ] 2.2 Add a `TenantContextHolder` (ThreadLocal<Long>) with set/get/clear, mirroring the existing `DataPermissionHolder` lifecycle.
- [ ] 2.3 Add a `TenantLineHandler` implementation: `getTenantIdColumn()` = `tenant_id`, `getTenantId()` from `TenantContextHolder`, `ignoreTable(...)` for the exempt set.

## 3. Interceptor And Stamp Wiring

- [ ] 3.1 Register `TenantLineInnerInterceptor` in `MybatisPlusConfig` **before** the existing `DataPermissionInterceptor` and `PaginationInnerInterceptor` (order: tenant line → data permission → pagination).
- [ ] 3.2 Extend `MyMetaObjectHandler.insertFill` to strict-fill `tenantId` from `TenantContextHolder`.
- [ ] 3.3 Annotate exempt-table mappers / cross-tenant queries with `@InterceptorIgnore(tenantLine = "true")`.

## 4. Session And Onboarding

- [ ] 4.1 Add `tenantId` to `LoginUser`; resolve and bind it in `TokenService` at login and persist it in the Redis session payload.
- [ ] 4.2 Set `TenantContextHolder` from the resolved `LoginUser.tenantId` in the auth filter and clear it together with `DataPermissionHolder` in a `finally` block.
- [ ] 4.3 Tenant assignment on login/onboarding: (a) on registration, create a new tenant and assign the new user to it; (b) on first external login, if the `(provider, subject)` identity is already bound in `crm_external_auth_identity` (exempt) use that identity's tenant, otherwise create a new tenant; (c) decide whether an admin "add existing user to an existing tenant" flow is needed and whether one identity may belong to multiple tenants (default: no — one user, one tenant).
- [ ] 4.4 Audit non-request code paths (async tasks, scheduled jobs, the plugin Extension Gateway, registration before session) to set `TenantContextHolder` manually and clear it in `finally`.

## 5. Schema Migration And Backfill

- [ ] 5.1 Add a Flyway migration (next free version after the marketplace change's `V44`; renumber on merge) that: creates `crm_tenant`, seeds a default tenant (`tenant_id = 1`), and for each tenant-scoped table adds `tenant_id BIGINT`, backfills existing rows to the default tenant, and indexes `tenant_id`.
- [ ] 5.2 Verify backfill correctness (no NULL `tenant_id` remains on tenant-scoped tables) and consider a follow-up to enforce `NOT NULL`/`DEFAULT 1` after verification.
- [ ] 5.3 Activate the plugin dual-track seams: flip `InstanceScopeResolver` to a tenant-backed resolver and recreate the reserved-`tenant_id` plugin unique indexes (`crm_ai_application.code`, `crm_plugin_install.plugin_id`, ...) as `(tenant_id, ...)` composites.

## 6. Satellite Services

- [ ] 6.1 Update `sync_data` (direct JDBC, bypasses interceptors) to write `tenant_id` explicitly on inserts to tenant-scoped target tables. Define the company→tenant mapping strategy first: (a) 1:1 company-per-tenant vs many-companies-per-tenant; (b) where the mapping is stored (e.g. `sync_company_binding` metadata vs a parameter passed to the migration); (c) resolve the target `tenant_id` per company and stamp it on every tenant-scoped insert.
- [ ] 6.2 Verify `mcp_server` needs no change: its backend calls carry a `Manager-Token` whose session now resolves a `tenantId`, so the backend auth filter sets `TenantContextHolder` server-side. Confirm there is no out-of-request `mcp_server` path that writes data directly; if found, document how it sets tenant context.

## 7. Tests And Verification

- [ ] 7.1 Add tests proving a tenant cannot read/write another tenant's rows on representative mappers (customer, task, knowledge, chat, mail).
- [ ] 7.2 Add tests proving exempt tables (`manager_menu`, `crm_system_config`, `crm_oauth_client`) are readable across tenants and that `@InterceptorIgnore(tenantLine = "true")` works.
- [ ] 7.3 Add tests for insert stamping (rows get the current `tenant_id`) and for `TenantContextHolder` set/clear with no ThreadLocal leakage across pooled threads.
- [ ] 7.4 Add tests for interceptor ordering: paginated, data-permission-scoped queries are also tenant-scoped (correct counts).
- [ ] 7.5 Add tests for the default-tenant backfill and for the activated plugin `(tenant_id, ...)` composite uniqueness.
- [ ] 7.6 Verify `mvn test` passes for `backend` and `sync_data`, and `npm run build` passes for `frontend`.
