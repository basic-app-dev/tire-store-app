# Keycloak OIDC verification

Run the static suite from the repository root with Node 20 or later.

```powershell
node --test infra/containers/keycloak/tests/realm-contract.test.cjs
```

The static suite checks the four registration definitions, realm and token policy, environment and secret validation, refusal to publish output on invalid inputs, and the existing Compose import mounts.

## Render registrations for an approved environment

`../oidc-client-registrations.json` supplies the four client definitions. The renderer loads the TIRE-238 source realms, adds the registrations and the `basic` scope needed for `sub` and `auth_time`, and preserves the realm policy and `carzoneauto-end-user` scope. The `customer-web` and `employee-web` clients require both `S256` and client authentication. The `customer-mobile` and `employee-mobile` clients require `S256` and carry no credentials.

Use a separate, independently reviewed redirect inventory for each environment. Its four JSON keys are `customer-web`, `customer-mobile`, `employee-web`, and `employee-mobile`. Each entry has only `redirectUris` and `postLogoutRedirectUris`, with nonempty arrays of distinct, exact URLs. Application owners must verify the deployed BFF routes, native dispatch and ownership of mobile link domains or private-use schemes before any rollout.

Both lists use the same narrow grammar. Use canonical HTTPS URLs with a lowercase DNS host and an absolute path. A path is `/` or slash-separated nonempty segments of ASCII letters, digits, dots, underscores, hyphens and tildes, with an optional trailing slash. Dot segments, query strings, fragments, percent-encoding, userinfo and wildcards are rejected. Production excludes IP literals, loopback and reserved development or test names. A production mobile client may also use an owner-approved lowercase reverse-domain scheme with at least three DNS-style labels, followed by a colon and a single leading slash for the path. Private-use production redirects have no authority or port. Development additionally permits web HTTP or HTTPS on exact loopback hosts and the matching app's Expo scheme with a rooted path or the fixed `auth` authority.

Supply `CUSTOMER_WEB_OIDC_CLIENT_SECRET` and `EMPLOYEE_WEB_OIDC_CLIENT_SECRET` through the operator's secret environment. Use independent high-entropy values per client and environment, each with at least 32 URL-safe characters from `A-Z`, `a-z`, `0-9`, `.`, `_`, `~` and `-`. The corresponding BFF receives its credential server-side. Keep credentials out of redirect JSON, arguments, console history, and artifacts.

Create the private parent described below. From the repository root, render into a new child of that parent. Select `development` explicitly when provisioning a development environment.

```powershell
node infra/containers/keycloak/render-oidc-realms.cjs production $approvedRedirectFile (Join-Path $fixtureParent 'realms')
```

The renderer validates the inputs, writes both files in a private staging directory and publishes the complete directory with a same-filesystem rename. Use a new child name with letters, digits, hyphens or underscores. Renderer invocations serialize by destination within the trusted private parent. Keep other writers out of that parent. If a process is killed, check for an abandoned lock or staging directory before retrying.

Treat both generated files as credentials. Keep them out of exports, logs and artifacts. Production provisioning still requires approved redirects, separately provisioned BFF credentials and an authorized rollout. The existing Compose startup uses the baseline realm files. Startup import skips existing realms, which require separate authorization and a reconciliation and read-back plan.

## Dependencies for an authorized live run

From the repository root, use the workspace’s pinned pnpm `9.15.0` and the existing lockfile. The filter selects `customer-web` and its workspace dependencies. Playwright is a development dependency locked to `1.65.0`. The suite uses the default headless Chromium shell.

```powershell
pnpm --version
pnpm --filter '@tire-store/customer-web...' --config.dedupe-peer-dependents=false install --frozen-lockfile
pnpm --filter '@tire-store/customer-web' exec playwright --version
pnpm --filter '@tire-store/customer-web' exec playwright install --only-shell chromium
```

On Linux, if Chromium reports missing system libraries, use `pnpm --filter '@tire-store/customer-web' exec playwright install-deps chromium` with authorization to install system packages.

## Prepare a private output directory

Create a dedicated private parent outside Git worktrees and artifact directories. On Linux use `mktemp -d "${TMPDIR:-/tmp}/carzoneauto-oidc.XXXXXXXX"` on a native Linux filesystem and keep the parent and output directories at `0700`. Realm JSON and disposable `run.json` use `0600`. On Windows the renderer verifies an inheritance-protected NTFS ACL granting access only to the current user.

