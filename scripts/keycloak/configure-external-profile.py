#!/usr/bin/env python3
"""Audit end-user scope assignments; --apply installs the external token profile.
Authenticate kcadm in tire-store-keycloak first. No secrets are printed.
"""
import argparse
import json
import subprocess
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]

def admin(realm, verb, endpoint, data=None):
    args=['docker','exec','-i','tire-store-keycloak','/opt/keycloak/bin/kcadm.sh',verb,endpoint,'-r',realm]
    if data is not None: args+=['-f','-']
    result=subprocess.run(args,input=json.dumps(data) if data is not None else None,text=True,capture_output=True)
    if result.returncode: raise RuntimeError(f'Keycloak operation failed: {verb} {endpoint}: {result.stderr}')
    return json.loads(result.stdout) if result.stdout.strip() else None

def run(apply):
    policy=json.loads((ROOT/'infra/apisix/edge-jwt-policy.json').read_text())
    plans=[]
    for issuer,config in policy['issuers'].items():
        realm=issuer.rsplit('/',1)[1]
        clients=admin(realm,'get','clients')
        selected=[]
        for client in clients:
            scopes=client.get('defaultClientScopes',[])+client.get('optionalClientScopes',[])
            if 'carzoneauto-end-user' not in scopes: continue
            attrs=client.get('attributes',{})
            assert client['clientId'] in config['allowed_clients'], 'Unapproved client has end-user scope: '+client['clientId']
            assert not client.get('serviceAccountsEnabled'), 'Service account must not have end-user scope'
            assert not any('exchange' in k.lower() and v=='true' for k,v in attrs.items()), 'Exchange client must not have end-user scope'
            assert 'carzoneauto-end-user' in client.get('defaultClientScopes',[]), 'End-user scope must be default'
            if not client['clientId'].startswith('test-'):
                assert not client.get('directAccessGrantsEnabled'), 'Production frontend must not enable password grant'
                assert not client.get('implicitFlowEnabled'), 'Production frontend must not enable implicit flow'
            selected.append(client)
        scope=next(x for x in admin(realm,'get','client-scopes') if x['name']=='carzoneauto-end-user')
        imported=json.loads((ROOT/f'infra/containers/keycloak/{realm}-realm.json').read_text())
        desired=next(x for x in imported['clientScopes'] if x['name']=='carzoneauto-end-user')
        mapper=next(m for m in desired['protocolMappers'] if m['name']=='external-human-credential-type')
        plans.append((realm,scope,mapper,selected))
    for realm,scope,mapper,selected in plans:
        if apply:
            path=f"client-scopes/{scope['id']}/protocol-mappers/models"
            existing=next((m for m in scope.get('protocolMappers',[]) if m['name']==mapper['name']),None)
            if existing: admin(realm,'update',path+'/'+existing['id'],dict(mapper,id=existing['id']))
            else: admin(realm,'create',path,mapper)
            for client in selected:
                attrs=dict(client.get('attributes',{}));attrs['access.token.lifespan']='300'
                admin(realm,'update','clients/'+client['id'],{'attributes':attrs})
            saved=admin(realm,'get',path)
            actual=next(m for m in saved if m['name']==mapper['name'])
            assert actual['config']==mapper['config']
        print(realm+': '+('applied and verified' if apply else 'scope assignment audit passed')+
              '; clients='+','.join(c['clientId'] for c in selected))

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--apply',action='store_true')
    run(parser.parse_args().apply)
