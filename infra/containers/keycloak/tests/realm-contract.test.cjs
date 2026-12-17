const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { test } = require('node:test');

const clientFixtures = require('./oidc-clients.json');
const {
  buildRuntimeRealm, createRuntimePath, fixtureOutputPath, readSourceRealm, verifyRuntimeDiscovery,
} = require('./prepare-runtime-realms.cjs');

const contracts = {
  'carzoneauto-external': {
    accountType: 'CUSTOMER',
    registrationAllowed: true,
    sso: [604800, 2592000],
    clients: { 'customer-web': ['604800', '2592000'], 'customer-mobile': [] },
  },
  'carzoneauto-internal': {
    accountType: 'EMPLOYEE',
    registrationAllowed: false,
    sso: [1800, 43200],
    clients: { 'employee-web': ['1800', '43200'], 'employee-mobile': ['1800', '43200'] },
  },
};

test('test registrations cover exactly the two approved realms', () => {
  assert.deepEqual(Object.keys(clientFixtures).sort(), Object.keys(contracts).sort());
});

for (const [name, contract] of Object.entries(contracts)) {
  test(`${name} import preserves realm boundaries and access-token mappers`, () => {
    const realm = readSourceRealm(name);
    assert.equal(realm.realm, name);
    assert.equal(realm.enabled, true);
    assert.equal(realm.registrationAllowed, contract.registrationAllowed);
    assert.equal(realm.bruteForceProtected, true);
    assert.equal(realm.duplicateEmailsAllowed, false);

    const scopes = realm.clientScopes.filter(({ name }) => name === 'carzoneauto-end-user');
    assert.equal(scopes.length, 1);
    const [scope] = scopes;
    assert.equal(scope.protocol, 'openid-connect');
    assert.ok(!realm.defaultDefaultClientScopes?.includes(scope.name));
    assert.ok(!realm.defaultOptionalClientScopes?.includes(scope.name));

    const audiences = scope.protocolMappers.filter(
      ({ protocolMapper }) => protocolMapper === 'oidc-audience-mapper',
    );
    const classifications = scope.protocolMappers.filter(
      ({ config }) => config['claim.name'] === 'account_type',
    );
    assert.equal(audiences.length, 1);
    assert.equal(classifications.length, 1);
    const [audience] = audiences;
    const [classification] = classifications;
    assert.equal(classification.protocolMapper, 'oidc-hardcoded-claim-mapper');
    assert.equal(classification.config['claim.value'], contract.accountType);
    assert.equal(classification.config['jsonType.label'], 'String');
    assert.equal(audience.config['included.custom.audience'], 'carzoneauto-api');
    for (const mapper of [audience, classification]) {
      assert.equal(mapper.config['access.token.claim'], 'true');
      assert.equal(mapper.config['id.token.claim'], 'false');
    }
  });

  test(`${name} declares the TIRE-238 policy in the source realm`, () => {
    const realm = readSourceRealm(name);
    assert.equal(realm.accessTokenLifespan, 300);
    assert.deepEqual([realm.ssoSessionIdleTimeout, realm.ssoSessionMaxLifespan], contract.sso);
    assert.equal(realm.revokeRefreshToken, true);
    assert.equal(realm.refreshTokenMaxReuse, 0);
    assert.ok(Array.isArray(realm.defaultOptionalClientScopes), 'Declare the optional scope allowlist');
    assert.ok(!realm.defaultOptionalClientScopes.includes('offline_access'));
    assert.ok(!realm.defaultDefaultClientScopes?.includes('offline_access'));
    // An explicit, unassigned role and scope suppress Keycloak's import-time offline defaults.
    const offlineRoles = realm.roles?.realm?.filter(({ name }) => name === 'offline_access');
    assert.equal(offlineRoles?.length, 1);
    assert.ok(!realm.defaultRole?.composites?.realm?.includes('offline_access'));
    const offlineScopes = realm.clientScopes.filter(({ name }) => name === 'offline_access');
    assert.equal(offlineScopes.length, 1);
    assert.equal(offlineScopes[0].protocol, 'openid-connect');
    assert.equal(offlineScopes[0].attributes?.['include.in.openid.provider.metadata'], 'false');
    assert.ok(!realm.scopeMappings?.some(({ clientScope }) => clientScope === 'offline_access'));
  });

  test(`${name} adds the fixture clients, user, and basic scope while preserving realm policy`, () => {
    const realm = readSourceRealm(name);
    const { clients, users, clientScopes, ...settings } = buildRuntimeRealm(name);
    const { clients: existingClients = [], users: existingUsers = [], clientScopes: existingScopes,
      ...sourceSettings } = realm;
    assert.deepEqual(settings, sourceSettings);
    assert.deepEqual(clientScopes.slice(0, existingScopes.length), existingScopes);
    const basic = clientScopes.filter(({ name }) => name === 'basic');
    assert.equal(basic.length, 1);
    assert.deepEqual(basic[0].protocolMappers.map(({ name }) => name).sort(), ['auth_time', 'sub']);
    assert.ok(basic[0].protocolMappers.every(({ config }) => config['access.token.claim'] === 'true'));
    assert.deepEqual(clients.slice(0, existingClients.length), existingClients);
    assert.equal(existingUsers.length, 0);
    assert.equal(users.length, 1);
    assert.ok(users[0].email.endsWith('@example.invalid'));
    for (const client of clients.slice(existingClients.length)) {
      assert.ok(client.publicClient ? client.secret === undefined : client.secret?.length >= 32);
    }
  });

  test(`${name} uses the approved client IDs in its fixtures`, () => {
    assert.deepEqual(clientFixtures[name].map(({ clientId }) => clientId).sort(),
      Object.keys(contract.clients).sort());
  });

  for (const client of clientFixtures[name]) {
    const { clientId, attributes } = client;
    test(`${clientId} fixture enforces the client configuration contract`, () => {
      const mobile = clientId.endsWith('-mobile');
      const [idle, max] = contract.clients[clientId];
      assert.equal(client.protocol, 'openid-connect');
      assert.equal(client.enabled, true);
      assert.equal(client.publicClient, mobile);
      assert.equal(client.clientAuthenticatorType, mobile ? undefined : 'client-secret');
      assert.ok(!Object.hasOwn(client, 'secret'));
      assert.equal(client.standardFlowEnabled, true);
      for (const flag of ['implicitFlowEnabled', 'directAccessGrantsEnabled',
        'serviceAccountsEnabled', 'fullScopeAllowed']) {
        assert.equal(client[flag], false, flag);
      }
      assert.deepEqual(client.webOrigins, []);
      assert.deepEqual(client.defaultClientScopes, ['basic', 'carzoneauto-end-user']);
      assert.deepEqual(client.optionalClientScopes, []);
      const origin = mobile ? `invalid.example.${clientId}:` : `https://${clientId}.example.invalid`;
      assert.deepEqual(client.redirectUris, [`${origin}/callback`]);
      assert.equal(attributes['post.logout.redirect.uris'], `${origin}/signed-out`);
      assert.equal(attributes['pkce.code.challenge.method'], mobile ? 'S256' : undefined);
      assert.equal(attributes['client.session.idle.timeout'], idle);
      assert.equal(attributes['client.session.max.lifespan'], max);
    });
  }
}

