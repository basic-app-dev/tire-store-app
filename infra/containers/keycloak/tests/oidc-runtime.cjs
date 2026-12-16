const assert = require('node:assert/strict');
const { createHash, createPublicKey, randomBytes, verify } = require('node:crypto');
const { createRequire } = require('node:module');
const { join } = require('node:path');
const { before, test } = require('node:test');

const { readRealm, readRuntimePath, verifyRuntimeDiscovery } = require('./prepare-runtime-realms.cjs');
const fixtures = require('./oidc-clients.json');

const origin = process.env.KEYCLOAK_TEST_ORIGIN ?? '';
const fixtureDirectory = process.env.KEYCLOAK_TEST_REALMS;
assert.ok(/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(origin),
  'Set KEYCLOAK_TEST_ORIGIN to the disposable Keycloak IPv4 loopback origin');
assert.ok(fixtureDirectory, 'Set KEYCLOAK_TEST_REALMS to the disposable fixture directory');
const httpRelativePath = readRuntimePath(fixtureDirectory);

const requireFromWeb = createRequire(join(__dirname, '../../../../apps/customer-web/package.json'));
const { chromium } = requireFromWeb('@playwright/test');

const realmNames = Object.keys(fixtures);
const issuers = Object.fromEntries(realmNames.map((realm) =>
  [realm, `${origin}${httpRelativePath}/realms/${realm}`]));

before(async () => {
  await Promise.all(Object.values(issuers).map((issuer) => verifyRuntimeDiscovery(issuer)));
});

function authorizationRequest(issuer, client) {
  const verifier = randomBytes(32).toString('base64url');
  const state = randomBytes(24).toString('base64url');
  const redirect = client.redirectUris[0];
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

async function submitForm(page, request, selector, fields, authorization) {
  const form = page.locator(selector);
  assert.equal(await form.count(), 1, `Expected ${selector} on the Keycloak page`);
  const action = new URL(await form.getAttribute('action'), page.url());
  const loginPath = `${new URL(authorization.issuer).pathname}/login-actions/`;
  assert.ok(action.origin === origin && action.pathname.startsWith(loginPath),
    'Form action must use the intended disposable realm');
  const reply = await request.post(action.href, { form: fields, maxRedirects: 0 });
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

function redeemCode(issuer, client, authorization, code, proof) {
  return requestTokens(issuer, client, {
    grant_type: 'authorization_code', redirect_uri: authorization.redirect, code,
    code_verifier: proof.verifier ?? authorization.verifier,
  }, proof.authenticateClient);
}

async function signIn(page, request, issuer, client, fields) {
  const authorization = authorizationRequest(issuer, client);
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

  const clients = fixtures[realmName].map((fixture) => {
    const client = runtimeRealm.clients.find(({ clientId }) => clientId === fixture.clientId);
    assert.ok(client && client.redirectUris[0] === fixture.redirectUris[0], 'Expected a generated client');
    return client;
  });
  const webClient = clients.find(({ publicClient }) => !publicClient);

  for (const client of clients) {
    test(`${client.clientId} issues a signed, classified access token`, () =>
      withBrowser(async (page, request) => {
        const response = await signIn(page, request, issuer, client, fields);
        await verifyAccessToken(response, issuer, client.clientId, accountType);
      }));

    test(`${client.clientId} enforces ${client.publicClient ? 'PKCE' : 'client authentication'}`, () =>
      withBrowser(async (page, request) => {
        const authorization = authorizationRequest(issuer, client);
        if (client.publicClient) {
          const noChallenge = new URL(authorization.url);
          noChallenge.searchParams.delete('code_challenge');
          noChallenge.searchParams.delete('code_challenge_method');
          const rejection = await request.get(noChallenge.href, { maxRedirects: 0 });
          const location = rejection.headers().location;
          assert.ok(location && new URL(location).searchParams.get('error') === 'invalid_request',
            'Expected Keycloak to reject a mobile request without a PKCE challenge');
        }
        await page.goto(authorization.url.href);
        const code = await submitForm(page, request, '#kc-form-login', fields, authorization);
        const response = await redeemCode(issuer, client, authorization, code, {
          authenticateClient: false,
          verifier: client.publicClient ? randomBytes(32).toString('base64url') : undefined,
        });
        const { error } = await response.json();
        const denial = client.publicClient ? [400, 'invalid_grant'] : [401, 'unauthorized_client'];
        assert.ok(response.status === denial[0] && error === denial[1],
          'Expected the token endpoint to reject missing or incorrect client proof');
      }));

    test(`${client.clientId} is unavailable in the other realm`, async () => {
      const { url } = authorizationRequest(otherIssuer, client);
      const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
      assert.equal(response.status, 400, 'The other realm must reject this client');
      assert.ok(!response.headers.has('location'), 'Unrecognized clients must not receive a redirect');
    });

    test(`${client.clientId} rejects unregistered callback paths`, async () => {
      const { url, redirect } = authorizationRequest(issuer, client);
      url.searchParams.set('redirect_uri', `${redirect}-unregistered`);
      const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(10000) });
      assert.equal(response.status, 400, 'Expected the altered path to be rejected');
      assert.ok(!response.headers.has('location'), 'An unregistered callback must not receive a redirect');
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

  test(`${realmName} TIRE-238 omits offline access and rejects it for both fixture clients`, async () => {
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

  test(`${realmName} TIRE-238 accepts the synthetic post-logout URL`, () =>
    withBrowser(async (page, request) => {
      const login = await signIn(page, request, issuer, webClient, fields);
      const { id_token: idToken } = await verifyAccessToken(login, issuer, webClient.clientId, accountType);
      assert.ok(typeof idToken === 'string' && idToken.length > 0, 'Expected a synthetic ID token');

      const { end_session_endpoint: endpoint } = await verifyRuntimeDiscovery(issuer);
      assert.ok(endpoint === `${issuer}/protocol/openid-connect/logout`, 'Unexpected logout endpoint');
      const state = randomBytes(24).toString('base64url');
      const redirect = webClient.attributes['post.logout.redirect.uris'];
      const logout = new URL(endpoint);
      logout.search = new URLSearchParams({ id_token_hint: idToken, post_logout_redirect_uri: redirect, state });
      const response = await request.get(logout.href, { maxRedirects: 0 });
      const expected = new URL(redirect);
      expected.searchParams.set('state', state);
      assert.ok(response.status() === 302 && response.headers().location === expected.href,
        'Expected Keycloak to return the synthetic logout redirect and state');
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
      const code = await submitForm(page, request, '#kc-register-form', {
        username, password, 'password-confirm': password,
        firstName: 'Synthetic', lastName: 'Customer', email: `${username}@example.invalid`,
      }, authorization);
      const response = await redeemCode(issuer, client, authorization, code, { authenticateClient: true });
      await verifyAccessToken(response, issuer, client.clientId, accountType);
    }));
}
