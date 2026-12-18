const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const fs = require('node:fs');
const { existsSync, readFileSync } = fs;
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { test } = require('node:test');

const registrations = require('../oidc-client-registrations.json');
const redirects = require('./oidc-clients.json');
const {
  buildRealmImports, privateOutputPath, readSourceRealm, writeRealmImports,
} = require('../render-oidc-realms.cjs');
const {
  buildRuntimeRealms, createRuntimePath, verifyRuntimeDiscovery,
} = require('./prepare-runtime-realms.cjs');

const webSecrets = {
  CUSTOMER_WEB_OIDC_CLIENT_SECRET: randomBytes(32).toString('hex'),
  EMPLOYEE_WEB_OIDC_CLIENT_SECRET: randomBytes(32).toString('hex'),
};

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

test('the registration manifest covers exactly the two approved realms', () => {
  assert.deepEqual(Object.keys(registrations).sort(), Object.keys(contracts).sort());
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

  test(name + ' renders the shared registration definitions while preserving source realm policy', () => {
    const source = readSourceRealm(name);
    const { clients, clientScopes, ...settings } = buildRealmImports('disposable', redirects, webSecrets)
      .find(({ realm }) => realm === name);
    const { clients: existingClients = [], clientScopes: existingScopes, ...sourceSettings } = source;
    assert.deepEqual(settings, sourceSettings);
    assert.equal(settings.users, undefined);
    assert.deepEqual(clientScopes.slice(0, existingScopes.length), existingScopes);
    const basic = clientScopes.filter(({ name }) => name === 'basic');
    assert.equal(basic.length, 1);
    assert.deepEqual(basic[0].protocolMappers.map(({ name }) => name).sort(), ['auth_time', 'sub']);
    assert.ok(basic[0].protocolMappers.every(({ config }) => config['access.token.claim'] === 'true'));
    assert.ok(!settings.defaultDefaultClientScopes?.includes('basic'));
    assert.deepEqual(clients.slice(0, existingClients.length), existingClients);
    assert.deepEqual(clients.slice(existingClients.length).map(({ clientId }) => clientId).sort(),
      Object.keys(contract.clients).sort());
  });

  for (const [clientId, [idle, max]] of Object.entries(contract.clients)) {
    test(clientId + ' manifest and rendered client enforce the registration contract', () => {
      const manifestClient = registrations[name].find((client) => client.clientId === clientId);
      const client = buildRealmImports('disposable', redirects, webSecrets)
        .find(({ realm }) => realm === name).clients.find((client) => client.clientId === clientId);
      const mobile = clientId.endsWith('-mobile');
      assert.equal(client.protocol, 'openid-connect');
      assert.equal(client.enabled, true);
      assert.equal(client.publicClient, mobile);
      assert.equal(client.clientAuthenticatorType, mobile ? undefined : 'client-secret');
      assert.ok(!Object.hasOwn(manifestClient, 'secret'));
      assert.ok(!Object.hasOwn(manifestClient, 'redirectUris'));
      assert.ok(!Object.hasOwn(manifestClient.attributes, 'post.logout.redirect.uris'));
      assert.equal(client.standardFlowEnabled, true);
      for (const flag of ['implicitFlowEnabled', 'directAccessGrantsEnabled',
        'serviceAccountsEnabled', 'fullScopeAllowed']) {
        assert.equal(client[flag], false, flag);
      }
      assert.deepEqual(client.webOrigins, []);
      assert.deepEqual(client.defaultClientScopes, ['basic', 'carzoneauto-end-user']);
      assert.deepEqual(client.optionalClientScopes, []);
      assert.deepEqual(client.redirectUris, redirects[clientId].redirectUris);
      assert.equal(client.attributes['post.logout.redirect.uris'],
        redirects[clientId].postLogoutRedirectUris.join('##'));
      assert.equal(client.attributes['pkce.code.challenge.method'], 'S256');
      assert.equal(client.attributes['client.session.idle.timeout'], idle);
      assert.equal(client.attributes['client.session.max.lifespan'], max);
      const secretName = clientId === 'customer-web' ? 'CUSTOMER_WEB_OIDC_CLIENT_SECRET' : 'EMPLOYEE_WEB_OIDC_CLIENT_SECRET';
      assert.ok(mobile ? !Object.hasOwn(client, 'secret') : client.secret === webSecrets[secretName]);
    });
  }
}

test('only the internal realm binds a required password and OTP browser flow', () => {
  const [external, internal] = buildRealmImports('disposable', redirects, webSecrets);
  assert.equal(external.browserFlow, undefined);
  assert.ok(!external.authenticationFlows?.some(({ alias }) => alias === 'employee-browser-mfa'));
  assert.equal(internal.browserFlow, 'employee-browser-mfa');
  const [flow] = internal.authenticationFlows;
  assert.equal(internal.authenticationFlows.length, 1);
  assert.equal(flow.alias, internal.browserFlow);
  assert.equal(flow.providerId, 'basic-flow');
  assert.equal(flow.topLevel, true);
  assert.equal(flow.builtIn, false);
  assert.deepEqual(flow.authenticationExecutions, [
    { authenticator: 'auth-username-password-form', authenticatorFlow: false, requirement: 'REQUIRED', priority: 10 },
    { authenticator: 'auth-otp-form', authenticatorFlow: false, requirement: 'REQUIRED', priority: 20 },
  ]);
  assert.ok(internal.clients.every((client) => !client.authenticationFlowBindingOverrides?.browser));
  // Omitting the list preserves Keycloak's native actions, including enrollment and employee onboarding.
  assert.equal(internal.requiredActions, undefined);
  assert.equal(internal.resetPasswordAllowed, false);
});

test('external import retains its employee email guard', () => {
  const realm = readSourceRealm('carzoneauto-external');
  const provider = realm.components['org.keycloak.userprofile.UserProfileProvider'][0];
  const profile = JSON.parse(provider.config['kc.user.profile.config'][0]);
  const email = profile.attributes.find(({ name }) => name === 'email');
  assert.equal(provider.providerId, 'declarative-user-profile');
  assert.ok(Object.hasOwn(email.validations, 'employee-email-guard'));
});

test('disposable identities and web credentials are generated independently per client and run', () => {
  const secrets = [];
  for (let run = 0; run < 2; run++) {
    for (const realm of buildRuntimeRealms()) {
      const employees = realm.realm === 'carzoneauto-internal';
      const enrolled = realm.users.filter(({ credentials }) => credentials[1]?.type === 'otp');
      const unenrolled = realm.users.filter(({ credentials }) => credentials.length === 1);
      assert.equal(enrolled.length > 0, employees);
      assert.equal(unenrolled.length, employees ? 2 : 1);
      assert.equal(enrolled.length + unenrolled.length, realm.users.length);
      assert.equal(new Set(realm.users.map(({ username }) => username)).size, realm.users.length);
      for (const user of realm.users) {
        assert.ok(user.email.endsWith('@example.invalid'));
        secrets.push(user.credentials[0].value);
      }
      for (const user of enrolled) {
        const otp = user.credentials[1];
        assert.equal(otp.type, 'otp');
        secrets.push(JSON.parse(otp.secretData).value);
      }
      secrets.push(realm.clients.find(({ clientId }) => clientId.endsWith('-web')).secret);
    }
  }
  assert.ok(secrets.every((secret) => typeof secret === 'string' && secret.length === 64));
  assert.equal(new Set(secrets).size, secrets.length);
});

// These public hostnames exercise URI syntax in memory. No request is sent to them.
function httpsInputs() {
  return Object.fromEntries(Object.keys(redirects).map((id) => [id, {
    redirectUris: ['https://www.iana.org/' + id + '/callback'],
    postLogoutRedirectUris: ['https://www.iana.org/' + id + '/signed-out'],
  }]));
}

test('an explicit production profile preserves exact HTTPS and private-use URIs', () => {
  const inputs = httpsInputs();
  inputs['employee-mobile'].redirectUris.push('org.iana.auth:/employee/callback');
  inputs['employee-mobile'].postLogoutRedirectUris.push('org.iana.auth:/employee/signed-out');
  const [external, internal] = buildRealmImports('production', inputs, webSecrets);
  const web = external.clients.find(({ clientId }) => clientId === 'customer-web');
  const mobile = internal.clients.find(({ clientId }) => clientId === 'employee-mobile');
  assert.deepEqual(web.redirectUris, inputs['customer-web'].redirectUris);
  assert.deepEqual(mobile.redirectUris, inputs['employee-mobile'].redirectUris);
  assert.equal(mobile.attributes['post.logout.redirect.uris'],
    inputs['employee-mobile'].postLogoutRedirectUris.join('##'));
});

test('development permits exact web loopback and the app-specific Expo scheme', () => {
  const inputs = httpsInputs();
  inputs['customer-web'].redirectUris = ['http://localhost:3000/api/auth/callback'];
  inputs['employee-mobile'].redirectUris = ['tirestore-employee://auth/callback'];
  const [external, internal] = buildRealmImports('development', inputs, webSecrets);
  assert.ok(external.clients.find(({ clientId }) => clientId === 'customer-web')
    .redirectUris.includes(inputs['customer-web'].redirectUris[0]));
  assert.ok(internal.clients.find(({ clientId }) => clientId === 'employee-mobile')
    .redirectUris.includes(inputs['employee-mobile'].redirectUris[0]));
});

test('a missing profile, client or allowlist fails closed', () => {
  assert.throws(() => buildRealmImports(undefined, redirects, webSecrets), /explicit OIDC environment/);
  const missingClient = structuredClone(redirects);
  delete missingClient['employee-mobile'];
  assert.throws(() => buildRealmImports('disposable', missingClient, webSecrets), /exactly the four/);
  const missingLogout = structuredClone(redirects);
  delete missingLogout['employee-mobile'].postLogoutRedirectUris;
  assert.throws(() => buildRealmImports('disposable', missingLogout, webSecrets), /must supply only/);
  missingLogout['employee-mobile'].postLogoutRedirectUris = [];
  assert.throws(() => buildRealmImports('disposable', missingLogout, webSecrets), /postLogoutRedirectUris allowlist/);
  missingLogout['employee-mobile'].secret = webSecrets.EMPLOYEE_WEB_OIDC_CLIENT_SECRET;
  assert.throws(() => buildRealmImports('disposable', missingLogout, webSecrets), /must supply only/);
});

test('both URI lists reject ambiguous, noncanonical and malformed destinations for every client', () => {
  const invalidPaths = [
    '/cb*', '/cb%2A', '/cb%252a', '/cb%23', '/cb%0d', '/cb%7F', '/cb%2Frest', '/cb%5c',
    '/cb%41', '/cb%XX', '/cb%00', '/cb|test', '/cb[1]', '/cb\\test', '/café', '//cb', '/old/../cb',
    '/cb?state=demo', '/cb?%63ode=demo', '/cb?foo=bar', '/cb?', '/cb#fragment', '/cb\n',
  ];
  for (const field of ['redirectUris', 'postLogoutRedirectUris']) {
    for (const id of Object.keys(redirects)) {
      const inputs = httpsInputs();
      const bases = id.endsWith('-mobile') ? ['https://www.iana.org', 'org.iana.auth:'] : ['https://www.iana.org'];
      const invalidUris = ['*', '+', '/callback', 'https://user@www.iana.org/callback',
        ' https://www.iana.org/callback', ...bases.flatMap((base) => invalidPaths.map((path) => base + path))];
      for (const uri of invalidUris) {
        inputs[id][field] = [uri];
        assert.throws(() => buildRealmImports('production', inputs, webSecrets), /environment-appropriate/,
          `${id} ${field} must reject the synthetic URI ${JSON.stringify(uri)}`);
      }
      const valid = httpsInputs()[id][field][0];
      inputs[id][field] = [valid, valid];
      assert.throws(() => buildRealmImports('production', inputs, webSecrets), /environment-appropriate/);
    }
  }
});

test('production denies development and reserved destinations across the client types', () => {
  assert.throws(() => buildRealmImports('production', redirects, webSecrets), /environment-appropriate/);
  for (const [clientId, uri] of [
    ['customer-web', 'http://www.iana.org/callback'],
    ['customer-web', 'http://localhost:3000/callback'],
    ['employee-web', 'https://127.0.0.1/callback'],
    ['employee-web', 'org.iana.auth:/callback'],
    ['customer-mobile', 'tirestore-customer://auth/callback'],
    ['employee-mobile', 'com.example.employee:/callback'],
    ['employee-mobile', 'exp://127.0.0.1:8082/callback'],
    ...['org.iana.auth://localhost/cb', 'org.iana.auth://host:123/cb', 'org.iana.auth://user@host/cb',
      'org.iana.auth:///cb', 'org.-.auth:/cb', 'org.iana-.auth:/cb', 'org.iana:/cb',
      'javascript:/cb', 'file:///cb', 'data:/cb'].flatMap((uri) =>
      ['customer-mobile', 'employee-mobile'].map((id) => [id, uri])),
  ]) {
    for (const field of ['redirectUris', 'postLogoutRedirectUris']) {
      const inputs = httpsInputs();
      inputs[clientId][field] = [uri];
      assert.throws(() => buildRealmImports('production', inputs, webSecrets), /environment-appropriate/);
    }
  }
});

test('approved URI forms round-trip unchanged for each profile, client and URI list', () => {
  const cases = [
    ['production', 'customer-web', 'https://www.iana.org/a/b-c_1/~done.html'],
    ['production', 'employee-web', 'https://www.iana.org:8443/'],
    ['production', 'customer-mobile', 'org.iana.customer:/auth/callback'],
    ['production', 'employee-mobile', 'https://www.iana.org/auth/callback/'],
    ['development', 'customer-web', 'http://localhost:3000/callback'],
    ['development', 'employee-web', 'http://[::1]:3001/callback'],
    ['development', 'customer-mobile', 'tirestore-customer:/callback'],
    ['development', 'employee-mobile', 'tirestore-employee://auth/callback'],
  ];
  for (const [profile, id, uri] of cases) {
    for (const field of ['redirectUris', 'postLogoutRedirectUris']) {
      const inputs = httpsInputs();
      inputs[id][field] = [uri];
      const client = buildRealmImports(profile, inputs, webSecrets)
        .flatMap(({ clients }) => clients).find(({ clientId }) => clientId === id);
      assert.deepEqual(client.redirectUris, inputs[id].redirectUris);
      assert.equal(client.attributes['post.logout.redirect.uris'], inputs[id].postLogoutRedirectUris[0]);
    }
  }
});

test('missing, malformed or shared web credentials fail without echoing their values', () => {
  const variable = 'EMPLOYEE_WEB_OIDC_CLIENT_SECRET';
  assert.throws(() => buildRealmImports('disposable', redirects, {
    CUSTOMER_WEB_OIDC_CLIENT_SECRET: webSecrets.CUSTOMER_WEB_OIDC_CLIENT_SECRET,
  }), /EMPLOYEE_WEB_OIDC_CLIENT_SECRET/);
  const unsafe = 'synthetic-token-containing-invalid-characters!';
  assert.throws(() => buildRealmImports('disposable', redirects, { ...webSecrets, [variable]: unsafe }),
    (error) => error.message.includes(variable) && !error.message.includes(unsafe));
  assert.throws(() => buildRealmImports('disposable', redirects, {
    ...webSecrets, [variable]: webSecrets[variable] + '\n',
  }), /at least 32 URL-safe characters/);
  assert.throws(() => buildRealmImports('disposable', redirects, {
    ...webSecrets, [variable]: webSecrets.CUSTOMER_WEB_OIDC_CLIENT_SECRET,
  }), /require independent credentials/);
});

test('CLI validation of the complete input precedes output and keeps credentials out of diagnostics', () => {
  const output = join(tmpdir(), 'oidc-invalid-' + randomBytes(16).toString('hex'));
  const child = spawnSync(process.execPath, [
    join(__dirname, '../render-oidc-realms.cjs'), 'production',
    join(__dirname, 'oidc-clients.json'), output,
  ], { env: { ...webSecrets }, encoding: 'utf8', windowsHide: true });
  assert.equal(child.status, 1);
  assert.equal(child.stdout, '');
  assert.match(child.stderr, /customer-web requires an exact, environment-appropriate redirectUris/);
  assert.ok(Object.values(webSecrets).every((secret) => !child.stderr.includes(secret)));
  assert.ok(!existsSync(output));
});

test('the Compose import mounts the source realms only', () => {
  const compose = readFileSync(join(__dirname, '../../docker-compose.yml'), 'utf8');
  const imports = compose.split(/\r?\n/).filter((line) => line.includes('/opt/keycloak/data/import'));
  const expected = Object.keys(contracts).map((name) =>
    `- ./keycloak/${name}-realm.json:/opt/keycloak/data/import/${name}-realm.json:ro`);
  assert.deepEqual(imports.map((line) => line.trim()).sort(), expected.sort());
});

test('fixture output requires a private subdirectory of system temporary storage', () => {
  assert.throws(() => privateOutputPath(join(tmpdir(), 'fixture-regression')),
    /private directory beneath the system temporary directory/);
  assert.throws(() => privateOutputPath(join(__dirname, 'fixture-regression')),
    /temporary directory|outside Git repositories/);
});

function createTestParent(t) {
  const parent = fs.mkdtempSync(join(tmpdir(), 'oidc-publication-'));
  t.after(() => fs.rmSync(parent, { recursive: true, force: true }));
  if (process.platform === 'win32') {
    const script = [
      "$ErrorActionPreference = 'Stop'",
      '$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User',
      '$acl = [Security.AccessControl.DirectorySecurity]::new()',
      '$acl.SetAccessRuleProtection($true, $false)',
      '$acl.SetOwner($sid)',
      '$acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid, "FullControl", "ContainerInherit,ObjectInherit", "None", "Allow"))',
      'Set-Acl -LiteralPath $env:OIDC_TEST_PARENT -AclObject $acl',
    ].join('\n');
    const child = spawnSync(join(process.env.SystemRoot, 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe'),
      ['-NoProfile', '-NonInteractive', '-Command', script], {
        env: { SystemRoot: process.env.SystemRoot, OIDC_TEST_PARENT: parent },
        stdio: 'ignore',
        windowsHide: true,
      });
    assert.equal(child.status, 0, 'Could not establish the private publication test directory');
  } else {
    fs.chmodSync(parent, 0o700);
  }
  return parent;
}

test('publication either exposes the entire bundle or leaves the destination untouched', async (t) => {
  const parent = createTestParent(t);
  const output = join(parent, 'realms');
  const files = ['carzoneauto-external-realm.json', 'carzoneauto-internal-realm.json', 'run.json'];
  const run = { httpRelativePath: createRuntimePath() };
  const publish = () => writeRealmImports(output, buildRuntimeRealms(), run);
  const writeFile = fs.writeFileSync;

  await t.test('rejects the last invalid allowlist before creating any output', () => {
    const inputs = httpsInputs();
    inputs['employee-mobile'].postLogoutRedirectUris = ['https://www.iana.org/finish?state=demo'];
    const input = join(parent, 'synthetic-redirects.json');
    writeFile(input, JSON.stringify(inputs), { mode: 0o600 });
    try {
      const child = spawnSync(process.execPath, [join(__dirname, '../render-oidc-realms.cjs'),
        'production', input, output], { env: webSecrets, encoding: 'utf8', windowsHide: true });
      assert.equal(child.status, 1);
      assert.equal(child.stdout, '');
      assert.match(child.stderr, /employee-mobile requires an exact, environment-appropriate postLogoutRedirectUris/);
      assert.ok(Object.values(webSecrets).every((secret) => !child.stderr.includes(secret)));
      assert.deepEqual(fs.readdirSync(parent), ['synthetic-redirects.json']);
    } finally {
      fs.unlinkSync(input);
    }
  });
  for (const basename of files) {
    await t.test('cleans up after a partial write of ' + basename, (t) => {
      t.mock.method(fs, 'writeFileSync', (path, contents, options) => {
        if (!path.endsWith(basename)) return writeFile(path, contents, options);
        writeFile(path, contents.slice(0, 20), options);
        throw new Error('Injected write failure');
      });
      assert.throws(publish, /Injected write failure/);
      assert.deepEqual(fs.readdirSync(parent), []);
    });
  }
  await t.test('cleans up when publishing the staged directory fails', (t) => {
    t.mock.method(fs, 'renameSync', () => {
      throw new Error('Injected rename failure');
    });
    assert.throws(publish, /Injected rename failure/);
    assert.deepEqual(fs.readdirSync(parent), []);
  });
  await t.test('refuses an existing empty destination', () => {
    fs.mkdirSync(output);
    assert.throws(publish, /already exists/);
    assert.deepEqual(fs.readdirSync(parent), ['realms']);
    assert.deepEqual(fs.readdirSync(output), []);
    fs.rmdirSync(output);
  });
  await t.test('preserves a destination that appears during staging', (t) => {
    t.mock.method(fs, 'writeFileSync', (path, contents, options) => {
      if (path.endsWith('run.json')) fs.mkdirSync(output);
      return writeFile(path, contents, options);
    });
    assert.throws(publish, /already exists/);
    assert.deepEqual(fs.readdirSync(parent), ['realms']);
    assert.deepEqual(fs.readdirSync(output), []);
    fs.rmdirSync(output);
  });
  await t.test('serializes competing calls and publishes with private permissions', (t) => {
    let competed = false;
    t.mock.method(fs, 'writeFileSync', (path, contents, options) => {
      if (!competed) {
        competed = true;
        assert.ok(!existsSync(output));
        assert.throws(publish, { code: 'EEXIST' });
      }
      return writeFile(path, contents, options);
    });
    publish();
    assert.ok(competed);
    assert.deepEqual(fs.readdirSync(parent), ['realms']);
    assert.deepEqual(fs.readdirSync(output).sort(), files);
    assert.deepEqual(JSON.parse(readFileSync(join(output, 'run.json'), 'utf8')), run);
    if (process.platform !== 'win32') {
      assert.equal(fs.statSync(output).mode & 0o777, 0o700);
      for (const file of files) assert.equal(fs.statSync(join(output, file)).mode & 0o777, 0o600);
    }
    assert.throws(publish, /already exists/);
    assert.deepEqual(JSON.parse(readFileSync(join(output, 'run.json'), 'utf8')), run);
  });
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
  end_session_endpoint: `${protocol}/logout`,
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