test('external import retains its employee email guard', () => {
  const realm = readSourceRealm('carzoneauto-external');
  const provider = realm.components['org.keycloak.userprofile.UserProfileProvider'][0];
  const profile = JSON.parse(provider.config['kc.user.profile.config'][0]);
  const email = profile.attributes.find(({ name }) => name === 'email');
  assert.equal(provider.providerId, 'declarative-user-profile');
  assert.ok(Object.hasOwn(email.validations, 'employee-email-guard'));
});

test('fixture web secrets are generated independently for each client and run', () => {
  const secrets = [];
  for (const [name, contract] of Object.entries(contracts)) {
    const webId = Object.keys(contract.clients).find((id) => id.endsWith('-web'));
    const first = buildRuntimeRealm(name).clients.find(({ clientId }) => clientId === webId);
    const second = buildRuntimeRealm(name).clients.find(({ clientId }) => clientId === webId);
    secrets.push(first.secret, second.secret);
  }
  assert.ok(secrets.every((secret) => typeof secret === 'string' && secret.length === 64));
  assert.equal(new Set(secrets).size, secrets.length);
});

test('the Compose import mounts the source realms only', () => {
  const compose = readFileSync(join(__dirname, '../../docker-compose.yml'), 'utf8');
  const imports = compose.split(/\r?\n/).filter((line) => line.includes('/opt/keycloak/data/import'));
  const expected = Object.keys(contracts).map((name) =>
    `- ./keycloak/${name}-realm.json:/opt/keycloak/data/import/${name}-realm.json:ro`);
  assert.deepEqual(imports.map((line) => line.trim()).sort(), expected.sort());
});

test('fixture output requires a private subdirectory of system temporary storage', () => {
  assert.throws(() => fixtureOutputPath(join(tmpdir(), 'fixture-regression')),
    /private directory beneath the system temporary directory/);
  assert.throws(() => fixtureOutputPath(join(__dirname, 'fixture-regression')),
    /temporary directory|outside Git repositories/);
});

test('each fixture run has a unique URL-safe path', () => {
  const first = createRuntimePath();
  const second = createRuntimePath();
  assert.match(first, /^\/oidc-b2-[0-9a-f]{32}$/);
  assert.notEqual(first, second);
});

const issuer = `http://127.0.0.1:18096${createRuntimePath()}/realms/carzoneauto-external`;
const protocol = `${issuer}/protocol/openid-connect`;
const discovery = {
  issuer,
  authorization_endpoint: `${protocol}/auth`,
  token_endpoint: `${protocol}/token`,
  jwks_uri: `${protocol}/certs`,
};

test('fixture discovery checks the run path without sending credentials or following redirects', async () => {
  await verifyRuntimeDiscovery(issuer, async (url, options) => {
    assert.equal(url, `${issuer}/.well-known/openid-configuration`);
    assert.equal(options.redirect, 'error');
    assert.equal(options.headers, undefined);
    assert.equal(options.body, undefined);
    return { ok: true, json: async () => discovery };
  });
});

test('fixture discovery rejects ordinary, stale, and mismatched local endpoints', async () => {
  for (const metadata of [
    { ...discovery, issuer: 'http://127.0.0.1:18096/realms/carzoneauto-external' },
    { ...discovery, issuer: `http://127.0.0.1:18096${createRuntimePath()}/realms/carzoneauto-external` },
    { ...discovery, token_endpoint: 'http://127.0.0.1:18096/other/token' },
  ]) {
    await assert.rejects(verifyRuntimeDiscovery(issuer, async () => ({ ok: true, json: async () => metadata })),
      /did not identify the intended disposable Keycloak run/);
  }
  await assert.rejects(verifyRuntimeDiscovery(issuer, async () => ({ ok: false })),
    /did not identify the intended disposable Keycloak run/);
});
