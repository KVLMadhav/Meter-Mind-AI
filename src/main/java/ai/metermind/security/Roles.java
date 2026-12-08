package ai.metermind.security;

public final class Roles {
    public static final String READ = "hasAnyRole('TENANT_ADMIN','BILLING_MANAGER','DEVELOPER','VIEWER')";
    public static final String BILL = "hasAnyRole('TENANT_ADMIN','BILLING_MANAGER')";
    public static final String ADMIN = "hasRole('TENANT_ADMIN')";
    public static final String INGEST = "hasAnyRole('TENANT_ADMIN','BILLING_MANAGER') or hasAuthority('SCOPE_usage:write')";

    private Roles() {}
}
