const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const { isIP } = require('node:net');
const { tmpdir } = require('node:os');
const { basename, dirname, isAbsolute, join, relative, resolve, sep } = require('node:path');

const registrations = require('./oidc-client-registrations.json');

const webSecretNames = {
  'customer-web': 'CUSTOMER_WEB_OIDC_CLIENT_SECRET',
  'employee-web': 'EMPLOYEE_WEB_OIDC_CLIENT_SECRET',
};

const uriFields = ['redirectUris', 'postLogoutRedirectUris'];
const logoutSeparator = '##';
const loopbackHosts = new Set(['localhost', '127.0.0.1', '[::1]']);
const reservedDomain = /(?:^|\.)(?:localhost|local|test|example|invalid|example\.com|example\.net|example\.org)$/;
const dnsLabel = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
class OidcConfigurationError extends Error {}

const callbackPath = /^(?:\/[a-zA-Z0-9._~-]+)*\/?$/;
const reservedSchemeLabels = new Set(['invalid', 'test', 'example', 'localhost', 'local']);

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
  return JSON.parse(fs.readFileSync(join(directory, name + '-realm.json'), 'utf8'));
}

function readSourceRealm(name) {
  return readRealm(__dirname, name);
}

function hasExactlyKeys(value, keys) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).length === keys.length && keys.every((key) => Object.hasOwn(value, key));
}

function validRedirect(uri, client, environment) {
  // Paths use literal unreserved characters. Queries, fragments and encoding are excluded.
  if (typeof uri !== 'string' || /[^a-zA-Z0-9.:/_~\[\]-]/.test(uri)) return false;
  let url;
  try {
    url = new URL(uri);
  } catch {
    return false;
  }
  const { protocol, hostname, host, pathname } = url;
  if (url.href !== uri || !pathname.startsWith('/') || !callbackPath.test(pathname) ||
      pathname.split('/').some((segment) => segment === '.' || segment === '..')) return false;

  if (environment === 'disposable') {
    return client.publicClient
      ? uri === 'invalid.example.' + client.clientId + ':' + pathname
      : uri === 'https://' + client.clientId + '.example.invalid' + pathname;
  }

  if (protocol === 'http:' || protocol === 'https:') {
    if (uri !== protocol + '//' + host + pathname || url.port === '0') return false;
    if (loopbackHosts.has(hostname)) return environment === 'development' && !client.publicClient;
    const labels = hostname.split('.');
    return protocol === 'https:' && !isIP(hostname) && !reservedDomain.test(hostname) &&
      labels.length > 1 && labels.every((label) => dnsLabel.test(label));
  }

  if (!client.publicClient) return false;
  if (environment === 'development' && protocol === 'tirestore-' + client.clientId.split('-')[0] + ':') {
    return uri === protocol + pathname || uri === protocol + '//auth' + pathname;
  }
  const labels = protocol.slice(0, -1).split('.');
  return uri === protocol + pathname && /^[a-z]/.test(protocol) && labels.length >= 3 &&
    labels.every((label) => dnsLabel.test(label) && !reservedSchemeLabels.has(label));
}

function buildRealmImports(environment, redirects, env) {
  if (!['development', 'production', 'disposable'].includes(environment)) {
    throw new OidcConfigurationError('Select an explicit OIDC environment');
  }
  const allClients = Object.values(registrations).flat();
  if (!hasExactlyKeys(redirects, allClients.map(({ clientId }) => clientId))) {
    throw new OidcConfigurationError('Provide redirect configuration for exactly the four OIDC clients');
  }

  const webSecrets = Object.fromEntries(Object.entries(webSecretNames).map(([clientId, variable]) => {
    const value = env[variable];
    if (typeof value !== 'string' || value.length < 32 || /[^A-Za-z0-9._~-]/.test(value)) {
      throw new OidcConfigurationError(variable + ' must be a server-side credential of at least 32 URL-safe characters');
    }
    return [clientId, value];
  }));
  if (new Set(Object.values(webSecrets)).size !== Object.keys(webSecretNames).length) {
    throw new OidcConfigurationError('The web clients require independent credentials');
  }

  return Object.entries(registrations).map(([name, clients]) => {
    const realm = readSourceRealm(name);
    if (realm.realm !== name || realm.users?.length || realm.clients?.some(({ secret }) => secret !== undefined)) {
      throw new OidcConfigurationError('Expected an identity- and credential-free source realm');
    }
    const configuredClients = clients.map((definition) => {
      const { clientId } = definition;
      if (realm.clients?.some((client) => client.clientId === clientId)) {
        throw new OidcConfigurationError('The source realm already defines a managed OIDC client');
      }
      const config = redirects[clientId];
      if (!hasExactlyKeys(config, uriFields)) {
        throw new OidcConfigurationError(clientId + ' must supply only redirectUris and postLogoutRedirectUris');
      }
      for (const field of uriFields) {
        const values = config[field];
        if (!Array.isArray(values) || values.length === 0 || new Set(values).size !== values.length ||
            !values.every((value) => validRedirect(value, definition, environment))) {
          throw new OidcConfigurationError(clientId + ' requires an exact, environment-appropriate ' + field + ' allowlist');
        }
      }
      return {
        ...structuredClone(definition),
        ...(definition.publicClient ? {} : { secret: webSecrets[clientId] }),
        redirectUris: [...config.redirectUris],
        attributes: {
          ...definition.attributes,
          'post.logout.redirect.uris': config.postLogoutRedirectUris.join(logoutSeparator),
        },
      };
    });
    return {
      ...realm,
      clientScopes: realm.clientScopes.some(({ name }) => name === 'basic')
        ? realm.clientScopes : [...realm.clientScopes, structuredClone(basicScope)],
      clients: [...(realm.clients ?? []), ...configuredClients],
    };
  });
}

