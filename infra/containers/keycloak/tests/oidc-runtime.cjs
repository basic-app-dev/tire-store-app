const assert = require('node:assert/strict');
const { createHash, createHmac, createPublicKey, randomBytes, verify } = require('node:crypto');
const { createRequire } = require('node:module');
const { join } = require('node:path');
const { before, test } = require('node:test');
const { setTimeout: delay } = require('node:timers/promises');

const { readRealm, readRuntimePath, verifyRuntimeDiscovery } = require('./prepare-runtime-realms.cjs');
const registrations = require('../oidc-client-registrations.json');
const redirects = require('./oidc-clients.json');

const origin = process.env.KEYCLOAK_TEST_ORIGIN ?? '';
const fixtureDirectory = process.env.KEYCLOAK_TEST_REALMS;
assert.ok(/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(origin),
  'Set KEYCLOAK_TEST_ORIGIN to the disposable Keycloak IPv4 loopback origin');
assert.ok(fixtureDirectory, 'Set KEYCLOAK_TEST_REALMS to the disposable fixture directory');
const httpRelativePath = readRuntimePath(fixtureDirectory);

const requireFromWeb = createRequire(join(__dirname, '../../../../apps/customer-web/package.json'));
const { chromium } = requireFromWeb('@playwright/test');

const realmNames = Object.keys(registrations);
const issuers = Object.fromEntries(realmNames.map((realm) =>
  [realm, `${origin}${httpRelativePath}/realms/${realm}`]));

before(async () => {
  await Promise.all(Object.values(issuers).map((issuer) => verifyRuntimeDiscovery(issuer)));
});

function authorizationRequest(issuer, client, redirect = client.redirectUris[0]) {
  const verifier = randomBytes(32).toString('base64url');
  const state = randomBytes(24).toString('base64url');
  const nonce = randomBytes(24).toString('base64url');
  const url = new URL(`${issuer}/protocol/openid-connect/auth`);
  url.search = new URLSearchParams({
    response_type: 'code',
    scope: 'openid',
    client_id: client.clientId,
    redirect_uri: redirect,
    state,
    nonce,
    code_challenge: createHash('sha256').update(verifier).digest('base64url'),
    code_challenge_method: 'S256',
  });
  return { issuer, url, verifier, state, nonce, redirect };
}

async function withBrowser(check) {
  let browser;
  try {
    browser = await chromium.launch();
    const context = await browser.newContext({ serviceWorkers: 'block' });
    await context.route('**/*', (route) => {
      const url = new URL(route.request().url());
      const withinRun = url.origin === origin && url.pathname.startsWith(`${httpRelativePath}/`);
      return withinRun ? route.continue() : route.abort();
    });
    await check(await context.newPage(), context.request, context);
  } catch (error) {
    if (error instanceof assert.AssertionError) throw error;
    throw new Error('Browser or HTTP operation failed; check the isolated Keycloak and Chromium setup');
  } finally {
    await browser?.close();
  }
}

async function postForm(page, request, selector, fields, authorization) {
  const form = page.locator(selector);
  assert.equal(await form.count(), 1, `Expected ${selector} on the Keycloak page`);
  const action = new URL(await form.getAttribute('action'), page.url());
  const loginPath = `${new URL(authorization.issuer).pathname}/login-actions/`;
  assert.ok(action.origin === origin && action.pathname.startsWith(loginPath),
    'Form action must use the intended disposable realm');
  return request.post(action.href, { form: fields, maxRedirects: 0 });
}

function protocolCallback(reply, authorization) {
  const location = reply.headers().location;
  assert.ok(location, 'Expected an OIDC callback');
  const callback = new URL(location);
  const destination = new URL(callback);
  destination.search = '';
  assert.ok(destination.href === authorization.redirect &&
    callback.searchParams.get('state') === authorization.state, 'Unexpected OIDC callback or state');
  return callback;
}

