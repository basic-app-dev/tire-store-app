const { randomBytes } = require('node:crypto');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');

const {
  buildRealmImports, readRealm, writeRealmImports,
} = require('../render-oidc-realms.cjs');
const redirects = require('./oidc-clients.json');

const runPathPattern = /^\/oidc-b2-[0-9a-f]{32}$/;
const randomCredential = () => randomBytes(32).toString('hex');

function buildRuntimeRealms() {
  const realms = buildRealmImports('disposable', redirects, {
    CUSTOMER_WEB_OIDC_CLIENT_SECRET: randomCredential(),
    EMPLOYEE_WEB_OIDC_CLIENT_SECRET: randomCredential(),
  });
  const createUser = (username, extraCredentials = []) => ({
    username,
    email: username + '@example.invalid',
    firstName: 'OIDC',
    lastName: 'Fixture',
    enabled: true,
    emailVerified: true,
    credentials: [{ type: 'password', value: randomCredential(), temporary: false }, ...extraCredentials],
  });

  return realms.map((realm) => {
    const username = 'oidc-test-' + realm.realm;
    const users = [createUser(username)];
    if (realm.realm === 'carzoneauto-internal') {
      // Separate synthetic users let independent scenarios run without relaxing OTP replay protection.
      users.push(createUser('oidc-test-enrollment-success'));
      for (let index = 0; index < 32; index++) {
        users.push(createUser(`oidc-test-enrolled-${index}`, [{
          type: 'otp',
          userLabel: 'Disposable authenticator',
          secretData: JSON.stringify({ value: randomCredential() }),
          credentialData: JSON.stringify({
            subType: 'totp', digits: 6, counter: 0, period: 30, algorithm: 'HmacSHA1',
          }),
        }]));
      }
    }
    return { ...realm, users };
  });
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
      metadata.token_endpoint !== `${protocol}/token` || metadata.jwks_uri !== `${protocol}/certs` ||
      metadata.end_session_endpoint !== `${protocol}/logout`) {
    throw new Error('Discovery did not identify the intended disposable Keycloak run');
  }
  return metadata;
}

if (require.main === module) {
  try {
    const [directory] = process.argv.slice(2);
    if (!directory || process.argv.length !== 3) {
      throw new Error('Expected a new disposable directory');
    }
    const realms = buildRuntimeRealms();
    const httpRelativePath = createRuntimePath();
    writeRealmImports(directory, realms, { httpRelativePath });
    process.stdout.write(httpRelativePath + '\n');
  } catch {
    process.stderr.write('Fixture preparation failed. Use a new output child beneath a private temporary directory.\n');
    process.exitCode = 1;
  }
}

module.exports = { buildRuntimeRealms, createRuntimePath, readRealm, readRuntimePath, verifyRuntimeDiscovery };
