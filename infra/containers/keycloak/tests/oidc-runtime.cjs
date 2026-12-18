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
const { chromium, request: apiRequest } = requireFromWeb('@playwright/test');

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
    return await check(await context.newPage(), context.request, context);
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

async function requestTokens(issuer, client, grant, authenticateClient, context) {
  const body = new URLSearchParams({ client_id: client.clientId, ...grant });
  const headers = { 'Content-Type': 'application/x-www-form-urlencoded' };
  if (authenticateClient) {
    headers.Authorization = `Basic ${Buffer.from(`${client.clientId}:${client.secret}`).toString('base64')}`;
  }
  const endpoint = `${issuer}/protocol/openid-connect/token`;
  if (context) {
    const reply = await context.post(endpoint, { data: body.toString(), headers, maxRedirects: 0, timeout: 10000 });
    return { status: reply.status(), json: () => reply.json() };
  }
  return fetch(endpoint, {
    method: 'POST', body, headers, redirect: 'error', signal: AbortSignal.timeout(10000),
  });
}

function refresh(issuer, client, token, context) {
  assert.ok(typeof token === 'string' && token.length > 0, 'Expected an online refresh token');
  return requestTokens(issuer, client, { grant_type: 'refresh_token', refresh_token: token }, !client.publicClient, context);
}

async function invalidRefresh(response, message) {
  assert.equal(response.status, 400, message);
  const { error, error_description: reason } = await response.json();
  assert.ok(error === 'invalid_grant', message);
  return reason;
}

function refreshExpiry(token) {
  // Read metadata from the unmodified token-endpoint response. Keycloak verifies the token itself.
  const segments = token?.split('.');
  assert.ok(segments?.length === 3, 'Expected a JWT refresh token from the disposable issuer');
  const { exp } = JSON.parse(Buffer.from(segments[1], 'base64url'));
  assert.ok(Number.isInteger(exp), 'Expected a numeric refresh token expiration');
  return exp;
}

function assertRotation(previous, next) {
  assert.ok(typeof next === 'string' && next.length > 0 && next !== previous, 'Expected a new refresh token');
}

const reuseReasons = ['Stale token', 'Maximum allowed refresh token reuse exceeded'];
const inactiveReasons = ['Session not active', 'Client session not active', "Session doesn't have required client"];

async function refreshOutcome(response, issuer, client, accountType, previous) {
  if (response.status === 200) {
    const { refresh_token: token } = await verifyAccessToken(response, issuer, client.clientId, accountType);
    assertRotation(previous, token);
    return { result: 'rotated', token };
  }
  const reason = await invalidRefresh(response, 'Expected a refresh rotation or a session/reuse rejection');
  assert.ok([...reuseReasons, ...inactiveReasons].includes(reason), 'Unexpected reason for refresh rejection');
  return { result: reason };
}