async function submitForm(page, request, selector, fields, authorization) {
  const reply = await postForm(page, request, selector, fields, authorization);
  const location = reply.headers().location;
  assert.ok(location, `Keycloak did not return a callback from ${selector} (HTTP ${reply.status()})`);
  const callback = protocolCallback(reply, authorization);
  const code = callback.searchParams.get('code');
  assert.ok(code && !callback.searchParams.has('error'), 'Callback was missing an authorization code');
  return code;
}

function requestTokens(issuer, client, grant, authenticateClient) {
  const body = new URLSearchParams({ client_id: client.clientId, ...grant });
  const headers = { 'Content-Type': 'application/x-www-form-urlencoded' };
  if (authenticateClient) {
    headers.Authorization = `Basic ${Buffer.from(`${client.clientId}:${client.secret}`).toString('base64')}`;
  }
  return fetch(`${issuer}/protocol/openid-connect/token`, {
    method: 'POST', body, headers, redirect: 'error', signal: AbortSignal.timeout(10000),
  });
}

function redeemCode(issuer, client, authorization, code, { authenticateClient, verifier = authorization.verifier }) {
  return requestTokens(issuer, client, {
    grant_type: 'authorization_code', redirect_uri: authorization.redirect, code,
    ...(verifier === null ? {} : { code_verifier: verifier }),
  }, authenticateClient);
}


const passwordForm = '#kc-form-login';
const otpForm = '#kc-otp-login-form';
const enrollmentForm = '#kc-totp-settings-form';

function loginFields(user) {
  return { username: user.username, password: user.credentials[0].value };
}

function currentTotpCounter() {
  return Math.floor(Date.now() / 30000);
}

function totp(seed, counter = currentTotpCounter()) {
  const input = Buffer.alloc(8);
  input.writeBigUInt64BE(BigInt(counter));
  const hash = createHmac('sha1', seed).update(input).digest();
  const offset = hash[hash.length - 1] & 15;
  return String((hash.readUInt32BE(offset) & 0x7fffffff) % 1000000).padStart(6, '0');
}

async function employeePassword(page, fields, nextForm) {
  await page.locator(`${passwordForm} [name=username]`).fill(fields.username);
  await page.locator(`${passwordForm} [name=password]`).fill(fields.password);
  await page.locator(passwordForm).evaluate((form) => form.requestSubmit());
  await page.locator(nextForm).waitFor({ timeout: 10000 }).catch(() => {
    assert.fail(`Password submission did not reach ${nextForm}`);
  });
}

async function authenticate(page, request, authorization, fields, employee) {
  await page.goto(authorization.url.href);
  if (!employee) return submitForm(page, request, passwordForm, fields, authorization);

  await employeePassword(page, employee.fields, otpForm);
  const counter = Math.max(currentTotpCounter(), employee.lastCounter + 1);
  employee.lastCounter = counter;
  return submitForm(page, request, otpForm, { otp: totp(employee.seed, counter) }, authorization);
}

async function signIn(page, request, issuer, client, fields, employee, redirect) {
  const authorization = authorizationRequest(issuer, client, redirect);
  const code = await authenticate(page, request, authorization, fields, employee);
  return redeemCode(issuer, client, authorization, code, { authenticateClient: !client.publicClient });
}

async function verifySignedToken(token, issuer) {
  assert.ok(typeof token === 'string' && token.split('.').length === 3, 'Expected a signed JWT');
  const [header, payload, signature] = token.split('.');
  const { alg, kid } = JSON.parse(Buffer.from(header, 'base64url'));
  const jwks = await fetch(`${issuer}/protocol/openid-connect/certs`, {
    redirect: 'error', signal: AbortSignal.timeout(10000),
  });
  assert.equal(jwks.status, 200);
  const { keys } = await jwks.json();
  const key = keys.find((key) => key.kid === kid);
  assert.ok(alg === 'RS256' && key?.kty === 'RSA', 'Expected a realm RS256 signing key');
  assert.ok(verify('RSA-SHA256', Buffer.from(`${header}.${payload}`),
    createPublicKey({ key, format: 'jwk' }), Buffer.from(signature, 'base64url')), 'Invalid token signature');

  const claims = JSON.parse(Buffer.from(payload, 'base64url'));
  assert.ok(claims.iss === issuer, 'Unexpected token issuer');
  return claims;
}