For Linux bind mounts, match the file owner to the actual Keycloak runtime UID on the mount and mount each file read-only. The tested image runs as UID 1000 and GID 0. Confirm those IDs and account for any user namespace mapping in your runtime. A restricted runtime-owned secret mount is another option when the renderer and Keycloak use different users. Keep generated files at `0600`. Verify ownership, modes and readability from the container without printing the file contents.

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
```

## Prepare a disposable run

`oidc-clients.json` contains only reserved disposable callback and post-logout inputs. The fixture generator calls the same renderer and adds fresh synthetic identities and credentials. Use a new private parent for every run.

```powershell
$env:KEYCLOAK_TEST_REALMS = Join-Path $fixtureParent 'realms'
$runPath = node infra/containers/keycloak/tests/prepare-runtime-realms.cjs $env:KEYCLOAK_TEST_REALMS
if ($LASTEXITCODE -ne 0) { throw 'Fixture preparation failed' }
$env:KEYCLOAK_TEST_ORIGIN = 'http://127.0.0.1:18096'
```

On Linux, pass a new `realms` child of the `mktemp` directory to the same Node command, then export `KEYCLOAK_TEST_REALMS` and `KEYCLOAK_TEST_ORIGIN` for the test runner. `run.json` records the unique HTTP path for this run and is published with the two realm files. Mount only the realm files individually and read-only. Exclude generated files, credentials and tokens from logs, browser traces and artifacts.

## Run Keycloak in isolation

The tested custom Keycloak 26.8.2 image contains `employee-email-guard` and is tagged `tire-store/keycloak:26.8.2-b2a2-5a755f8b` locally. Its image ID is `sha256:f7d401b490191fa94ca0d9481de4ae0467ede08f985f4bdd9011227db1fcad7e`. PostgreSQL 16.11 runs in `imresamu/postgis:16-3.6.1-bookworm` with image ID `sha256:74377ef202667cf7ec0d3e03699e43f037f1773323fc6a60445041eb821ffa10`. Playwright is pinned to 1.65.0 by the lockfile.

For a Windows rebuild, run the Git archive pipeline through `cmd.exe` so the tar stream stays binary. Use `git -c core.autocrlf=false -c core.eol=lf archive --format=tar HEAD:infra/containers/keycloak` as the build context so `gradlew` keeps LF line endings inside the Linux build.

Run the following in PowerShell after preparing the fixture. Use an unused host port that matches `KEYCLOAK_TEST_ORIGIN`. On native Linux the same Docker arguments apply, using `export` for the environment variables and a mode-0600 bind mount owned by the mapped runtime UID. The database uses fresh memory-backed storage and has no published port.

```powershell
$ErrorActionPreference = 'Stop'
$run = 'oidc-' + [guid]::NewGuid().ToString('N')
$label = "oidc.checkpoint=$run"
$net = "$run-net"
$db = "$run-db"
$keycloak = "$run-kc"
$kcImage = 'tire-store/keycloak:26.8.2-b2a2-5a755f8b'
$pgImage = 'imresamu/postgis:16-3.6.1-bookworm'
$external = Join-Path $env:KEYCLOAK_TEST_REALMS 'carzoneauto-external-realm.json'
$internal = Join-Path $env:KEYCLOAK_TEST_REALMS 'carzoneauto-internal-realm.json'
$hostPort = ([uri]$env:KEYCLOAK_TEST_ORIGIN).Port
$networkId = docker network create --label $label $net
if ($LASTEXITCODE -ne 0) { throw 'Network creation failed' }