function verifyWindowsDirectory(parent) {
  const aclCheck = [
    "$ErrorActionPreference = 'Stop'",
    '$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User',
    '$acl = Get-Acl -LiteralPath $env:OIDC_PRIVATE_PARENT',
    '$rules = @($acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]))',
    'if (!$acl.AreAccessRulesProtected -or $acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -ne $sid.Value -or',
    '    $rules.Count -ne 1 -or $rules[0].IdentityReference.Value -ne $sid.Value -or',
    '    $rules[0].AccessControlType -ne "Allow" -or $rules[0].InheritanceFlags -ne "ContainerInherit,ObjectInherit" -or',
    '    $rules[0].PropagationFlags -ne "None") { exit 1 }',
  ].join('\n');
  try {
    execFileSync(join(process.env.SystemRoot, 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe'),
      ['-NoProfile', '-NonInteractive', '-Command', aclCheck], {
        env: { SystemRoot: process.env.SystemRoot, OIDC_PRIVATE_PARENT: parent },
        stdio: 'ignore',
        windowsHide: true,
      });
  } catch {
    throw new OidcConfigurationError('Use an inheritance-protected NTFS parent owned by and accessible only to the current user');
  }
}

function privateOutputPath(directory) {
  const absolute = resolve(directory);
  const name = basename(absolute);
  if (!/^[a-z0-9]/i.test(name) || /[^a-z0-9_-]/i.test(name) ||
      (process.platform === 'win32' && /^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])$/i.test(name))) {
    throw new OidcConfigurationError('Use a simple output directory name with letters, digits, hyphens or underscores');
  }
  const parent = fs.realpathSync(dirname(absolute));
  const location = relative(fs.realpathSync(tmpdir()), parent);
  if (!location || isAbsolute(location) || location.split(sep)[0] === '..') {
    throw new OidcConfigurationError('Use a dedicated private directory beneath the system temporary directory');
  }
  for (let ancestor = parent; ; ancestor = dirname(ancestor)) {
    if (fs.existsSync(join(ancestor, '.git'))) {
      throw new OidcConfigurationError('Realm imports must stay outside Git repositories and worktrees');
    }
    if (dirname(ancestor) === ancestor) break;
  }
  if (process.platform === 'win32') {
    verifyWindowsDirectory(parent);
  } else {
    const { mode, uid } = fs.statSync(parent);
    if (uid !== process.getuid() || (mode & 0o7777) !== 0o700) {
      throw new OidcConfigurationError('The output parent must be owned by the current user and private (mode 0700)');
    }
  }
  return join(parent, name);
}

function writeRealmImports(directory, realms, run) {
  const files = realms.map((realm) => [realm.realm + '-realm.json', JSON.stringify(realm, null, 2)]);
  if (run) files.push(['run.json', JSON.stringify(run)]);
  const output = privateOutputPath(directory);
  const parent = dirname(output);
  const lock = join(parent, '.oidc-lock-' + basename(output).toLowerCase());
  // All renderer invocations sharing this private parent honor the same per-destination lock.
  fs.mkdirSync(lock, { mode: 0o700 });
  let staging;
  const requireAbsentDestination = () => {
    // Unlike existsSync, lstat detects dangling links at the destination.
    if (fs.lstatSync(output, { throwIfNoEntry: false })) {
      throw new OidcConfigurationError('The output destination already exists');
    }
  };
  try {
    requireAbsentDestination();
    staging = fs.mkdtempSync(join(parent, '.oidc-stage-'));
    for (const [name, contents] of files) {
      fs.writeFileSync(join(staging, name), contents, { flag: 'wx', mode: 0o600 });
    }
    requireAbsentDestination();
    fs.renameSync(staging, output);
    staging = undefined;
  } finally {
    try {
      if (staging) fs.rmSync(staging, { recursive: true, force: true });
    } finally {
      fs.rmdirSync(lock);
    }
  }
}

function renderFromEnvironment(environment, inputFile, directory) {
  if (!['development', 'production'].includes(environment) || !inputFile || !directory) {
    throw new OidcConfigurationError('Usage: node render-oidc-realms.cjs <development|production> <redirect JSON> <new private output child>');
  }
  let redirects;
  try {
    redirects = JSON.parse(fs.readFileSync(inputFile, 'utf8'));
  } catch {
    throw new OidcConfigurationError('Unable to read the OIDC redirect JSON');
  }
  const realms = buildRealmImports(environment, redirects, process.env);
  writeRealmImports(directory, realms);
}

if (require.main === module) {
  try {
    if (process.argv.length !== 5) {
      throw new OidcConfigurationError('Expected an environment, redirect JSON path and new private output child');
    }
    renderFromEnvironment(...process.argv.slice(2));
  } catch (error) {
    // Filesystem and parser errors can contain operator-supplied data.
    process.stderr.write('OIDC render failed: ' + (error instanceof OidcConfigurationError ? error.message : 'unable to prepare realm imports') + '\n');
    process.exitCode = 1;
  }
}

module.exports = { buildRealmImports, privateOutputPath, readRealm, readSourceRealm, writeRealmImports };
