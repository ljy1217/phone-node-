#!/usr/bin/env python3
"""Probe two Solana-compatible RPC endpoints and, if possible, build a trust snapshot.

Usage: probe_rpc.py RPC_A RPC_B OUTPUT_SNAPSHOT
Prints a short summary only. Never writes anything to the chain.
"""
import base64, json, subprocess, sys, urllib.request

VOTE = 'Vote111111111111111111111111111111111111111'
ALPH = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'

def b58(b):
    n = int.from_bytes(b, 'big'); s = ''
    while n: n, r = divmod(n, 58); s = ALPH[r] + s
    return '1' * (len(b) - len(b.lstrip(b'\0'))) + s

def rpc(url, method, params=None):
    import time, urllib.error
    for i in range(5):
        try:
            return _rpc(url, method, params)
        except urllib.error.HTTPError as e:
            if e.code not in (429, 503) or i == 4: raise
            time.sleep(2 ** i)

def _rpc(url, method, params=None):
    req = urllib.request.Request(url, data=json.dumps({'jsonrpc': '2.0', 'id': 1, 'method': method, 'params': params or []}).encode(),
                                 headers={'Content-Type': 'application/json'})
    with urllib.request.urlopen(req, timeout=20) as r:
        o = json.load(r)
    if 'error' in o: raise RuntimeError(f'{method}: {o["error"]}')
    return o['result']

def shortvec(b, i):
    v = s = 0
    while True:
        x = b[i]; i += 1; v |= (x & 0x7f) << s
        if not x & 0x80: return v, i
        s += 7

def vote_ixs(raw):
    i = 0; n, i = shortvec(raw, i); i += 64 * n
    if raw[i] & 0x80: return []
    i += 3; k, i = shortvec(raw, i); keys = [b58(raw[i + 32 * j:i + 32 * j + 32]) for j in range(k)]; i += 32 * k + 32
    m, i = shortvec(raw, i); out = []
    for _ in range(m):
        p = raw[i]; i += 1; a, i = shortvec(raw, i); acc = raw[i:i + a]; i += a; d, i = shortvec(raw, i); data = raw[i:i + d]; i += d
        if keys[p] == VOTE and len(data) >= 4: out.append(int.from_bytes(data[:4], 'little'))
    return out

def main():
    a, b, out = sys.argv[1], sys.argv[2], sys.argv[3]
    for name, u in (('A', a), ('B', b)):
        try:
            g = rpc(u, 'getGenesisHash'); s = rpc(u, 'getSlot', [{'commitment': 'finalized'}]); e = rpc(u, 'getEpochInfo')
            print(f'{name}: genesis={g[:12]}.. finalizedSlot={s} epoch={e.get("epoch")}')
        except Exception as x:
            print(f'{name}: FAIL {type(x).__name__}: {x}')
    va = rpc(a, 'getVoteAccounts', [{'commitment': 'finalized'}]); vb = rpc(b, 'getVoteAccounts', [{'commitment': 'finalized'}])
    rows = va['current'] + va['delinquent']
    print(f'voteAccounts: A={len(rows)} B={len(vb["current"] + vb["delinquent"])} sameSet={sorted(r["votePubkey"] for r in rows) == sorted(r["votePubkey"] for r in vb["current"] + vb["delinquent"])}')
    print('stakes:', [r['activatedStake'] for r in rows][:10])
    tip = rpc(a, 'getSlot', [{'commitment': 'finalized'}])
    slots = rpc(a, 'getBlocks', [max(0, tip - 40), tip, {'commitment': 'finalized'}])
    print(f'recentBlocks={len(slots)}')
    total = votes = 0; kinds = {}; size = 0
    for sl in slots[-5:]:
        blk = rpc(a, 'getBlock', [sl, {'commitment': 'finalized', 'encoding': 'base64', 'transactionDetails': 'full', 'rewards': False, 'maxSupportedTransactionVersion': 1}])
        if not blk: print(f'slot {sl}: empty'); continue
        size += len(json.dumps(blk))
        for t in blk.get('transactions', []):
            total += 1
            try: ks = vote_ixs(base64.b64decode(t['transaction'][0]))
            except Exception: ks = []
            for k in ks:
                votes += 1; kinds[k] = kinds.get(k, 0) + 1
    print(f'last5Blocks: txs={total} voteIxs={votes} kinds={kinds} jsonBytes={size}')
    keys = [r['votePubkey'] for r in rows]; mapped = 0
    with open('authority.csv', 'w') as f:
        f.write('voteAccount,authorityPubkey\n')
        for i in range(0, len(keys), 100):
            res = rpc(a, 'getMultipleAccounts', [keys[i:i + 100], {'encoding': 'jsonParsed', 'commitment': 'finalized'}])['value']
            for k, acc in zip(keys[i:i + 100], res):
                try:
                    av = acc['data']['parsed']['info']['authorizedVoters'][0]['authorizedVoter']
                    f.write(f'{k},{av}\n'); mapped += 1
                except Exception:
                    pass
    print(f'authorityMap: {mapped}/{len(keys)}')
    if mapped == 0:
        print('snapshot: SKIP (no parsable vote accounts)'); return
    p = subprocess.run([sys.executable, 'tools/create_snapshot.py', '--rpc-a', a, '--rpc-b', b, '--authority-map', 'authority.csv',
                        '--output', out, '--confirm-first-time-trust'], capture_output=True, text=True)
    print('snapshot:', 'OK' if p.returncode == 0 else 'FAIL', (p.stdout + p.stderr).strip()[-400:])

if __name__ == '__main__':
    main()
