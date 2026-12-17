const assert = require('node:assert/strict');
const { createHash, createPublicKey, randomBytes, verify } = require('node:crypto');
const { createRequire } = require('node:module');
const { join } = require('node:path');
const { before, test } = require('node:test');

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
  const url = new URL(`${issuer}/protocol/openid-connect/auth`);
  url.search = new URLSearchParams({
    response_type: 'code',
    scope: 'openid',
    client_id: client.clientId,
    redirect_uri: redirect,
    state,
    code_challenge: createHash('sha256').update(verifier).digest('base64url'),
    code_challenge_method: 'S256',
  });
  return { issuer, url, verifier, state, redirect };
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
    await check(await context.newPage(), context.request);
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

async function submitForm(page, request, selector, fields, authorization) {
  const reply = await postForm(page, request, selector, fields, authorization);
  const location = reply.headers().location;
  assert.ok(location, `Keycloak did not return a callback from ${selector} (HTTP ${reply.status()})`);
  const callback = new URL(location);
  const reference = new URL(authorization.redirect);
  assert.ok(callback.protocol === reference.protocol && callback.host === reference.host &&
    callback.pathname === reference.pathname, 'Unexpected callback URI');
  assert.ok(callback.searchParams.get('state') === authorization.state, 'Callback state mismatch');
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

async function signIn(page, request, issuer, client, fields, redirect) {
  const authorization = authorizationRequest(issuer, client, redirect);
  await page.goto(authorization.url.href);
  const code = await submitForm(page, request, '#kc-form-login', fields, authorization);
  return redeemCode(issuer, client, authorization, code, { authenticateClient: !client.publicClient });
}

async function verifyAccessToken(response, issuer, clientId, accountType) {
  assert.equal(response.status, 200, 'Expected a successful token response');
  const tokens = await response.json();
  const { access_token: token } = tokens;
  assert.ok(typeof token === 'string' && token.split('.').length === 3, 'Expected a signed access token');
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

for (const [index, realmName] of realmNames.entries()) {
  const issuer = issuers[realmName];
  const otherIssuer = issuers[realmNames[1 - index]];
  const accountType = realmName === 'carzoneauto-external' ? 'CUSTOMER' : 'EMPLOYEE';
  const runtimeRealm = readRealm(fixtureDirectory, realmName);
  const user = runtimeRealm.users.find(({ username }) => username === `oidc-test-${realmName}`);
  assert.ok(user?.email.endsWith('@example.invalid'), 'Expected a generated fixture identity');
  const fields = { username: user.username, password: user.credentials[0].value };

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
          const response = await signIn(page, request, issuer, client, fields, redirect);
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
          await page.goto(authorization.url.href);
          const code = await submitForm(page, request, '#kc-form-login', fields, authorization);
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
          await page.goto(authorization.url.href);
          const code = await submitForm(page, request, '#kc-form-login', fields, authorization);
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
      const login = await signIn(page, request, issuer, webClient, fields);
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
          const login = await signIn(page, request, issuer, client, fields);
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

  test(`${realmName} rejects the other realm's identity at its own portal`, () =>
    withBrowser(async (page, request) => {
      const otherRealm = readRealm(fixtureDirectory, realmNames[1 - index]);
      const otherUser = otherRealm.users.find(({ username }) => username === `oidc-test-${otherRealm.realm}`);
      assert.ok(otherUser?.email.endsWith('@example.invalid'), 'Expected a generated fixture identity');
      const authorization = authorizationRequest(issuer, webClient);
      await page.goto(authorization.url.href);
      const response = await postForm(page, request, '#kc-form-login', {
        username: otherUser.username, password: otherUser.credentials[0].value,
      }, authorization);
      assert.equal(response.status(), 200, 'Expected the login form to be shown again');
      assert.ok(!response.headers().location && (await response.text()).includes('Invalid username or password.'),
        'The other realm identity must not receive an authorization redirect');
    }));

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
}
