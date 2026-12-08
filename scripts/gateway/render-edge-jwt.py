#!/usr/bin/env python3
"""Render a native APISIX PluginConfig from the reviewed policy and Lua source."""
import argparse
import json
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / 'infra/kubernetes/overlays/local/gateway/edge-jwt.yaml'

def render(policy=None):
    policy = policy or json.loads((ROOT / 'infra/apisix/edge-jwt-policy.json').read_text())
    encoded = json.dumps(policy, separators=(',', ':'))
    # JSON is embedded as a Lua string, decoded once per function invocation.
    source = (ROOT / 'infra/apisix/edge-jwt.lua').read_text().replace(
        '__EDGE_POLICY__', "require('cjson.safe').decode(" + json.dumps(encoded) + ')')
    return {'apiVersion':'apisix.apache.org/v1alpha1', 'kind':'PluginConfig',
            'metadata':{'name':'tire-store-edge-jwt','namespace':'tire-store'},
            'spec':{'plugins':[{'name':'serverless-pre-function','enable':True,
                               'config':{'phase':'rewrite','functions':[source]}}]}}

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    content = json.dumps(render(), indent=2) + '\n'
    if args.check:
        if not OUTPUT.exists() or OUTPUT.read_text() != content:
            raise SystemExit('edge-jwt.yaml is stale; run scripts/gateway/render-edge-jwt.py')
        print('Edge JWT manifest is current')
    else:
        OUTPUT.write_text(content)
