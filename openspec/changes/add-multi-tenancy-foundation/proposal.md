## Why

`CLAUDE.md` describes CRMFRANKLIN as an automatic multi-tenant system (`TenantLineInnerInterceptor`, `TenantContextHolder`, `tenant_id` on every business table, a `crm_tenant` registry, a documented tenant-exempt list). **None of this exists in the actual code.** `MybatisPlusConfig` registers only a `DataPermissionInterceptor` (row-level scoping by user/dept/role via `GlobalDataPermissionHandler`) and a `PaginationInnerInterceptor`; `tenant_id` appears **zero** times in `crm_init_postgres.sql`; there is no `TenantContextHolder`, no `crm_tenant` table, and the only `tenant` strings in Java are the Microsoft OAuth `tenant=common` constants in `ExternalAuthServiceImpl`/`MailServiceImpl`. This branch is effectively **single-tenant**.

This is a prerequisite for operating a centralized, multi-customer cloud. Note the existing `GlobalDataPermissionHandler` is **not** tenant isolation — it controls *intra-organization* visibility (by user / dept / role). This change adds a layer **above** it: row-level **tenant-boundary** isolation (one database, one schema, a `tenant_id` discriminator column) so the vendor cloud can host many independent tenants on one deployment; the data-permission layer keeps scoping visibility *within* each tenant, unchanged. The plugin marketplace change (`add-plugin-marketplace-platform`) already ships forward-compatible — its operational tables carry a **reserved nullable `tenant_id`** routed through an `InstanceScopeResolver` seam — and this change makes those seams (and others) live.

This change is **invasive by nature**: it touches the persistence interceptor chain, every tenant-owned table, the audit-stamp handler, the auth/session path, and onboarding. It is sequenced as its own change so its blast radius is reviewed and migrated deliberately, separately from the plugin foundation.

## What Changes

- Add a `crm_tenant` registry table (tenant id, name, status, plan/quota metadata) and seed a single **default tenant** that all existing single-tenant data is migrated into.
- Add a `TenantContextHolder` (ThreadLocal) and populate it on every authenticated request from the resolved `LoginUser.tenantId`; clear it (alongside the existing `DataPermissionHolder`) in a `finally` block to prevent ThreadLocal leakage across pooled threads.
- Register a MyBatis-Plus `TenantLineInnerInterceptor` (with a `TenantLineHandler` returning the `tenant_id` column and the current tenant) in `MybatisPlusConfig` **before** the existing `DataPermissionInterceptor` and `PaginationInnerInterceptor`, so queries are rewritten in the correct order (tenant isolation → data permission → pagination).
- Add `tenant_id BIGINT` to every **tenant-scoped** table and backfill existing rows to the default tenant; classify each of the ~51 tables as tenant-scoped or tenant-exempt and document the exempt list.
- Extend `MyMetaObjectHandler.insertFill` to stamp `tenantId` from `TenantContextHolder` on insert.
- Mark **tenant-exempt** (global) tables and any required cross-tenant query with `@InterceptorIgnore(tenantLine = "true")`, and maintain the authoritative exempt list in `AGENTS.md`.
- Make `LoginUser` carry `tenantId`; resolve and bind it in `TokenService`/the auth filter and in the external-login path (`ExternalAuthServiceImpl`).
- Create a tenant on registration/first external login and assign the user to it; ensure code paths without a request context (async tasks, scheduled jobs, the plugin Extension Gateway, `sync_data` writes) set the tenant context manually and clear it in `finally`.
- Reconcile the dual-track seams: flip the plugin change's `InstanceScopeResolver` to a tenant-aware resolver, and recreate the per-instance unique indexes (e.g. `crm_ai_application.code`, `crm_plugin_install.plugin_id`) as `(tenant_id, ...)` composites.

## Capabilities

### New Capabilities
- `multi-tenancy-foundation`: Automatic row-level tenant isolation — a `crm_tenant` registry, a request-scoped `TenantContextHolder`, a MyBatis-Plus `TenantLineInnerInterceptor` ordered before data-permission and pagination, `tenant_id` on all tenant-scoped tables with a documented exempt list, tenant-stamped inserts, tenant-bound sessions, tenant-on-registration onboarding, and safe tenant context for non-request code paths.

### Modified Capabilities

None. (This change introduces isolation that the plugin reserved-`tenant_id` seam was designed to accept; it does not alter a previously specified capability's behavior.)

## Impact

- Affected persistence config: `backend/src/main/java/com/kakarote/ai_crm/config/MybatisPlusConfig.java` (add `TenantLineInnerInterceptor` first in the chain) and `MyMetaObjectHandler.java` (stamp `tenantId`).
- New backend classes: `TenantContextHolder`, a `TenantLineHandler` implementation, a `crm_tenant` entity/mapper/service, and tenant-aware registration onboarding.
- Affected auth: `TokenService` and the JWT/session auth filter (bind `tenantId` into `LoginUser` and `TenantContextHolder`, clear in `finally`); `ExternalAuthServiceImpl` (tenant on first external login).
- New Flyway migration: add `tenant_id` columns + backfill + `crm_tenant` + default-tenant seed + composite indexes, at the next free version after the marketplace change's migration (renumber on merge).
- Affected tables: **tenant-scoped** (add `tenant_id`) — all business data and per-tenant RBAC, e.g. `crm_customer`, `crm_contact`, `crm_relation`, `crm_product`(+`category`), `crm_task`, `crm_schedule`, `crm_follow_up`(+attachment), `crm_knowledge`(+tags), `crm_project*` (lane/member/task/schedule/chat/attachment/note), `crm_chat_session`/`crm_chat_message`/`crm_chat_attachment`, `crm_mail_*`, `crm_custom_field`, `crm_custom_field_sort`, `crm_*_tag`, `crm_customer_team`, `crm_im_*`, `crm_ai_agent`, `crm_global_search_index`, and `manager_user`/`manager_role`/`manager_user_role`/`manager_role_menu`/`manager_dept`/`manager_user_ui_preferences`; plus the plugin change's reserved-`tenant_id` tables become live. **tenant-exempt** (global, no `tenant_id`) — `crm_tenant`, `manager_menu`, `crm_system_config`, `crm_custom_field_pool`, `crm_external_auth_identity`, `crm_access_log`, `crm_error_log`, `crm_operation_log`, `crm_oauth_client`. The exact per-table classification is finalized as a task.
- Affected satellite services: `sync_data` writes directly via JDBC and bypasses interceptors — it must set `tenant_id` explicitly on inserts; `mcp_server` is unaffected (it calls the backend API, which sets context).
- Affected data-permission interaction: `GlobalDataPermissionHandler` continues to run AFTER tenant isolation; tenant scopes the organization, data-permission scopes visibility within it.
- Verification: backend `mvn test` (tenant isolation on representative mappers, exempt-table cross-tenant reads, insert stamping, context set/clear, default-tenant backfill correctness, interceptor ordering); frontend `npm run build` (no behavioral change expected for a single existing tenant).