async function raceRefresh(issuer, client, token) {
  const contexts = [];
  try {
    for (let index = 0; index < 2; index++) contexts.push(await apiRequest.newContext());
    const timings = contexts.map(() => ({}));
    const replies = await Promise.allSettled(contexts.map(async (context, index) => {
      timings[index].start = performance.now();
      const response = await refresh(issuer, client, token, context);
      timings[index].end = performance.now();
      // Read the body before closing the context, then keep the shared response interface.
      const body = await response.json();
      return { status: response.status, json: async () => body };
    }));
    assert.ok(replies.every(({ status }) => status === 'fulfilled'), 'Both concurrent refresh requests must respond');
    const overlap = Math.min(...timings.map(({ end }) => end)) - Math.max(...timings.map(({ start }) => start));
    assert.ok(overlap > 0, 'The independent refresh requests must be in flight together');
    return { responses: replies.map(({ value }) => value), overlap };
  } finally {
    await Promise.all(contexts.map((context) => context.dispose()));
  }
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

const totpPeriod = 30000;

function currentTotpCounter() {
  return Math.floor(Date.now() / totpPeriod);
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

async function verifyAccessToken(response, issuer, clientId, accountType, sessionDeadline) {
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
  if (sessionDeadline === undefined) {
    // Keycloak reads the clock separately for issuance and expiration, which can cross a second boundary.
    assert.ok(Math.abs(claims.exp - claims.iat - 300) <= 1, 'Expected a five-minute access token lifetime');
  } else {
    assert.equal(claims.exp, sessionDeadline, 'Access JWT expiration must be capped by the shortened absolute deadline');
  }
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
  return { authTime: claims.auth_time, refreshToken, sid: claims.sid, sub: claims.sub };
}

function readSessions(admin, subject) {
  assert.ok(typeof subject === 'string' && subject.length > 0, 'Expected a signed token subject');
  return admin(`/users/${encodeURIComponent(subject)}/sessions`);
}

function hasIdentityCookie(cookies, issuer) {
  return cookies.some(({ name, path, value }) =>
    name === 'KEYCLOAK_IDENTITY' && path.startsWith(new URL(issuer).pathname) && value);
}

async function assertSilentAuthorizationDenied(issuer, client, request) {
  const silent = authorizationRequest(issuer, client);
  silent.url.searchParams.set('prompt', 'none');
  const callback = protocolCallback(await request.get(silent.url.href, { maxRedirects: 0 }), silent);
  assert.ok(['login_required', 'interaction_required'].includes(callback.searchParams.get('error')) &&
    !callback.searchParams.has('code'), 'Silent authorization must not issue a code');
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
  await check(async (path = '', { method = 'GET', settings } = {}) => {
    const reply = await fetch(base + path, {
      method,
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: settings ? JSON.stringify(settings) : undefined,
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
    });
    assert.equal(reply.status, method === 'GET' ? 200 : 204, `Disposable admin ${method} failed`);
    if (method === 'GET') return reply.json();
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

  test(`${realmName} rotates an online refresh token, rejects ancestor reuse and checks the latest descendant`, (t) =>
    withBrowser(async (page, request) => {
      const login = await signIn(page, request, issuer, webClient, fields, employeeFixture());
      const { refresh_token: original } = await verifyAccessToken(login, issuer, webClient.clientId, accountType);
      const refreshed = await refresh(issuer, webClient, original);
      const { refresh_token: replacement } =
        await verifyAccessToken(refreshed, issuer, webClient.clientId, accountType);
      assertRotation(original, replacement);
      const current = await refresh(issuer, webClient, replacement);
      const { refresh_token: descendant } = await verifyAccessToken(current, issuer, webClient.clientId, accountType);
      assertRotation(replacement, descendant);

      const reuse = await invalidRefresh(await refresh(issuer, webClient, original), 'The used ancestor must be rejected');
      assert.ok(reuseReasons.includes(reuse), 'The valid but consumed ancestor must fail the reuse check');
      const latest = await refreshOutcome(await refresh(issuer, webClient, descendant), issuer, webClient, accountType, descendant);
      t.diagnostic(`Ancestor rejected (${reuse}); latest descendant: ${latest.result}`);
    }));

  test(`${realmName} enforces single-use refresh across two overlapping requests`, (t) =>
    withBrowser(async (page, request) => {
      const login = await signIn(page, request, issuer, webClient, fields, employeeFixture());
      const { refresh_token: original } = await verifyAccessToken(login, issuer, webClient.clientId, accountType);
      const { responses, overlap } = await raceRefresh(issuer, webClient, original);
      const results = await Promise.all(responses.map((response) => refreshOutcome(response, issuer, webClient, accountType, original)));
      const issued = results.filter(({ token }) => token);
      const followUps = [];
      for (const { token } of issued) {
        const { result } = await refreshOutcome(await refresh(issuer, webClient, token), issuer, webClient, accountType, token);
        followUps.push(result);
      }
      t.diagnostic(`Client-observed overlap ${Math.round(overlap)}ms; responses ${responses.map(({ status }) => status).join('/')}; ` +
        `outcomes ${results.map(({ result }) => result).join('/')}; descendant refresh ${followUps.join('/') || 'unavailable'}`);
      assert.equal(issued.length, 1, 'At most one request may consume a refresh token, and one must succeed');
      assert.ok(results.some(({ result }) => reuseReasons.includes(result)), 'The losing request must fail the reuse check');
    }));

  test(`${realmName} binds refresh to the original realm and client`, () =>
    withBrowser(async (page, request) => {
      const login = await signIn(page, request, issuer, webClient, fields, employeeFixture());
      const { refresh_token: original } = await verifyAccessToken(login, issuer, webClient.clientId, accountType);
      const mobileClient = clients.find(({ publicClient }) => publicClient);
      const otherRealm = readRealm(fixtureDirectory, realmNames[1 - index]);
      const otherWeb = otherRealm.clients.find(({ clientId }) => clientId.endsWith('-web'));
      const wrongClient = await invalidRefresh(await refresh(issuer, mobileClient, original), 'Wrong client must reject refresh');
      assert.ok(wrongClient === "Invalid refresh token. Token client and authorized client don't match",
        'Expected rejection at the client binding check');
      await invalidRefresh(await refresh(otherIssuer, otherWeb, original), 'Wrong realm must reject refresh');
      const { refresh_token: replacement } = await verifyAccessToken(
        await refresh(issuer, webClient, original), issuer, webClient.clientId, accountType);
      assertRotation(original, replacement);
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
      test(`${client.clientId} allows registered post-logout redirect ${index + 1}, ends the session and rejects unlisted destinations`, () =>
        withBrowser(async (page, request, context) => {
          const login = await signIn(page, request, issuer, client, fields, employeeFixture());
          const { id_token: idToken, refresh_token: original } = await verifyAccessToken(login, issuer, client.clientId, accountType);
          assert.ok(typeof idToken === 'string' && idToken.length > 0, 'Expected a synthetic ID token');
          assert.ok(hasIdentityCookie(await context.cookies(), issuer), 'Expected an authenticated browser session before logout');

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
          const { refresh_token: latest } = await verifyAccessToken(
            await refresh(issuer, client, original), issuer, client.clientId, accountType);
          assertRotation(original, latest);
          logout.searchParams.set('post_logout_redirect_uri', redirect);
          const response = await request.get(logout.href, { maxRedirects: 0 });
          const expected = new URL(redirect);
          expected.searchParams.set('state', state);
          assert.ok(response.status() === 302 && response.headers().location === expected.href,
            'Expected Keycloak to return the synthetic logout redirect and state');
          assert.ok(!hasIdentityCookie(await context.cookies(), issuer), 'Logout must clear the browser identity cookie');
          const reason = await invalidRefresh(await refresh(issuer, client, latest), 'Logout must invalidate the latest refresh token');
          assert.ok(inactiveReasons.includes(reason), 'Expected a session rejection after logout');
          await assertSilentAuthorizationDenied(issuer, client, request);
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
    test('administrator revokes only the selected employee session', () =>
      withDisposableAdmin(issuer, async (admin) => {
        const employeeSession = () => withBrowser(async (page, request) => {
          const response = await signIn(page, request, issuer, webClient, fields, employeeFixture());
          return verifyAccessToken(response, issuer, webClient.clientId, accountType);
        });
        const [target, employeeControl] = await Promise.all([employeeSession(), employeeSession()]);
        const targetId = await verifySignedToken(target.id_token, issuer);
        const controlId = await verifySignedToken(employeeControl.id_token, issuer);
        assert.ok(targetId.sid && controlId.sid && targetId.sid !== controlId.sid, 'Expected distinct employee sessions');
        const userSessions = async ({ sub, sid }) =>
          (await readSessions(admin, sub)).some(({ id }) => id === sid);
        assert.ok(await userSessions(targetId) && await userSessions(controlId), 'Both employee sessions must exist');

        const customerRealm = readRealm(fixtureDirectory, 'carzoneauto-external');
        const customerClient = customerRealm.clients.find(({ clientId }) => clientId === 'customer-web');
        const customer = customerRealm.users.find(({ username }) => username === 'oidc-test-carzoneauto-external');
        await withBrowser(async (page, request) => {
          const response = await signIn(page, request, otherIssuer, customerClient, loginFields(customer));
          const { refresh_token: customerToken } = await verifyAccessToken(response, otherIssuer, customerClient.clientId, 'CUSTOMER');
          await admin(`/sessions/${encodeURIComponent(targetId.sid)}`, { method: 'DELETE' });
          assert.ok(!await userSessions(targetId) && await userSessions(controlId), 'Only the targeted session must disappear');

          const reason = await invalidRefresh(await refresh(issuer, webClient, target.refresh_token),
            'The revoked session must reject refresh');
          assert.ok(inactiveReasons.includes(reason), 'Expected a session rejection after administrator revocation');
          const access = await verifySignedToken(target.access_token, issuer);
          assert.ok(access.exp > Math.floor(Date.now() / 1000), 'The previously issued JWT still verifies locally before exp');
          await verifyAccessToken(await refresh(issuer, webClient, employeeControl.refresh_token), issuer, webClient.clientId, accountType);
          await verifyAccessToken(await refresh(otherIssuer, customerClient, customerToken), otherIssuer, customerClient.clientId, 'CUSTOMER');
        });
      }));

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

    test('failed and abandoned employee enrollment leaves TOTP required in a new browser', async () => {
      await withBrowser(async (page, request) => {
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
      });
      await withBrowser(async (page) => {
        await page.goto(authorizationRequest(issuer, webClient).url.href);
        await employeePassword(page, fields, enrollmentForm);
      });
      await withDisposableAdmin(issuer, async (read) => {
        const [identity] = await read(`/users?exact=true&username=${encodeURIComponent(fields.username)}`);
        assert.ok(identity?.username === fields.username, 'Expected the disposable employee');
        const credentials = await read(`/users/${encodeURIComponent(identity.id)}/credentials`);
        assert.ok(credentials.some(({ type }) => type === 'password') && !credentials.some(({ type }) => type === 'otp'),
          'Invalid and abandoned enrollment must leave no OTP credential');
      });
    });

    test('successful first TOTP enrollment completes the employee authorization', () =>
      withBrowser(async (page, request) => {
        const attempt = authorizationRequest(issuer, webClient);
        const start = Math.floor(Date.now() / 1000);
        await page.goto(attempt.url.href);
        const enrolling = runtimeRealm.users.find(({ username }) => username === 'oidc-test-enrollment-success');
        await employeePassword(page, loginFields(enrolling), enrollmentForm);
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

    test('employee cannot reuse an accepted TOTP within the same time step', () =>
      withBrowser(async (page, request) => {
        const employee = employeeFixture();
        const first = authorizationRequest(issuer, webClient);
        await page.goto(first.url.href);
        await employeePassword(page, employee.fields, otpForm);
        const remaining = totpPeriod - Date.now() % totpPeriod;
        if (remaining < 15000) await delay(remaining + 1000);
        const counter = currentTotpCounter();
        const otp = totp(employee.seed, counter);
        const start = Math.floor(Date.now() / 1000);
        const code = await submitForm(page, request, otpForm, { otp }, first);
        const response = await redeemCode(issuer, webClient, first, code, { authenticateClient: true });
        await verifyFreshIdToken(response, webClient, first, start);

        const replay = authorizationRequest(issuer, webClient);
        await page.goto(replay.url.href);
        await employeePassword(page, employee.fields, otpForm);
        assert.equal(currentTotpCounter(), counter, 'The originally accepted OTP must still be in its issuing time step');
        const denied = await postForm(page, request, otpForm, { otp }, replay);
        assert.equal(currentTotpCounter(), counter, 'The replay response must arrive within the issuing time step');
        assert.ok(denied.status() === 200 && !denied.headers().location &&
          (await denied.text()).includes('Invalid authenticator code.'), 'Replay must fail at the OTP form');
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
          assert.ok(hasIdentityCookie(await context.cookies(), issuer),
            'Expected a live employee SSO cookie in the same browser context');

          for (const client of [first, second]) {
            await assertSilentAuthorizationDenied(issuer, client, request);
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
    for (const { limit, property, seconds, refreshAt } of [
      { limit: 'idle', property: 'ssoSessionIdleTimeout', seconds: 8, refreshAt: [4, 8, 12] },
      { limit: 'absolute', property: 'ssoSessionMaxLifespan', seconds: 12, refreshAt: [2, 4, 6, 8, 10] },
    ]) {
      test(`Keycloak enforces the shortened employee ${limit} deadline and requires fresh MFA afterward`, (t) =>
        withDisposableAdmin(issuer, async (configure) => {
          const original = await configure();
          // This separate session starts under the original policy. Keep its first refresh token
          // unused so we can exercise server-side session expiry while that JWT is still active.
          const prior = await withBrowser(async (page, request) => {
            const login = await signIn(page, request, issuer, webClient, fields, employeeFixture());
            return verifyAccessToken(login, issuer, webClient.clientId, accountType);
          });
          try {
            await configure('', { method: 'PUT', settings: { [property]: seconds } });
            const effective = await configure();
            assert.equal(effective[property], seconds, 'The test must use the shortened policy');
            assert.equal(effective.accessTokenLifespan, 300, 'The configured access token lifetime must stay at five minutes');
            const otherProperty = limit === 'idle' ? 'ssoSessionMaxLifespan' : 'ssoSessionIdleTimeout';
            assert.equal(effective[otherProperty], original[otherProperty], 'Only one limit may change in this scenario');
            await withBrowser(async (page, request) => {
              const employee = employeeFixture();
              const attempt = authorizationRequest(issuer, webClient);
              const started = Math.floor(Date.now() / 1000);
              const code = await authenticate(page, request, attempt, fields, employee);
              const login = await redeemCode(issuer, webClient, attempt, code, { authenticateClient: true });
              const { authTime, refreshToken, sid, sub } = await verifyFreshIdToken(login.clone(), webClient, attempt, started);
              const session = async () => (await readSessions(configure, sub)).find(({ id }) => id === sid);
              const initial = await session();
              assert.ok(Number.isInteger(initial?.start) && Number.isInteger(initial?.lastAccess),
                'Expected session start and last access from Keycloak');
              const accessDeadline = limit === 'absolute' ? initial.start / 1000 + seconds : undefined;
              await verifyAccessToken(login, issuer, webClient.clientId, accountType, accessDeadline);
              let current = refreshToken;
              for (const offset of refreshAt) {
                await delay(Math.max(0, initial.start + offset * 1000 + 200 - Date.now()));
                const response = await refresh(issuer, webClient, current);
                const { refresh_token: next } = await verifyAccessToken(response, issuer, webClient.clientId, accountType, accessDeadline);
                assertRotation(current, next);
                current = next;
              }
              const active = await session();
              assert.ok(active?.start === initial.start && active.lastAccess >= initial.start + refreshAt.at(-1) * 1000,
                'Refresh activity must advance Keycloak last access while keeping the same session start');

              const deadline = (limit === 'idle' ? active.lastAccess : initial.start) + seconds * 1000;
              const exp = refreshExpiry(current);
              await delay(Math.max(0, deadline + 1000 - Date.now()));
              const after = Date.now();
              assert.ok(after >= deadline && after <= deadline + 4000, 'Probe must be within four seconds after the deadline');
              const reason = await invalidRefresh(await refresh(issuer, webClient, current), 'Expected refresh rejection after expiry');
              if (reason === 'Token is not active') {
                assert.ok(Math.abs(exp * 1000 - deadline) <= 1000 && exp * 1000 <= after,
                  'Refresh JWT expiration must correspond to the configured session deadline');
              } else {
                assert.ok(inactiveReasons.includes(reason), 'Expected session expiry rather than token reuse');
              }
              assert.ok(refreshExpiry(prior.refresh_token) > Math.floor(Date.now() / 1000),
                'The unused control refresh JWT must still be within its original lifetime');
              const controlReason = await invalidRefresh(await refresh(issuer, webClient, prior.refresh_token),
                'The older session must expire under the shortened policy');
              assert.ok(inactiveReasons.includes(controlReason), 'An unexpired, unused JWT must fail the server-side session check');
              t.diagnostic(`${limit} ${seconds}s; last refresh at +${(active.lastAccess - initial.start) / 1000}s; ` +
                `denial at +${Math.floor((after - initial.start) / 1000)}s (${reason}); unexpired control JWT: ${controlReason}`);

              await assertSilentAuthorizationDenied(issuer, webClient, request);
              const reauth = authorizationRequest(issuer, webClient);
              reauth.url.searchParams.set('prompt', 'login');
              reauth.url.searchParams.set('max_age', '0');
              const reauthStarted = Math.floor(Date.now() / 1000);
              const freshCode = await authenticate(page, request, reauth, fields, employee);
              const freshLogin = await redeemCode(issuer, webClient, reauth, freshCode, { authenticateClient: true });
              const fresh = await verifyFreshIdToken(freshLogin, webClient, reauth, reauthStarted);
              assert.ok(fresh.authTime > authTime && fresh.sid && fresh.sid !== sid,
                'Interactive password and OTP must create a fresh session and advance auth_time');
            });
          } finally {
            await configure('', { method: 'PUT', settings: { [property]: original[property] } });
            assert.equal((await configure())[property], original[property], 'The original test realm policy must be restored');
          }
        }));
    }
  }
}