async function verifyAccessToken(response, issuer, clientId, accountType) {
  assert.equal(response.status, 200, 'Expected a successful token response');
  const tokens = await response.json();
  const claims = await verifySignedToken(tokens.access_token, issuer);
  const now = Math.floor(Date.now() / 1000);
  assert.ok(claims.iss === issuer && claims.azp === clientId, 'Issuer or authorized party mismatch');
  assert.ok(typeof claims.sub === 'string' && claims.sub.length > 0, 'Missing subject');
  assert.ok(claims.account_type === accountType, 'Unexpected account classification');
  const audiences = [claims.aud].flat();
  assert.ok(audiences.length === 1 && audiences[0] === 'carzoneauto-api', 'Unexpected end-user API audience');
  assert.ok(Number.isInteger(claims.iat) && Number.isInteger(claims.exp) &&
    claims.iat <= now && claims.exp > now && claims.exp > claims.iat, 'Invalid token timestamps');
  // Keycloak reads the clock separately for issuance and expiration, which can cross a second boundary.
  assert.ok(Math.abs(claims.exp - claims.iat - 300) <= 1, 'Expected a five-minute access token lifetime');
  return tokens;
}


async function verifyFreshIdToken(response, client, authorization, started) {
  assert.equal(response.status, 200, 'Expected an authenticated token response');
  const { id_token: token, refresh_token: refreshToken } = await response.json();
  const claims = await verifySignedToken(token, authorization.issuer);
  const now = Math.floor(Date.now() / 1000);
  assert.ok(claims.aud === client.clientId && claims.azp === client.clientId &&
    claims.nonce === authorization.nonce, 'ID token is not bound to the authorization attempt');
  assert.ok(Number.isInteger(claims.exp) && claims.exp > now &&
    Number.isInteger(claims.auth_time) && claims.auth_time >= started &&
    claims.auth_time <= now, 'ID token authentication time is outside this attempt');
  return { authTime: claims.auth_time, refreshToken };
}

async function withDisposableAdmin(issuer, check) {
  const password = process.env.KEYCLOAK_TEST_ADMIN_PASSWORD;
  assert.ok(password?.length >= 32, 'Use the disposable master bootstrap admin for runtime read-back');
  const master = `${origin}${httpRelativePath}/realms/master/protocol/openid-connect/token`;
  const response = await fetch(master, {
    method: 'POST',
    body: new URLSearchParams({
      grant_type: 'password', client_id: 'admin-cli', username: 'oidc-fixture-admin', password,
    }),
    redirect: 'error',
    signal: AbortSignal.timeout(10000),
  });
  assert.equal(response.status, 200, 'Disposable admin authentication failed');
  const { access_token: token } = await response.json();
  const base = `${origin}${httpRelativePath}/admin/realms/${new URL(issuer).pathname.split('/').at(-1)}`;
  await check(async (path = '', settings) => {
    const reply = await fetch(base + path, {
      method: settings ? 'PUT' : 'GET',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: settings ? JSON.stringify(settings) : undefined,
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
    });
    assert.equal(reply.status, settings ? 204 : 200, 'Disposable realm configuration request failed');
    if (!settings) return reply.json();
  });
}