$env:POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
$env:KEYCLOAK_TEST_ADMIN_PASSWORD = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
$env:KC_BOOTSTRAP_ADMIN_PASSWORD = $env:KEYCLOAK_TEST_ADMIN_PASSWORD
try {
  $dbId = docker run -d --name $db --label $label --network $net `
    --tmpfs '/var/lib/postgresql/data:rw,size=384m' `
    -e POSTGRES_DB=keycloak -e POSTGRES_USER=keycloak -e POSTGRES_PASSWORD $pgImage
  if ($LASTEXITCODE -ne 0) { throw 'Database startup failed' }
  $ready = $false
  for ($attempt = 0; $attempt -lt 60; $attempt++) {
    docker exec $dbId pg_isready -q -h 127.0.0.1 -U keycloak -d keycloak
    if ($LASTEXITCODE -eq 0) { $ready = $true; break }
    Start-Sleep -Seconds 1
  }
  if (!$ready) { throw 'Database readiness timed out' }
  $env:KC_DB_PASSWORD = $env:POSTGRES_PASSWORD
  $kcId = docker run -d --name $keycloak --label $label --network $net `
    -p "127.0.0.1:${hostPort}:8080" -e KC_DB_PASSWORD -e KC_DB_USERNAME=keycloak `
    -e "KC_DB_URL=jdbc:postgresql://${db}:5432/keycloak" `
    -e KC_BOOTSTRAP_ADMIN_USERNAME=oidc-fixture-admin -e KC_BOOTSTRAP_ADMIN_PASSWORD `
    --mount "type=bind,source=$external,target=/opt/keycloak/data/import/carzoneauto-external-realm.json,readonly" `
    --mount "type=bind,source=$internal,target=/opt/keycloak/data/import/carzoneauto-internal-realm.json,readonly" `
    $kcImage start --db=postgres --http-enabled=true --import-realm `
    "--http-relative-path=$runPath" "--hostname=$env:KEYCLOAK_TEST_ORIGIN$runPath"
  if ($LASTEXITCODE -ne 0) { throw 'Keycloak startup failed' }
} finally {
  Remove-Item Env:POSTGRES_PASSWORD, Env:KC_DB_PASSWORD, Env:KC_BOOTSTRAP_ADMIN_PASSWORD -ErrorAction SilentlyContinue
}

foreach ($realm in @('carzoneauto-external', 'carzoneauto-internal')) {
  $issuer = "$env:KEYCLOAK_TEST_ORIGIN$runPath/realms/$realm"
  $ready = $false
  for ($attempt = 0; $attempt -lt 90; $attempt++) {
    try {
      $metadata = Invoke-RestMethod "$issuer/.well-known/openid-configuration" `
        -MaximumRedirection 0 -TimeoutSec 2
      if ($metadata.issuer -eq $issuer) { $ready = $true; break }
    } catch {
      Start-Sleep -Seconds 1
    }
  }
  if (!$ready) { throw "Discovery readiness timed out for $realm" }
}
try {
  node --test infra/containers/keycloak/tests/oidc-runtime.cjs
  if ($LASTEXITCODE -ne 0) { throw 'Disposable OIDC verification failed' }
} finally {
  Remove-Item Env:KEYCLOAK_TEST_ADMIN_PASSWORD -ErrorAction SilentlyContinue
}
```

The run-specific HTTP path changes a build-time option. The original `--optimized` startup failed because the supplied path differed from the persisted one. The second startup omitted `--db=postgres` and selected the wrong JDBC driver. Use the command above to let Keycloak rebuild for the path and select PostgreSQL explicitly.

The runtime suite validates both discovery documents and their authorization, token, JWKS and logout endpoints before sending credentials. It exercises every registered disposable callback and logout destination, signed token claims, client authentication, S256 and realm isolation. It also checks customer-only self-registration and the employee email guard. Protocol redirects are captured locally.

The disposable copies read the SSO, token and offline-access policy from the source realms. The runtime suite checks 300-second access tokens with one second of tolerance for Keycloak’s separate clock reads and denial of offline access for both clients in each realm. The explicit unassigned offline role and scope prevent Keycloak 26.8.2 from creating an assignment during import.

Separate sessions exercise refresh rotation and binding to the original client and realm. The sequential test rotates twice, rejects the consumed ancestor and probes the latest descendant. The concurrent test submits the same refresh token from two independent request contexts, checks that both requests were in flight together from the client's perspective, and probes each returned descendant before asserting single use. The diagnostics report the HTTP outcomes and recognized rejection reasons. P11-DEC-12 requires observing family behavior on the pinned version. P11-DEC-22 requires the BFF to coordinate refresh per session and require reauthentication on uncertain outcomes or unavailable session storage.

The internal realm uses its own browser flow with required password and OTP on every new authorization. The
stock Keycloak action registry supplies `CONFIGURE_TOTP`, `VERIFY_EMAIL` and `UPDATE_PASSWORD`. The harness
uses a disposable master bootstrap admin for policy read-back and targeted session revocation. The session tests
temporarily shorten one internal SSO limit at a time, look up the session's start and last access, and send the
latest refresh token after the expected boundary. They distinguish an expired refresh JWT at that boundary from
an inactive server session by also probing an unused, unexpired refresh JWT issued before the disposable policy
change. Keycloak caps access JWTs at the shortened absolute deadline while the configured five-minute lifetime
stays in place. After each expiry the same browser must complete password and OTP again and obtain a
signed ID token with a newer `auth_time`. Run these tests only against the freshly imported disposable database.

RP-initiated logout tests verify the browser cookie, exact allowed and rejected redirects, and refresh denial
after logout. The administrator test reads back disappearance of the selected session and refreshes an unrelated
employee session and a customer session. It also verifies the original access JWT locally before its `exp`.
Enrollment tests exercise Keycloak's native form, cross-browser abandonment and credential read-back. The TOTP
replay test obtains a signed ID token from the original code and submits the same OTP within its original time
step. Independent synthetic identities keep OTP replay protection enabled across the suite. The cookie and
client switching tests use the same browser context and verify signed ID-token `auth_time` on forced reauthentication.

Contract verification with synthetic inputs leaves deployed callback handling, application logout, BFF session
limits and distributed refresh, mobile activity enforcement, native link dispatch, and protected API authorization
open. Local signature verification of a previously issued access JWT does not exercise the API's account and role
checks. Persisted-realm reconciliation, pre-MFA sessions and lost-factor recovery require separate verification.
Existing sessions and their refresh grants need explicit inventory and cutover handling before newly enforced MFA
can be assumed for persisted installations. Recovery and factor removal require an approved identity-verification
and credential replacement policy.

## Dispose of a run

Record the image IDs, run label, exact container and network IDs, and sanitized test results before stopping the test service and then its database. Apply the same steps after a failed startup. When authorized to remove the resources, confirm the recorded label and IDs and verify that the network has no other users. Remove only those stopped containers, then that network. Verify the private fixture parent's path and contents before deleting its three known files and the empty directories. Clear `KEYCLOAK_TEST_ORIGIN` and `KEYCLOAK_TEST_REALMS` in the test shell. Keep reusable images, volumes and dependencies.
