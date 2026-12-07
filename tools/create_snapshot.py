#!/usr/bin/env python3
"""Create an operator-confirmed Solana trust snapshot from two matching RPCs.
Authority keys are supplied in a separate CSV because getVoteAccounts does not
publish the vote authority key. First-time trust must be reviewed by a human.
"""
import argparse, csv, hashlib, json, sys, urllib.request
from urllib.parse import urlparse
ALPHABET='123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'
def b58hex(s):
    n=0
    for c in s:n=n*58+ALPHABET.index(c)
    raw=b'\0'*(len(s)-len(s.lstrip('1')))+(n.to_bytes((n.bit_length()+7)//8,'big') if n else b'')
    if len(raw)!=32:raise ValueError(f'authority key is not a 32-byte public key: {s}')
    return raw.hex()

def rpc(url, method, params):
    req=urllib.request.Request(url, data=json.dumps({'jsonrpc':'2.0','id':1,'method':method,'params':params}).encode(), headers={'Content-Type':'application/json'})
    with urllib.request.urlopen(req, timeout=15) as r:
        obj=json.load(r)
    if 'error' in obj: raise RuntimeError(f'{url} {method}: {obj["error"]}')
    return obj['result']

def main():
    p=argparse.ArgumentParser(description='Build trust snapshot only from two agreeing RPCs and a human-reviewed authority map')
    p.add_argument('--rpc-a',required=True);p.add_argument('--rpc-b',required=True)
    p.add_argument('--authority-map',required=True,help='CSV columns: voteAccount,authorityPubkey')
    p.add_argument('--output',required=True);p.add_argument('--confirm-first-time-trust',action='store_true',required=True)
    a=p.parse_args()
    if a.rpc_a.rstrip('/')==a.rpc_b.rstrip('/') or urlparse(a.rpc_a).hostname==urlparse(a.rpc_b).hostname: raise SystemExit('ERROR: two distinct independent RPC hosts required')
    e1=rpc(a.rpc_a,'getEpochInfo',[{'commitment':'finalized'}]); e2=rpc(a.rpc_b,'getEpochInfo',[{'commitment':'finalized'}])
    v1=rpc(a.rpc_a,'getVoteAccounts',[{'commitment':'finalized'}]); v2=rpc(a.rpc_b,'getVoteAccounts',[{'commitment':'finalized'}])
    g1=rpc(a.rpc_a,'getGenesisHash',[]);g2=rpc(a.rpc_b,'getGenesisHash',[])
    if e1['epoch']!=e2['epoch']: raise SystemExit('ERROR: RPC_EPOCH_DISAGREEMENT')
    if g1!=g2: raise SystemExit('ERROR: RPC_GENESIS_HASH_DISAGREEMENT')
    def rows(v):
        allrows=v['current']+v['delinquent']
        result={r['votePubkey']:int(r['activatedStake']) for r in allrows}
        if len(result)!=len(allrows):raise SystemExit('ERROR: DUPLICATE_VOTE_ACCOUNT_ROWS')
        return result
    r1,r2=rows(v1),rows(v2)
    if r1!=r2: raise SystemExit('ERROR: RPC_VOTE_ACCOUNT_STAKE_DISAGREEMENT')
    auth={}
    with open(a.authority_map,newline='',encoding='utf-8') as f:
        for row in csv.DictReader(f):
            auth[row['voteAccount']]=row['authorityPubkey']
    if set(auth)!=set(r1): raise SystemExit(f'ERROR: AUTHORITY_MAP_SET_MISMATCH rpc={len(r1)} map={len(auth)}')
    members=[{'voteAccount':k,'authorityKeyHex':b58hex(auth[k]),'stakeLamports':r1[k]} for k in sorted(r1)]
    canonical=('\n'.join(f"{m['voteAccount']}|{m['authorityKeyHex']}|{m['stakeLamports']}" for m in members)+f"|{int(e1['epoch'])}|null|null|{g1}").encode()
    snapshot={'schemaVersion':1,'epoch':int(e1['epoch']),'chainIdentifier':g1,'members':members,'snapshotHash':hashlib.sha256(canonical).hexdigest(),
      'sourceRpcIds':[hashlib.sha256(a.rpc_a.encode()).hexdigest(),hashlib.sha256(a.rpc_b.encode()).hexdigest()],
      'humanReviewRequired':True,'humanReviewed':False,'trustNotice':'처음 한 번은 사람이 검토하고 신뢰를 확정해야 합니다. 두 RPC가 일치해도 정직성은 자동 보장되지 않습니다.'}
    with open(a.output,'w',encoding='utf-8') as f:json.dump(snapshot,f,ensure_ascii=False,indent=2);f.write('\n')
    print(json.dumps({'status':'created_pending_human_review','epoch':snapshot['epoch'],'members':len(members),'snapshotHash':snapshot['snapshotHash'],'output':a.output},ensure_ascii=False))
if __name__=='__main__': main()
