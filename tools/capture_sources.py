"""Records which public sources answer, and saves their raw replies. Run by GitHub Actions."""
import json, os, sys, time, urllib.request, urllib.error
out = sys.argv[1]; os.makedirs(out, exist_ok=True); log = []
def get(name, url, body=None, cap=6_000_000):
    t = time.time()
    try:
        q = urllib.request.Request(url, data=body.encode() if body else None,
                                   headers={"Accept": "application/json", "User-Agent": "PublicPhoneVerifier/1", **({"Content-Type": "application/json"} if body else {})})
        with urllib.request.urlopen(q, timeout=15) as r: data, code = r.read(cap), r.status
    except urllib.error.HTTPError as e: data, code = e.read(400), e.code
    except Exception as e: data, code = str(e).encode(), 0
    log.append(f"{code}\t{len(data)}\t{time.time()-t:.1f}s\t{url}\t{'' if code == 200 else data[:120]!r}")
    if code == 200: open(f"{out}/{name}", "wb").write(data)
    return data if code == 200 else None
B = {"lodestar": "https://lodestar-mainnet.chainsafe.io", "publicnode": "https://ethereum-beacon-api.publicnode.com",
     "lcdata": "https://www.lightclientdata.org", "nimbus-unstable": "https://unstable.mainnet.beacon-api.nimbus.team",
     "nimbus-testing": "https://testing.mainnet.beacon-api.nimbus.team", "beaconstate": "https://beaconstate.info",
     "sigp": "https://mainnet.checkpoint.sigp.io", "attestant": "https://mainnet-checkpoint-sync.attestant.io",
     "chainsafe-sync": "https://beaconstate-mainnet.chainsafe.io", "beaconchain": "https://sync-mainnet.beaconcha.in",
     "drpc": "https://eth-beacon-chain.drpc.org/rest", "pietjepuk": "https://checkpointz.pietjepuk.net", "invis": "https://sync.invis.tools"}
LC = "/eth/v1/beacon/light_client/"
good = {}
for n, b in B.items():
    d = get(f"eth-{n}-finality.json", b + LC + "finality_update")
    if d: good[n] = b
    get(f"eth-{n}-fin-header.json", b + "/eth/v1/beacon/headers/finalized")
roots = {}
for n in B:
    p = f"{out}/eth-{n}-fin-header.json"
    if os.path.exists(p):
        try: j = json.load(open(p))["data"]; roots[n] = (j["header"]["message"]["slot"], j["root"])
        except Exception: pass
log.append("ROOTS " + json.dumps(roots))
root = next((v[1] for n, v in roots.items() if n in good), None) or next((v[1] for v in roots.values()), None)
if root:
    slot = int(next(v[0] for v in roots.values() if v[1] == root)); period = slot // 8192
    for n, b in good.items():
        get(f"eth-{n}-bootstrap.json", b + LC + "bootstrap/" + root)
        get(f"eth-{n}-updates.json", b + LC + f"updates?start_period={period-1}&count=2")
P = "https://pipe.network/solana-data/alpenglow"
d = get("sol-pipe-index.json", P + "/index.json")
if d:
    try:
        s = json.loads(d)["newest_finalized"]["slot"]
        c = get("sol-pipe-cert.json", f"{P}/{s}.json?signers=1"); e = json.loads(c)["epoch"]
        get("sol-pipe-voters.json", f"{P}/voters/{e}.json")
        for n, u in {"official": "https://api.mainnet-beta.solana.com", "publicnode": "https://solana-rpc.publicnode.com"}.items():
            get(f"sol-{n}-rankmap.json", u, json.dumps({"jsonrpc": "2.0", "id": 1, "method": "getVatActiveSetRankMap", "params": [s, {}]}))
            get(f"sol-{n}-footer.json", u, json.dumps({"jsonrpc": "2.0", "id": 1, "method": "getAgBlockFooterCert", "params": [s]}))
    except Exception as x: log.append(f"SOLANA {x!r}")
for n, u in {"mempool": "https://mempool.space/api", "blockstream": "https://blockstream.info/api",
             "emzy": "https://mempool.emzy.de/api", "ninja": "https://mempool.ninja/api", "bisq": "https://mempool.bisq.services/api",
             "bitaroo": "https://mempool.bitaroo.net/api", "bisq2": "https://mempool.bisq2.info/api", "sgn": "https://mempool.sgn.space/api"}.items():
    t = get(f"btc-{n}-tip.txt", u + "/blocks/tip/height")
    if t and t.strip().isdigit():
        h = get(f"btc-{n}-hash.txt", f"{u}/block-height/980235")
        if h: get(f"btc-{n}-header.txt", f"{u}/block/{h.decode()}/header")
        get(f"btc-{n}-blocks.json", f"{u}/blocks/{int(t) - 10}")
open(f"{out}/LOG.txt", "w").write("\n".join(log) + "\n"); print("\n".join(log))
