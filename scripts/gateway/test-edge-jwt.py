#!/usr/bin/env python3
"""TIRE-245 isolated APISIX integration test. Needs Docker and Python cryptography.
Uses ephemeral signing keys and containers; does not modify Keycloak or Kubernetes.
"""
import base64
import importlib.util
import json
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives import hashes

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('render', Path(__file__).with_name('render-edge-jwt.py'))
renderer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(renderer)

def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()

def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode()

keys = {realm: rsa.generate_private_key(public_exponent=65537, key_size=2048)
        for realm in ('customer', 'employee', 'rogue', 'rotated')}
def jwk(key):
    nums = key.public_key().public_numbers()
    return {'kty':'RSA', 'use':'sig', 'alg':'RS256', 'kid':'test-key',
            'n':b64(nums.n.to_bytes((nums.n.bit_length()+7)//8,'big')),
            'e':b64(nums.e.to_bytes((nums.e.bit_length()+7)//8,'big'))}

class Handler(BaseHTTPRequestHandler):
    unavailable = False
    rotated = False
    requests = 0
    def do_GET(self):
        type(self).requests += 1
        realm = self.path.strip('/')
        if self.unavailable or realm not in keys:
            self.send_response(503); self.end_headers(); return
        published = [jwk(keys[realm])]
        if self.rotated:
            new_key = jwk(keys['rotated'])
            new_key['kid'] = 'rotated-key'
            published.append(new_key)
        body = json.dumps({'keys':published}).encode()
        self.send_response(200); self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *args):
        pass

server = ThreadingHTTPServer(('0.0.0.0', 0), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()
policy = json.loads((ROOT/'infra/apisix/edge-jwt-policy.json').read_text())
issuers = list(policy['issuers'])
for issuer, realm in zip(issuers, ('customer','employee')):
    policy['issuers'][issuer]['jwks_uri'] = f'http://host.docker.internal:{server.server_port}/{realm}'
plugin = renderer.render(policy)['spec']['plugins'][0]['config']

def token(realm='customer', changes=None, remove=(), signer=None, alg='RS256', kid='test-key'):
    claims = {'iss':issuers[realm=='employee'], 'aud':'carzoneauto-api',
              'exp':int(time.time())+60, 'iat':int(time.time()), 'typ':'Bearer',
              'credential_type':'EXTERNAL_USER','azp':realm+'-web','sid':'session-test','jti':'token-test'}
    claims.update(changes or {})
    for field in remove: claims.pop(field, None)
    data = b64(json.dumps({'alg':alg,'kid':kid}).encode())+'.'+b64(json.dumps(claims).encode())
    signature = keys[signer or realm].sign(data.encode(), padding.PKCS1v15(), hashes.SHA256())
    return data+'.'+b64(signature)

cid = None
try:
    with tempfile.TemporaryDirectory(prefix='tire245-') as tmp:
        folder = Path(tmp)
        (folder/'config.yaml').write_text('''apisix:
  node_listen: 9080
  enable_admin: false
nginx_config:
  error_log_level: warn
  worker_processes: 1
deployment:
  role: data_plane
  role_data_plane:
    config_provider: yaml
''')
        routes = {'routes':[{'id':'test','uri':'/*','plugins':{
            'serverless-pre-function':plugin,
            'serverless-post-function':{'phase':'access','functions':[
                "return function() return require('apisix.core').response.exit(200, 'passed-edge') end"]}}}]}
        (folder/'apisix.yaml').write_text(json.dumps(routes)+'\n#END\n')
        cid = docker('run','-d','--rm','--add-host=host.docker.internal:host-gateway',
                     '-p','127.0.0.1::9080','-v',f'{folder}/config.yaml:/usr/local/apisix/conf/config.yaml:ro',
                     '-v',f'{folder}/apisix.yaml:/usr/local/apisix/conf/apisix.yaml:ro',
                     'apache/apisix:3.21.0-debian')
        port = json.loads(docker('inspect',cid))[0]['NetworkSettings']['Ports']['9080/tcp'][0]['HostPort']
        base = f'http://127.0.0.1:{port}'
        def request(path='/api/v1/identity/customers/me', bearer=None, method='GET', headers=None):
            hdrs = dict(headers or {})
            if bearer is not None: hdrs['Authorization']='Bearer '+bearer
            req = urllib.request.Request(base+path, headers=hdrs, method=method)
            try:
                with urllib.request.urlopen(req, timeout=8) as response: return response.status
            except urllib.error.HTTPError as error: return error.code
        for _ in range(60):
            try:
                if request() == 401: break
            except (OSError, urllib.error.URLError): pass
            time.sleep(0.5)
        else: raise AssertionError('APISIX did not become ready: '+docker('logs',cid))
        count = 0
        def check(name, expected, **kwargs):
            global count
            actual = request(**kwargs)
            assert actual == expected, f'{name}: expected {expected}, got {actual}'
            count += 1
            print('PASS '+name, flush=True)
        check('missing token',401)
        check('malformed token',401,bearer='garbage')
        check('customer lightweight token without sub/account_type',200,bearer=token())
        check('employee lightweight token',200,bearer=token('employee'))
        check('wrong signature',401,bearer=token(signer='rogue'))
        check('cross-realm key confusion',401,bearer=token(changes={'iss':issuers[1]}))
        check('untrusted issuer',401,bearer=token(changes={'iss':'http://untrusted.invalid'}))
        check('wrong audience',401,bearer=token(changes={'aud':'internal-service'}))
        check('missing audience',401,bearer=token(remove=('aud',)))
        check('audience array',200,bearer=token(changes={'aud':['carzoneauto-api']}))
        check('expired',401,bearer=token(changes={'exp':int(time.time())-1}))
        check('missing expiration',401,bearer=token(remove=('exp',)))
        check('invalid expiration type',401,bearer=token(changes={'exp':'tomorrow'}))
        check('future not-before',401,bearer=token(changes={'nbf':int(time.time())+60}))
        check('algorithm none',401,bearer=token(alg='none'))
        check('algorithm HS256',401,bearer=token(alg='HS256'))
        check('query token rejected',401,path='/api/v1/identity/customers/me?access_token='+token())
        check('X-Access-Token rejected',401,headers={'X-Access-Token':token()})
        check('public catalog',200,path='/api/v1/automotive/products/catalog/tires')
        check('public prices POST',200,path='/api/v1/automotive/products/catalog/prices:batch',method='POST')
        check('catalog write protected',401,path='/api/v1/automotive/products/catalog/tires',method='POST')
        check('catalog admin protected',401,path='/api/v1/automotive/products/admin/catalog/skus')
        store='/api/v1/stores/12345678-1234-1234-1234-123456789abc'
        check('public nearby stores',200,path='/api/v1/stores/nearby')
        check('public store profile',200,path=store)
        check('public store hours',200,path=store+'/hours')
        check('public availability',200,path=store+'/appointments/availability')
        check('staff schedule protected',401,path=store+'/bays/schedule')
        check('store write protected',401,path=store,method='PUT')
        check('store admin protected',401,path='/api/v1/stores/admin')
        check('onboarding requires authentication',401,path='/api/v1/identity/customers/me/preferred-store')
        # Expiry must also hold after a successful request, not just on first use.
        short = token(changes={'exp':int(time.time())+2})
        check('short token initially valid',200,bearer=short)
        time.sleep(2.1)
        check('same token rejected after expiry',401,bearer=short)
        for field in ('credential_type','typ','azp','iat','jti','sid'):
            check('missing '+field,401,bearer=token(remove=(field,)))
        for category in ('INTERNAL_USER','INTERNAL_SERVICE'):
            check(category+' with otherwise valid external claims',401,
                  bearer=token(changes={'credential_type':category}))
        check('ID token even with external marker and audience',401,bearer=token(changes={'typ':'ID'}))
        check('unapproved service client even with external marker',401,bearer=token(changes={'azp':'test-service-jwt'}))
        check('exchange client even with external marker',401,bearer=token(changes={'azp':'carzoneauto-api'}))
        check('wrong-realm frontend client',401,bearer=token(changes={'azp':'employee-web'}))
        check('mixed gateway and internal audiences',401,bearer=token(changes={'aud':['carzoneauto-api','identity-access-internal']}))
        check('blank session',401,bearer=token(changes={'sid':' '}))
        check('invalid jti type',401,bearer=token(changes={'jti':42}))
        check('invalid iat type',401,bearer=token(changes={'iat':'today'}))
        check('future iat',401,bearer=token(changes={'iat':int(time.time())+40}))
        check('overlong token lifetime',401,bearer=token(changes={'exp':int(time.time())+600}))
        check('inverted timestamps',401,bearer=token(changes={'iat':int(time.time())+10,'exp':int(time.time())+5}))
        check('public services',200,path=store+'/services')
        check('unknown store subpath protected',401,path=store+'/unknown')
        check('catalog nested admin protected',401,path='/api/v1/automotive/products/catalog/tires/admin')
        check('public GET /api/v1/automotive/products/fitment/lookup',200,path='/api/v1/automotive/products/fitment/lookup',method='GET')
        check('protected DELETE /api/v1/automotive/products/fitment/lookup',401,path='/api/v1/automotive/products/fitment/lookup',method='DELETE')
        check('public POST /api/v1/automotive/products/fitment/validate',200,path='/api/v1/automotive/products/fitment/validate',method='POST')
        check('protected DELETE /api/v1/automotive/products/fitment/validate',401,path='/api/v1/automotive/products/fitment/validate',method='DELETE')
        check('public GET /api/v1/automotive/products/catalog/tires/dimensions',200,path='/api/v1/automotive/products/catalog/tires/dimensions',method='GET')
        check('protected DELETE /api/v1/automotive/products/catalog/tires/dimensions',401,path='/api/v1/automotive/products/catalog/tires/dimensions',method='DELETE')
        check('public GET /api/v1/automotive/products/inventory/balances',200,path='/api/v1/automotive/products/inventory/balances',method='GET')
        check('protected DELETE /api/v1/automotive/products/inventory/balances',401,path='/api/v1/automotive/products/inventory/balances',method='DELETE')
        Handler.rotated = True
        check('new signing key discovered during rotation',200,bearer=token(signer='rotated',kid='rotated-key'))
        check('old signing key remains valid during overlap',200,bearer=token())
        # Correctly signed unknown-kid token forces a fresh lookup; count verifies it happened.
        Handler.unavailable = True
        before = Handler.requests
        check('JWKS unavailable fails closed',401,bearer=token(kid='uncached-key'))
        assert Handler.requests > before, 'Outage test did not attempt JWKS retrieval'
        print(f'{count} APISIX integration checks passed')
finally:
    if cid:
        subprocess.run(['docker','stop',cid], check=False, stdout=subprocess.DEVNULL)
    server.shutdown()
