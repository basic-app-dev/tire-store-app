const { randomBytes } = require('node:crypto');
const { existsSync, mkdirSync, readFileSync, realpathSync, statSync, writeFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { basename, dirname, isAbsolute, join, relative, resolve, sep } = require('node:path');

const clientFixtures = require('./oidc-clients.json');
const runPathPattern = /^\/oidc-b2-[0-9a-f]{32}$/;

// Keycloak 26.8.2 skips built-in scope creation when the import defines client scopes.
const basicScope = {
  name: 'basic',
  protocol: 'openid-connect',
  attributes: { 'include.in.token.scope': 'false', 'display.on.consent.screen': 'false' },
  protocolMappers: [
    {
      name: 'auth_time',
      protocol: 'openid-connect',
      protocolMapper: 'oidc-usersessionmodel-note-mapper',
      config: {
        'user.session.note': 'AUTH_TIME',
        'claim.name': 'auth_time',
        'jsonType.label': 'long',
        'access.token.claim': 'true',
        'id.token.claim': 'true',
        'introspection.token.claim': 'true',
      },
    },
    {
      name: 'sub',
      protocol: 'openid-connect',
      protocolMapper: 'oidc-sub-mapper',
      config: { 'access.token.claim': 'true', 'introspection.token.claim': 'true' },
    },
  ],
};

function readRealm(directory, name) {
  return JSON.parse(readFileSync(join(directory, `${name}-realm.json`), 'utf8'));
}

function readSourceRealm(name) {
  return readRealm(join(__dirname, '..'), name);
}

function buildRuntimeRealm(name) {
  const realm = readSourceRealm(name);
  if (realm.users?.length || realm.clients?.some(({ secret }) => secret !== undefined)) {
    throw new Error(`Expected a credential-free source realm: ${name}`);
  }
  const username = `oidc-test-${name}`;
  const user = {
    username,
    email: `${username}@example.invalid`,
    firstName: 'OIDC',
    lastName: 'Fixture',
    enabled: true,
    emailVerified: true,
    credentials: [{ type: 'password', value: randomBytes(32).toString('hex'), temporary: false }],
  };
  const clients = structuredClone(clientFixtures[name]);
  for (const client of clients) {
    if (realm.clients?.some(({ clientId }) => clientId === client.clientId)) {
      throw new Error(`Fixture client ${client.clientId} already exists in ${name}`);
    }
    if (!client.publicClient) {
      client.secret = randomBytes(32).toString('hex');
    }
  }
  const scopes = realm.clientScopes ?? [];
  return {
    ...realm,
    clientScopes: scopes.some(({ name }) => name === basicScope.name)
      ? scopes : [...scopes, structuredClone(basicScope)],
    clients: [...(realm.clients ?? []), ...clients],
    users: [user],
  };
}

function createRuntimePath() {
  return `/oidc-b2-${randomBytes(16).toString('hex')}`;
}

function readRuntimePath(directory) {
  const { httpRelativePath } = JSON.parse(readFileSync(join(directory, 'run.json'), 'utf8'));
  if (typeof httpRelativePath !== 'string' || !runPathPattern.test(httpRelativePath)) {
    throw new Error('Expected the generated Keycloak fixture run path');
  }
  return httpRelativePath;
}

async function verifyRuntimeDiscovery(issuer, fetchDiscovery = fetch) {
  const response = await fetchDiscovery(`${issuer}/.well-known/openid-configuration`, {
    redirect: 'error',
    signal: AbortSignal.timeout(10000),
  });
  const metadata = response.ok ? await response.json() : null;
  const protocol = `${issuer}/protocol/openid-connect`;
  if (metadata?.issuer !== issuer || metadata.authorization_endpoint !== `${protocol}/auth` ||
      metadata.token_endpoint !== `${protocol}/token` || metadata.jwks_uri !== `${protocol}/certs`) {
    throw new Error('Discovery did not identify the intended disposable Keycloak run');
  }
  return metadata;
}

function fixtureOutputPath(directory) {
  const absolute = resolve(directory);
  const parent = realpathSync(dirname(absolute));
  const output = join(parent, basename(absolute));
  const location = relative(realpathSync(tmpdir()), parent);
  if (!location || isAbsolute(location) || location.split(sep)[0] === '..') {
    throw new Error('Use a dedicated private directory beneath the system temporary directory');
  }
  for (let ancestor = parent; ; ancestor = dirname(ancestor)) {
    if (existsSync(join(ancestor, '.git'))) {
      throw new Error('Fixture imports must stay outside Git repositories and worktrees');
    }
    if (dirname(ancestor) === ancestor) break;
  }
  // Windows callers establish a private inherited NTFS ACL before invoking the generator.
  if (process.platform !== 'win32') {
    const { mode, uid } = statSync(parent);
    if (uid !== process.getuid() || (mode & 0o077) !== 0) {
      throw new Error('The fixture parent must be owned by the current user and private (mode 0700)');
    }
  }
  return output;
}

if (require.main === module) {
  const [directory] = process.argv.slice(2);
  if (!directory || process.argv.length !== 3) {
    throw new Error('Usage: node prepare-runtime-realms.cjs <new disposable directory>');
  }
  const output = fixtureOutputPath(directory);
  const realms = Object.keys(clientFixtures).map(buildRuntimeRealm);
  const httpRelativePath = createRuntimePath();
  mkdirSync(output, { mode: 0o700 });
  for (const realm of realms) {
    writeFileSync(join(output, `${realm.realm}-realm.json`), JSON.stringify(realm, null, 2), {
      flag: 'wx',
      // The parent protects host access while Docker mounts these files for its container UID.
      mode: 0o644,
    });
  }
  writeFileSync(join(output, 'run.json'), JSON.stringify({ httpRelativePath }), { flag: 'wx', mode: 0o600 });
  process.stdout.write(`${httpRelativePath}\n`);
}

module.exports = {
  buildRuntimeRealm, createRuntimePath, fixtureOutputPath, readRealm, readRuntimePath, readSourceRealm,
  verifyRuntimeDiscovery,
};
