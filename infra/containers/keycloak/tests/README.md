# Keycloak OIDC verification

Run the static suite from the repository root with Node 20 or later.

```powershell
node --test infra/containers/keycloak/tests/realm-contract.test.cjs
```

The suite checks the source realm boundaries, registration policy, external email guard, access-token mappers, and TIRE-238 realm policy. It also checks the four client fixtures, synthetic secret generation, and the Compose import mounts. The client and logout URLs in `oidc-clients.json` use reserved test destinations. Application owners supply the real per-environment allowlists and web credential provisioning for TIRE-234 through TIRE-237.

## Dependencies for an authorized live run

From the repository root, use the workspace’s pinned pnpm `9.15.0` and the existing lockfile. The filter selects `customer-web` and its workspace dependencies. Playwright is a development dependency locked to `1.65.0`. The suite uses the default headless Chromium shell.

```powershell
pnpm --version
pnpm --filter '@tire-store/customer-web...' --config.dedupe-peer-dependents=false install --frozen-lockfile
pnpm --filter '@tire-store/customer-web' exec playwright --version
pnpm --filter '@tire-store/customer-web' exec playwright install --only-shell chromium
```

On Linux, if Chromium reports missing system libraries, use `pnpm --filter '@tire-store/customer-web' exec playwright install-deps chromium` with authorization to install system packages.

## Prepare a disposable run

Create a dedicated private parent outside Git worktrees and all artifact directories. The generator requires it beneath the OS temporary directory and refuses to overwrite a previous import. On Linux it checks the parent owner and permissions. Use `mktemp -d "${TMPDIR:-/tmp}/carzoneauto-oidc.XXXXXXXX"` and keep mode `0700`. On Windows use a private NTFS directory with an inheritance-protected ACL for the current user. POSIX modes in Node do not establish a Windows ACL. The generator checks path containment on Windows and relies on the caller to set and verify the ACL before generating credentials.

```powershell
$fixtureParent = Join-Path $env:TEMP ('carzoneauto-oidc-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $fixtureParent -ErrorAction Stop
$sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
$acl = [System.Security.AccessControl.DirectorySecurity]::new()
$acl.SetAccessRuleProtection($true, $false)
$acl.SetOwner($sid)
$rule = [System.Security.AccessControl.FileSystemAccessRule]::new(
  $sid, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow')
$acl.AddAccessRule($rule)
Set-Acl -LiteralPath $fixtureParent -AclObject $acl -ErrorAction Stop
$actualAcl = Get-Acl -LiteralPath $fixtureParent -ErrorAction Stop
$rules = @($actualAcl.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))
if (!$actualAcl.AreAccessRulesProtected -or $rules.Count -ne 1 -or
    $rules[0].IdentityReference.Value -ne $sid.Value) { throw 'The fixture parent ACL is not private' }

$env:KEYCLOAK_TEST_REALMS = Join-Path $fixtureParent 'realms'
$runPath = node infra/containers/keycloak/tests/prepare-runtime-realms.cjs $env:KEYCLOAK_TEST_REALMS
if ($LASTEXITCODE -ne 0) { throw 'Fixture preparation failed' }
$env:KEYCLOAK_TEST_ORIGIN = 'http://127.0.0.1:18096'
```

On Linux, pass a new `realms` child of the `mktemp` directory to the same Node command, then set the same two environment variables. The printed value and `run.json` record the unique HTTP path for this run. The two realm files contain synthetic credentials. Mount those files individually and read-only into `/opt/keycloak/data/import`. Keep `run.json` on the host. Exclude the temporary directory, credentials and tokens from logs, browser traces, and artifacts. When the named disposable services have been removed, delete the private temporary parent and clear the two environment variables. Apply the same cleanup after failed runs.

## Run Keycloak in isolation

Use the custom `tire-store/keycloak:26.8.2` image built from `infra/containers/keycloak/Dockerfile`. It contains `employee-email-guard`, which the external realm imports. Publish only the Keycloak HTTP port on `127.0.0.1` and use an unused port. Use fresh storage for each run because Keycloak skips startup import for existing realms. Use separate container and network names from development and Testcontainers sessions.

For a Windows rebuild, run the Git archive pipeline through `cmd.exe` so the tar stream stays binary. Use `git -c core.autocrlf=false -c core.eol=lf archive --format=tar HEAD:infra/containers/keycloak` as the build context so `gradlew` keeps LF line endings inside the Linux build.

- **Disposable smoke check.** Start the custom image with `start-dev --db=dev-file --import-realm`. This checks startup, the provider, and basic protocol behavior with temporary file-backed storage.
- **PostgreSQL-backed integration.** Use the same custom image with `start --http-enabled=true --db=postgres --import-realm` and a dedicated empty PostgreSQL 16 database on the run’s private network. Supply only synthetic database credentials through the isolated runtime. Keep the database off host-published ports. This checks the imports and protocol behavior with the PostgreSQL runtime. Production ingress and session infrastructure require separate verification.

For either startup command, pass `--http-relative-path` with the generated `$runPath` and `--hostname` with the full public fixture URL, for example `"$env:KEYCLOAK_TEST_ORIGIN$runPath"`. Set `KEYCLOAK_TEST_ORIGIN` to the origin alone and use the current run’s fixture directory. Before submitting any credentials, the runner requires both realms’ public discovery metadata and protocol endpoints to match that run’s path exactly.

```powershell
node --test infra/containers/keycloak/tests/oidc-runtime.cjs
```

The runtime suite combines direct OIDC protocol checks with browser-assisted Keycloak login and registration. It covers signed token issuance and claims, client authentication, mobile PKCE, callback allowlists, realm-specific client availability, and customer-only self-registration. It checks a 300-second issued lifetime with one second of tolerance for Keycloak's separate issuance and expiry clock reads. TIRE-238 also checks that each realm rotates online refresh tokens and rejects a used token, and that discovery and both fixture clients in each realm deny offline access. The synthetic logout smoke test checks the end-session response and allowlisted redirect without navigating to an application.

The disposable copies read the SSO, token, and offline-access policy from the source realms. Static tests fail on missing or incorrect policy. Keycloak 26.8.2 otherwise creates and assigns an offline scope during realm import. The sources declare the `offline_access` role and scope without assigning them to users, realm defaults, or clients, and hide the scope from discovery. The copies still supply Keycloak’s `basic` scope for `sub` and `auth_time` until the approved client registrations land. Application logout acceptance requires the owner-approved registrations and logout URLs. Existing offline grants and persisted environments require a separately authorized rollout. Effective session expiry, token-family revocation, employee MFA, and application portal authorization have separate acceptance tests.

## Transition to approved registrations

The generator rejects a fixture client ID that is already present in a source realm. As registrations land, remove their fixture definitions and have the checks consume the approved representations directly. Keep synthetic users and generate replacement confidential secrets only in the disposable copy. Retain the approved redirect allowlists to verify them directly. The test captures the authorization response before following the callback. The approved deployment source then supplies registration configuration for both static and live verification.
