## ADDED Requirements

### Requirement: Tenant Registry
The system SHALL maintain a `crm_tenant` registry of tenants, and all existing single-tenant data SHALL be migrated into one seeded default tenant without data loss.

#### Scenario: Default tenant is seeded and data backfilled
- **WHEN** the multi-tenancy migration runs against an existing single-tenant database
- **THEN** a default tenant row SHALL exist in `crm_tenant` and every tenant-scoped table's existing rows SHALL have their `tenant_id` set to that default tenant

#### Scenario: A new tenant is created
- **WHEN** a new organization is onboarded
- **THEN** a `crm_tenant` row SHALL be created and its users SHALL be associated with that `tenant_id`

### Requirement: Automatic Row-Level Tenant Isolation
The system SHALL register a MyBatis-Plus `TenantLineInnerInterceptor` that rewrites tenant-scoped queries with a `tenant_id` predicate for the current tenant, so application code does not write per-query tenant filters.

#### Scenario: Query is scoped to the current tenant
- **WHEN** a request for tenant A queries a tenant-scoped table
- **THEN** the executed SQL SHALL include a `tenant_id = <A>` predicate and SHALL NOT return rows belonging to other tenants

#### Scenario: Cross-tenant read is impossible from a tenant session
- **WHEN** a tenant-A session attempts to load a record owned by tenant B by id
- **THEN** the interceptor-rewritten query SHALL return no row for that id

### Requirement: Interceptor Ordering
The `TenantLineInnerInterceptor` SHALL be ordered before the existing `DataPermissionInterceptor` and `PaginationInnerInterceptor` so that tenant isolation is applied before data-permission scoping and before pagination counting.

#### Scenario: Paginated, data-permission-scoped query stays tenant-correct
- **WHEN** a paginated query subject to `GlobalDataPermissionHandler` runs for a tenant
- **THEN** the tenant predicate SHALL be applied first so the page rows and the total count both reflect only the current tenant's data

### Requirement: Tenant-Stamped Inserts
On insert into a tenant-scoped table, `MyMetaObjectHandler` SHALL stamp `tenant_id` from `TenantContextHolder`, so application code never sets the tenant manually on the happy path.

#### Scenario: New row carries the current tenant
- **WHEN** an authenticated request inserts a row into a tenant-scoped table
- **THEN** the persisted row SHALL have `tenant_id` equal to the request's current tenant

### Requirement: Tenant-Exempt Global Tables
Designated global tables SHALL be tenant-exempt (no `tenant_id`), SHALL be ignored by the `TenantLineHandler`, and cross-tenant access to them SHALL use `@InterceptorIgnore(tenantLine = "true")`; the exempt list SHALL be documented authoritatively.

#### Scenario: Global table is readable across tenants
- **WHEN** any tenant reads a tenant-exempt table (e.g. `manager_menu`, `crm_system_config`, `crm_oauth_client`)
- **THEN** the read SHALL NOT be rewritten with a tenant predicate and SHALL return the shared global rows

#### Scenario: Exempt list is the single source of truth
- **WHEN** a new table is added that must be global
- **THEN** it SHALL be added to the documented tenant-exempt list and to the `TenantLineHandler` ignore set, and SHALL omit `tenant_id`

### Requirement: Tenant-Bound Session
`LoginUser` SHALL carry `tenantId`, resolved at login and on external login, and the auth filter SHALL set `TenantContextHolder` per request and clear it (with `DataPermissionHolder`) in a `finally` block.

#### Scenario: Authenticated request establishes tenant context
- **WHEN** a request authenticates with a valid session
- **THEN** `TenantContextHolder` SHALL be set to the session's `tenantId` for the duration of the request and SHALL be cleared afterward

#### Scenario: Context is cleared to prevent leakage
- **WHEN** a request completes on a pooled thread
- **THEN** `TenantContextHolder` and `DataPermissionHolder` SHALL be cleared in a `finally` block so the next request on that thread does not inherit a stale tenant

### Requirement: Tenant Context For Non-Request Code Paths
Code paths without a request context — async tasks, scheduled jobs, the plugin Extension Gateway, registration before a session exists, and `sync_data` direct-JDBC writes — SHALL establish the correct tenant (via `TenantContextHolder`, or by writing `tenant_id` directly for `sync_data`) and SHALL clear any context in a `finally` block.

#### Scenario: Background task writes tenant-correct rows
- **WHEN** an async or scheduled task writes tenant-scoped data
- **THEN** it SHALL set `TenantContextHolder` to the target tenant before the write and clear it afterward, so the rows are stamped and isolated correctly

#### Scenario: Direct-JDBC migration sets tenant explicitly
- **WHEN** `sync_data` inserts into a tenant-scoped target table (bypassing the interceptor)
- **THEN** it SHALL set `tenant_id` explicitly on each inserted row according to the company→tenant mapping

### Requirement: Activate Reserved Dual-Track Seams
Reserved `tenant_id` columns and `InstanceScopeResolver` seams introduced by `add-plugin-marketplace-platform` SHALL become tenant-aware when this change lands, without restructuring those tables.

#### Scenario: Plugin scope resolver becomes tenant-backed
- **WHEN** this change is applied
- **THEN** `InstanceScopeResolver` SHALL resolve the current tenant instead of the single instance, and the plugin tables' per-instance unique indexes SHALL be recreated as `(tenant_id, ...)` composites

#### Scenario: Plugin records become tenant-isolated
- **WHEN** a plugin operational record (e.g. `crm_plugin_install`, `crm_ai_application`) is read after activation
- **THEN** it SHALL be scoped to the current tenant via its now-live `tenant_id`