for (const [index, realmName] of realmNames.entries()) {
  const issuer = issuers[realmName];
  const otherIssuer = issuers[realmNames[1 - index]];
  const accountType = realmName === 'carzoneauto-external' ? 'CUSTOMER' : 'EMPLOYEE';
  const runtimeRealm = readRealm(fixtureDirectory, realmName);
  const user = runtimeRealm.users.find(({ username }) => username === `oidc-test-${realmName}`);
  assert.ok(user?.email.endsWith('@example.invalid'), 'Expected a generated fixture identity');
  const fields = loginFields(user);
  const enrolledUsers = runtimeRealm.users.filter(({ credentials }) => credentials[1]?.type === 'otp');
  let nextEmployee = 0;
  function employeeFixture() {
    if (accountType === 'CUSTOMER') return undefined;
    const employee = enrolledUsers[nextEmployee++];
    assert.ok(employee, 'Expected an unused enrolled employee fixture');
    return { fields: loginFields(employee), seed: JSON.parse(employee.credentials[1].secretData).value, lastCounter: -1 };
  }

  const clients = registrations[realmName].map(({ clientId }) => {
    const client = runtimeRealm.clients.find((client) => client.clientId === clientId);
    assert.ok(client, 'Expected a rendered registration');
    assert.deepEqual(client.redirectUris, redirects[clientId].redirectUris);
    assert.equal(client.attributes['post.logout.redirect.uris'], redirects[clientId].postLogoutRedirectUris.join('##'));
    return client;
  });
  const webClient = clients.find(({ publicClient }) => !publicClient);

  for (const client of clients) {
    for (const [index, redirect] of client.redirectUris.entries()) {
      test(`${client.clientId} issues a signed, classified access token via callback ${index + 1}`, () =>
        withBrowser(async (page, request) => {
          const response = await signIn(page, request, issuer, client, fields, employeeFixture(), redirect);
          await verifyAccessToken(response, issuer, client.clientId, accountType);
        }));
    }

    test(`${client.clientId} rejects authorization without an S256 challenge`, async () => {
      const { url, redirect, state } = authorizationRequest(issuer, client);
      for (const method of [null, 'plain']) {
        if (method === null) {
          url.searchParams.delete('code_challenge');
          url.searchParams.delete('code_challenge_method');
        } else {
          url.searchParams.set('code_challenge', randomBytes(32).toString('base64url'));
          url.searchParams.set('code_challenge_method', method);
        }
        const rejection = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
        const location = rejection.headers.get('location');
        assert.ok(location, 'Expected a protocol error at the registered callback');
        const callback = new URL(location);
        const destination = new URL(callback);
        destination.search = '';
        assert.ok(destination.href === redirect && callback.searchParams.get('state') === state &&
          callback.searchParams.get('error') === 'invalid_request' && !callback.searchParams.has('code'),
        'Keycloak must reject a missing or non-S256 challenge before login');
      }
    });

    for (const proof of ['missing', 'incorrect']) {
      test(`${client.clientId} rejects PKCE token redemption when the verifier is ${proof}`, () =>
        withBrowser(async (page, request) => {
          const authorization = authorizationRequest(issuer, client);
          const code = await authenticate(page, request, authorization, fields, employeeFixture());
          const response = await redeemCode(issuer, client, authorization, code, {
            authenticateClient: !client.publicClient,
            verifier: proof === 'missing' ? null : randomBytes(32).toString('base64url'),
          });
          const { error } = await response.json();
          assert.ok(response.status === 400 && error === 'invalid_grant',
            'A valid code and client authentication must not bypass the PKCE verifier');
        }));
    }

    if (!client.publicClient) {
      test(`${client.clientId} requires client authentication even with a valid PKCE verifier`, () =>
        withBrowser(async (page, request) => {
          const authorization = authorizationRequest(issuer, client);
          const code = await authenticate(page, request, authorization, fields, employeeFixture());
          const response = await redeemCode(issuer, client, authorization, code, { authenticateClient: false });
          const { error } = await response.json();
          assert.ok(response.status === 401 && error === 'unauthorized_client',
            'A valid PKCE verifier must not bypass confidential client authentication');
        }));
    }

    test(`${client.clientId} is unavailable in the other realm`, async () => {
      const { url } = authorizationRequest(otherIssuer, client);
      const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
      assert.equal(response.status, 400, 'The other realm must reject this client');
      assert.ok(!response.headers.has('location'), 'Unrecognized clients must not receive a redirect');
    });

    test(`${client.clientId} rejects unregistered callback paths`, async () => {
      const { url, redirect } = authorizationRequest(issuer, client);
      for (const candidate of [`${redirect}-unregistered`, `${redirect}*`]) {
        url.searchParams.set('redirect_uri', candidate);
        const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
        assert.equal(response.status, 400, 'Expected the altered path to be rejected');
        assert.ok(!response.headers.has('location'), 'An unregistered callback must not receive a redirect');
      }
    });
  }

  test(`${realmName} TIRE-238 rotates an online refresh token and rejects reuse`, () =>
    withBrowser(async (page, request) => {
      const login = await signIn(page, request, issuer, webClient, fields, employeeFixture());
      const { refresh_token: original } = await verifyAccessToken(login, issuer, webClient.clientId, accountType);
      assert.ok(typeof original === 'string' && original.length > 0, 'Expected an online refresh token');

      const grant = { grant_type: 'refresh_token', refresh_token: original };
      const refreshed = await requestTokens(issuer, webClient, grant, true);
      const { refresh_token: replacement } =
        await verifyAccessToken(refreshed, issuer, webClient.clientId, accountType);
      assert.ok(typeof replacement === 'string' && replacement.length > 0 && replacement !== original,
        'Expected a new refresh token');

      const reuse = await requestTokens(issuer, webClient, grant, true);
      assert.equal(reuse.status, 400, 'The used refresh token must be rejected');
      const { error } = await reuse.json();
      assert.ok(error === 'invalid_grant', 'Expected the used refresh token to be rejected as invalid');
    }));

  test(`${realmName} TIRE-238 omits offline access and rejects it for both registrations`, async () => {
    const { scopes_supported: scopes } = await verifyRuntimeDiscovery(issuer);
    assert.ok(Array.isArray(scopes) && scopes.includes('openid') && !scopes.includes('offline_access'),
      'Realm discovery must advertise openid without offline_access');
    for (const client of clients) {
      const { url, redirect, state } = authorizationRequest(issuer, client);
      url.searchParams.set('scope', 'openid offline_access');
      const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
      const location = response.headers.get('location');
      assert.ok(location, `Expected an OAuth denial sent to the ${client.clientId} fixture callback`);
      const callback = new URL(location);
      const returned = new URL(callback);
      returned.search = '';
      assert.ok(returned.href === redirect && callback.searchParams.get('state') === state &&
        callback.searchParams.get('error') === 'invalid_scope' && !callback.searchParams.has('code'),
        `Expected ${client.clientId} to be denied offline access before a code is issued`);
    }
  });

  for (const client of clients) {
    for (const [index, redirect] of redirects[client.clientId].postLogoutRedirectUris.entries()) {
      test(`${client.clientId} allows registered post-logout redirect ${index + 1} and rejects unlisted destinations`, () =>
        withBrowser(async (page, request) => {
          const login = await signIn(page, request, issuer, client, fields, employeeFixture());
          const { id_token: idToken } = await verifyAccessToken(login, issuer, client.clientId, accountType);
          assert.ok(typeof idToken === 'string' && idToken.length > 0, 'Expected a synthetic ID token');

          const { end_session_endpoint: endpoint } = await verifyRuntimeDiscovery(issuer);
          const state = randomBytes(24).toString('base64url');
          const logout = new URL(endpoint);
          logout.search = new URLSearchParams({ id_token_hint: idToken, state });
          for (const denied of [client.redirectUris[0], `${redirect}*`]) {
            logout.searchParams.set('post_logout_redirect_uri', denied);
            const response = await request.get(logout.href, { maxRedirects: 0 });
            assert.equal(response.status(), 400, 'Expected Keycloak to reject an unregistered post-logout URI');
            assert.ok(!response.headers().location, 'An unregistered logout URI must not receive a redirect');
          }
          logout.searchParams.set('post_logout_redirect_uri', redirect);
          const response = await request.get(logout.href, { maxRedirects: 0 });
          const expected = new URL(redirect);
          expected.searchParams.set('state', state);
          assert.ok(response.status() === 302 && response.headers().location === expected.href,
            'Expected Keycloak to return the synthetic logout redirect and state');
        }));
    }
  }

  for (const portal of clients) {
    test(`${portal.clientId} rejects the other realm's identity`, () =>
      withBrowser(async (page, request) => {
      const otherRealm = readRealm(fixtureDirectory, realmNames[1 - index]);
      const otherUser = otherRealm.users.find(({ username }) => username === `oidc-test-${otherRealm.realm}`);
      assert.ok(otherUser?.email.endsWith('@example.invalid'), 'Expected a generated fixture identity');
      const authorization = authorizationRequest(issuer, portal);
      await page.goto(authorization.url.href);
      const response = await postForm(page, request, '#kc-form-login', {
        username: otherUser.username, password: otherUser.credentials[0].value,
      }, authorization);
      assert.equal(response.status(), 200, 'Expected the login form to be shown again');
      assert.ok(!response.headers().location && (await response.text()).includes('Invalid username or password.'),
        'The other realm identity must not receive an authorization redirect');
      }));
  }


  if (accountType === 'EMPLOYEE') {
    test('employee MFA flow, onboarding actions, and client bindings are effective after import', () =>
      withDisposableAdmin(issuer, async (read) => {
        const realm = await read();
        assert.equal(realm.browserFlow, 'employee-browser-mfa');
        assert.equal(realm.resetPasswordAllowed, false);
        assert.equal(realm.ssoSessionIdleTimeout, 1800);
        assert.equal(realm.ssoSessionMaxLifespan, 43200);
        const executions = await read('/authentication/flows/employee-browser-mfa/executions');
        assert.deepEqual(executions.map(({ providerId, requirement }) => [providerId, requirement]), [
          ['auth-username-password-form', 'REQUIRED'],
          ['auth-otp-form', 'REQUIRED'],
        ]);
        const actions = await read('/authentication/required-actions');
        for (const alias of ['CONFIGURE_TOTP', 'VERIFY_EMAIL', 'UPDATE_PASSWORD']) {
          assert.ok(actions.some((action) => action.alias === alias && action.providerId === alias && action.enabled),
            `Missing required action ${alias}`);
        }
        for (const client of clients) {
          const [liveClient] = await read('/clients?clientId=' + client.clientId);
          assert.ok(liveClient?.clientId === client.clientId &&
            !liveClient.authenticationFlowBindingOverrides?.browser &&
            !liveClient.serviceAccountsEnabled && !liveClient.directAccessGrantsEnabled,
            'Employee frontend client must use the realm browser flow with interactive grants only');
        }
        const serviceGrant = await requestTokens(issuer, webClient, { grant_type: 'client_credentials' }, true);
        assert.equal(serviceGrant.status, 401, 'Employee web must not issue service identity tokens');
      }));

    test('unenrolled employee cannot complete authorization without proving TOTP possession', () =>
      withBrowser(async (page, request) => {
        const attempt = authorizationRequest(issuer, webClient);
        await page.goto(attempt.url.href);
        await employeePassword(page, fields, enrollmentForm);
        const seed = await page.locator('#totpSecret').inputValue();
        assert.ok(seed.length > 0, 'Expected Keycloak-generated enrollment material');
        const invalid = await postForm(page, request, enrollmentForm, {
          totp: 'invalid', totpSecret: seed, userLabel: 'Fixture device',
        }, attempt);
        assert.ok(invalid.status() === 200 && !invalid.headers().location &&
          (await invalid.text()).includes('input-error-otp-code'), 'Invalid enrollment must remain incomplete');
        assert.equal(await page.locator('#cancelTOTPBtn').count(), 0, 'Mandatory enrollment must not offer a skip');
        // Abandon the attempt. A new browser transaction still has to enroll.
        await page.close();
      }));

    test('successful first TOTP enrollment completes the employee authorization', () =>
      withBrowser(async (page, request) => {
        const attempt = authorizationRequest(issuer, webClient);
        const start = Math.floor(Date.now() / 1000);
        await page.goto(attempt.url.href);
        await employeePassword(page, fields, enrollmentForm);
        const seed = await page.locator('#totpSecret').inputValue();
        const code = await submitForm(page, request, enrollmentForm, {
          totp: totp(seed), totpSecret: seed, userLabel: 'Fixture device',
        }, attempt);
        const response = await redeemCode(issuer, webClient, attempt, code, { authenticateClient: true });
        await verifyFreshIdToken(response, webClient, attempt, start);
      }));

    test('enrolled employee gets no callback after omitted or invalid OTP', () =>
      withBrowser(async (page, request) => {
        const employee = employeeFixture();
        for (const fields of [{}, { otp: 'invalid' }]) {
          const attempt = authorizationRequest(issuer, webClient);
          await page.goto(attempt.url.href);
          await employeePassword(page, employee.fields, otpForm);
          const denied = await postForm(page, request, otpForm, fields, attempt);
          assert.ok(denied.status() === 200 && !denied.headers().location, 'OTP denial must not issue a callback');
        }
      }));

    for (const first of clients) {
      const second = clients.find((client) => client !== first);
      test(`${first.clientId} to ${second.clientId} requires MFA despite an existing realm cookie`, () =>
        withBrowser(async (page, request, context) => {
          const employee = employeeFixture();
          const initial = authorizationRequest(issuer, first);
          const start = Math.floor(Date.now() / 1000);
          const firstCode = await authenticate(page, request, initial, fields, employee);
          const firstResponse = await redeemCode(issuer, first, initial, firstCode, { authenticateClient: !first.publicClient });
          const { authTime } = await verifyFreshIdToken(firstResponse, first, initial, start);
          assert.ok((await context.cookies()).some(({ name, path, value }) =>
            name === 'KEYCLOAK_IDENTITY' && path.startsWith(httpRelativePath) && value),
            'Expected a live employee SSO cookie in the same browser context');

          for (const client of [first, second]) {
            const silent = authorizationRequest(issuer, client);
            silent.url.searchParams.set('prompt', 'none');
            const callback = protocolCallback(await request.get(silent.url.href, { maxRedirects: 0 }), silent);
            assert.ok(['login_required', 'interaction_required'].includes(callback.searchParams.get('error')) &&
              !callback.searchParams.has('code'), 'Silent authorization must not issue a code');
          }

          const ordinary = authorizationRequest(issuer, second);
          await page.goto(ordinary.url.href);
          assert.equal(await page.locator(passwordForm).count(), 1, 'Ordinary cross-client authorization must ask for password');
          await employeePassword(page, employee.fields, otpForm);

          // Ensure the new attempt is distinguishable from the previous authentication in whole seconds.
          if (Math.floor(Date.now() / 1000) === authTime) await delay(1100);
          const forcedStart = Math.floor(Date.now() / 1000);
          const forced = authorizationRequest(issuer, second);
          forced.url.searchParams.set('prompt', 'login');
          forced.url.searchParams.set('max_age', '0');
          const forcedCode = await authenticate(page, request, forced, fields, employee);
          const response = await redeemCode(issuer, second, forced, forcedCode, { authenticateClient: !second.publicClient });
          const reauthenticated = await verifyFreshIdToken(response, second, forced, forcedStart);
          assert.ok(reauthenticated.authTime > authTime, 'Reauthentication must advance auth_time');
        }));
    }
  }

  test(`${realmName} exposes self-registration only for customers`, () =>
    withBrowser(async (page, request) => {
      const client = webClient;
      const authorization = authorizationRequest(issuer, client);
      await page.goto(authorization.url.href);
      assert.equal(await page.locator('#kc-form-login').count(), 1);
      const registration = page.locator('#kc-registration a');
      if (accountType === 'EMPLOYEE') {
        assert.equal(await registration.count(), 0);
        const directRegistration = new URL(`${issuer}/protocol/openid-connect/registrations`);
        directRegistration.search = authorization.url.search;
        const denied = await request.get(directRegistration.href, { maxRedirects: 0 });
        assert.equal(denied.status(), 400, 'Employee self-registration must be denied by Keycloak');
        return;
      }

      assert.equal(await registration.count(), 1);
      await registration.click();
      await page.locator('#kc-register-form').waitFor({ state: 'visible' });
      const username = `oidc-test-registration-${randomBytes(8).toString('hex')}`;
      const password = randomBytes(32).toString('hex');
      const registrationFields = {
        username, password, 'password-confirm': password,
        firstName: 'Synthetic', lastName: 'Customer',
      };
      const employeeRealm = readRealm(fixtureDirectory, 'carzoneauto-internal');
      const employee = employeeRealm.users.find(({ username }) => username === 'oidc-test-carzoneauto-internal');
      assert.ok(employee?.email.endsWith('@example.invalid'), 'Expected a generated employee identity');
      const guarded = await postForm(page, request, '#kc-register-form', {
        ...registrationFields, email: employee.email,
      }, authorization);
      assert.ok(guarded.status() === 200 && !guarded.headers().location &&
        (await guarded.text()).includes('An employee is already using this email address.'),
      'The customer realm must block registration using the employee email');
      // The guard response can rotate the form action. Reload the form from the same disposable issuer.
      const customerAuthorization = authorizationRequest(issuer, client);
      await page.goto(customerAuthorization.url.href);
      await page.locator('#kc-registration a').click();
      const code = await submitForm(page, request, '#kc-register-form', {
        ...registrationFields, email: `${username}@example.invalid`,
      }, customerAuthorization);
      const response = await redeemCode(issuer, client, customerAuthorization, code, { authenticateClient: true });
      await verifyAccessToken(response, issuer, client.clientId, accountType);
    }));

  if (accountType === 'EMPLOYEE') {
    for (const [deadline, settings] of Object.entries({
      idle: { ssoSessionIdleTimeout: 6, ssoSessionMaxLifespan: 43200 },
      absolute: { ssoSessionIdleTimeout: 1800, ssoSessionMaxLifespan: 6 },
    })) {
      test(`Keycloak rejects employee refresh after the shortened ${deadline} deadline`, () =>
        withDisposableAdmin(issuer, async (configure) => {
          const original = await configure();
          try {
            await configure('', settings);
            await withBrowser(async (page, request) => {
              const attempt = authorizationRequest(issuer, webClient);
              const started = Math.floor(Date.now() / 1000);
              const code = await authenticate(page, request, attempt, fields, employeeFixture());
              const login = await redeemCode(issuer, webClient, attempt, code, { authenticateClient: true });
              const { refreshToken } = await verifyFreshIdToken(login, webClient, attempt, started);
              const refresh = (token) => requestTokens(issuer, webClient, {
                grant_type: 'refresh_token', refresh_token: token,
              }, true);
              const beforeDeadline = await refresh(refreshToken);
              assert.equal(beforeDeadline.status, 200, 'Expected refresh before the shortened deadline');
              const { refresh_token: replacement } = await beforeDeadline.json();
              assert.ok(replacement, 'Expected a rotated online refresh token');
              await delay(7000);
              const afterDeadline = await refresh(replacement);
              assert.equal(afterDeadline.status, 400, 'Expected refresh rejection after the Keycloak deadline');
              assert.ok((await afterDeadline.json()).error === 'invalid_grant', 'Expected invalid_grant after expiry');
            });
          } finally {
            await configure('', {
              ssoSessionIdleTimeout: original.ssoSessionIdleTimeout,
              ssoSessionMaxLifespan: original.ssoSessionMaxLifespan,
            });
          }
        }));
    }
  }
}
