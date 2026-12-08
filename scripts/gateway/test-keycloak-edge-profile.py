#!/usr/bin/env python3
"""Verify real Keycloak 26.8.2 token categories through isolated APISIX.
Requires authenticated kcadm, configured external profiles, existing local test
clients, Docker, and Keycloak at localhost:8083. Creates temporary users and
clients in both realms, then deletes only those created by this run.
Never prints tokens, passwords, or client secrets. Password grant is used only
by local test clients; browser authorization-code login is not covered.
"""
import base64, importlib.util, json, secrets, subprocess, tempfile, time
import urllib.request, urllib.parse, urllib.error
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
def load(name,path):
    spec=importlib.util.spec_from_file_location(name,path);mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod);return mod
admin=load('profile',ROOT/'scripts/keycloak/configure-external-profile.py').admin
render=load('render',ROOT/'scripts/gateway/render-edge-jwt.py').render

def decode(token):
    part=token.split('.')[1];return json.loads(base64.urlsafe_b64decode(part+'='*(-len(part)%4)))
def issue(realm,params):
    req=urllib.request.Request(f'http://localhost:8083/realms/{realm}/protocol/openid-connect/token',
        data=urllib.parse.urlencode(params).encode())
    try:
        with urllib.request.urlopen(req,timeout=10) as response:return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError('Token issuance failed: '+str(error.code)+' '+error.read().decode()) from None

def claim(name,value):
    return {'name':name,'protocol':'openid-connect','protocolMapper':'oidc-hardcoded-claim-mapper',
        'config':{'claim.name':name,'claim.value':value,'jsonType.label':'String',
        'access.token.claim':'true','id.token.claim':'false','lightweight.claim':'false'}}
def audience(value):
    return {'name':'test-audience','protocol':'openid-connect','protocolMapper':'oidc-audience-mapper',
        'config':{'included.custom.audience':value,'access.token.claim':'true','id.token.claim':'false'}}
