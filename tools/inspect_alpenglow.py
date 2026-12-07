#!/usr/bin/env python3
"""Print which Alpenglow finality data a public RPC exposes (keys only, short)."""
import json, sys, urllib.request, time
def rpc(u, m, p=None):
    for i in range(5):
        try:
            r = urllib.request.urlopen(urllib.request.Request(u, json.dumps({'jsonrpc':'2.0','id':1,'method':m,'params':p or []}).encode(), {'Content-Type':'application/json'}), timeout=20)
            return json.load(r)
        except urllib.error.HTTPError as e:
            if e.code != 429: return {'httpError': e.code}
            time.sleep(2 ** i)
u = sys.argv[1]
g = rpc(u, 'getAgGenesisCert'); print('getAgGenesisCert:', json.dumps(g)[:300])
s = rpc(u, 'getSlot', [{'commitment':'finalized'}])['result']
b = rpc(u, 'getBlock', [s - 5, {'encoding':'json','transactionDetails':'none','rewards':False,'maxSupportedTransactionVersion':1}])
r = b.get('result') or {}; print('getBlock keys:', sorted(r.keys()))
for k, v in r.items():
    if any(x in k.lower() for x in ('cert','footer','bank','vote')): print(' ', k, json.dumps(v)[:200])
va = rpc(u, 'getVoteAccounts', [{'commitment':'finalized'}])['result']['current'][0]; print('voteAccount keys:', sorted(va.keys()))
acc = rpc(u, 'getAccountInfo', [va['votePubkey'], {'encoding':'jsonParsed'}])['result']['value']['data']
info = acc.get('parsed', {}).get('info', {}) if isinstance(acc, dict) else {}
print('voteState keys:', sorted(info.keys()))
for k, v in info.items():
    if 'bls' in k.lower(): print(' ', k, str(v)[:120])
for m in ('getBlockFooter', 'getBlockCertificate', 'getFinalizationCertificate', 'getAgCert'):
    print(m, json.dumps(rpc(u, m, [s - 5]))[:160])