created=[];cid=None;count=0
try:
    with tempfile.TemporaryDirectory(prefix='tire245-live-') as tmp:
        folder=Path(tmp)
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
        plugin=render()['spec']['plugins'][0]['config']
        routes={'routes':[{'id':'test','uri':'/*','plugins':{'serverless-pre-function':plugin,
            'serverless-post-function':{'phase':'access','functions':[
            "return function() return require('apisix.core').response.exit(200, 'passed-edge') end"]}}}]}
        (folder/'apisix.yaml').write_text(json.dumps(routes)+'\n#END\n')
        cid=subprocess.check_output(['docker','run','-d','--rm','--add-host=host.docker.internal:host-gateway',
            '-p','127.0.0.1::9080','-v',f'{folder}/config.yaml:/usr/local/apisix/conf/config.yaml:ro',
            '-v',f'{folder}/apisix.yaml:/usr/local/apisix/conf/apisix.yaml:ro','apache/apisix:3.21.0-debian'],text=True).strip()
        info=json.loads(subprocess.check_output(['docker','inspect',cid],text=True))[0]
        port=info['NetworkSettings']['Ports']['9080/tcp'][0]['HostPort']
        url=f'http://127.0.0.1:{port}/api/v1/identity/customers/me'
        def request(token=None):
            req=urllib.request.Request(url,headers={'Authorization':'Bearer '+token} if token else {})
            try:
                with urllib.request.urlopen(req,timeout=8) as r:return r.status
            except urllib.error.HTTPError as e:return e.code
        for _ in range(60):
            try:
                if request()==401:break
            except OSError:pass
            time.sleep(.5)
        else:raise RuntimeError('APISIX not ready')
        def check(name,token,expected):
            global count
            actual=request(token);assert actual==expected,f'{name}: expected {expected}, got {actual}'
            count+=1;print('PASS '+name,flush=True)
        for realm,who in [('carzoneauto-external','customer'),('carzoneauto-internal','employee')]:
            clients=admin(realm,'get','clients')
            assert not any(c['clientId']=='carzoneauto-api' for c in clients), 'Gateway client already exists; use isolated realm for this fixture'
            username='tire245-'+secrets.token_hex(8);password=secrets.token_urlsafe(32)
            admin(realm,'create','users',{'username':username,'email':username+'@example.org',
                'emailVerified':True,'firstName':'Gateway','lastName':'Verification','enabled':True,
                'credentials':[{'type':'password','value':password,'temporary':False}]})
            user=admin(realm,'get','users?username='+username+'&exact=true')[0]
            created.append((realm,'users/'+user['id']))
            result=issue(realm,{'grant_type':'password','client_id':'test-'+who+'-jwt',
                'username':username,'password':password,'scope':'openid'})
            access=result['access_token'];payload=decode(access)
            assert payload['credential_type']=='EXTERNAL_USER' and payload['typ']=='Bearer'
            assert payload['aud']=='carzoneauto-api' or payload['aud']==['carzoneauto-api']
            assert payload['exp']-payload['iat']<=300 and payload['sid'] and payload['jti']
            assert 'credential_type' not in decode(result['id_token'])
            check(who+' real lightweight access token',access,200)
            check(who+' real ID token',result['id_token'],401)
            refreshed=issue(realm,{'grant_type':'refresh_token','client_id':'test-'+who+'-jwt','refresh_token':result['refresh_token']})
            check(who+' refreshed lightweight access token',refreshed['access_token'],200)
            # Temporary exchange requester uses the EXISTING gateway audience as its client ID.
            # Deliberately also issues a gateway-audience INTERNAL_USER fixture to prove
            # category rejection is not merely an audience mismatch.
            secret=secrets.token_urlsafe(32)
            admin(realm,'create','clients',{'clientId':'carzoneauto-api','protocol':'openid-connect',
                'publicClient':False,'secret':secret,'standardFlowEnabled':False,
                'directAccessGrantsEnabled':False,'serviceAccountsEnabled':False,
                'defaultClientScopes':['basic'],'optionalClientScopes':[],
                'attributes':{'standard.token.exchange.enabled':'true'},
                'protocolMappers':[claim('credential_type','INTERNAL_USER'),audience('carzoneauto-api')]})
            gateway=next(c for c in admin(realm,'get','clients') if c['clientId']=='carzoneauto-api')
            created.append((realm,'clients/'+gateway['id']))
            exchanged=issue(realm,{'grant_type':'urn:ietf:params:oauth:grant-type:token-exchange',
                'client_id':'carzoneauto-api','client_secret':secret,'subject_token':access,
                'subject_token_type':'urn:ietf:params:oauth:token-type:access_token'})['access_token']
            exchanged_claims=decode(exchanged)
            assert exchanged_claims['credential_type']=='INTERNAL_USER'
            assert exchanged_claims['sub']==user['id']
            assert exchanged_claims['aud']=='carzoneauto-api' or exchanged_claims['aud']==['carzoneauto-api']
            check(who+' real exchanged user token with gateway audience',exchanged,401)
            svc_id='tire245-service-'+secrets.token_hex(6);svc_secret=secrets.token_urlsafe(32)
            admin(realm,'create','clients',{'clientId':svc_id,'protocol':'openid-connect','publicClient':False,
                'secret':svc_secret,'standardFlowEnabled':False,'directAccessGrantsEnabled':False,
                'serviceAccountsEnabled':True,'defaultClientScopes':['basic'],'optionalClientScopes':[],
                'protocolMappers':[claim('credential_type','INTERNAL_SERVICE'),audience('carzoneauto-api')]})
            svc=next(c for c in admin(realm,'get','clients') if c['clientId']==svc_id)
            created.append((realm,'clients/'+svc['id']))
            service=issue(realm,{'grant_type':'client_credentials','client_id':svc_id,'client_secret':svc_secret})['access_token']
            check(who+' real service token with gateway audience',service,401)
        print(f'{count} real Keycloak/APISIX checks passed; audience/client-ID exchange compatibility verified')
finally:
    for realm,path in reversed(created):
        try:admin(realm,'delete',path)
        except Exception as error:print('CLEANUP REQUIRED: '+realm+'/'+path+': '+str(error))
    if cid:subprocess.run(['docker','stop',cid],stdout=subprocess.DEVNULL,check=False)
