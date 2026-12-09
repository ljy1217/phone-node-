# 출처 목록 · 조사1-1

모든 링크는 **2026-12-08**에 확인했다. 문서가 “현재” 상태를 설명하지만 발행일/버전이 화면에 명시되지 않은 경우 그 점을 적었다. 조사 본문은 `[S#]`로 아래 출처를 가리킨다.

## Celestia

- **[S1] Celestia, “Celestia's data availability layer”** — 공식 문서, 게시/갱신일 표기 없음(현행 문서), 확인 2026-12-08. 2D Reed–Solomon, NMT, 무작위 share 표본, 헤더용 중간 루트 O(√block), 잘못된 확장 fraud proof 구조.
  - https://docs.celestia.org/learn/celestia-101/data-availability/
- **[S2] Celestia, “Celestia Node API”** — 공식 RPC API, 현행 OpenRPC 문서, 확인 2026-12-08. `GetSamples(height, indices)`와 인증/endpoint 설명.
  - https://docs.celestia.org/build/rpc/node-api/
- **[S3] Celestia, “Mainnet Beta”** — 공식 네트워크 문서, 확인 2026-12-08. 현재 문서의 최대 square size, 32MiB block capacity, share payload 및 public DA endpoint 항목.
  - https://docs.celestia.org/operate/networks/mainnet-beta/
- **[S4] Celestia, “The lifecycle of a celestia-app transaction”** — 공식 문서, 확인 2026-12-08. DA network, light-node sample 요청, 성공/실패와 false-positive 설명.
  - https://docs.celestia.org/learn/celestia-101/transaction-lifecycle/
- **[S5] Sambhav Satija et al., “Blockene: A High-throughput Blockchain Over Mobile Devices,” USENIX OSDI 2020** — 2020-11, 1B-node Merkle tree, 270K values, 4,500 spot-check paths, safe Politicians 교차 확인의 논문 근거. Blockene은 일반 DAS 프로토콜이 아니라 split-trust BFT 블록체인이다.
  - 논문 PDF: https://www.usenix.org/system/files/osdi20-satija.pdf
  - 발표/서지: https://www.usenix.org/conference/osdi20/presentation/satija
- **[S6] Mustafa Al-Bassam, Alberto Sonnino, Vitalik Buterin, “Fraud and Data Availability Proofs: Maximising Light Client Security and Scaling Blockchains with Dishonest Majorities,” arXiv:1809.09044** — 최초 제출 2018-09-24, 확인 2026-12-08. Celestia-style 2D RS withholding threshold/sample probability, unlinked request privacy 문제.
  - https://arxiv.org/abs/1809.09044

## Ethereum

- **[S7] Ethereum EIP-7594, “PeerDAS - Peer Data Availability Sampling”** — 2024-01-12 생성, 현행 EIP, 확인 2026-12-08. Blob cell/column 표본, 1D erasure extension, cell KZG proofs, batch verification, 1/8 sample rationale.
  - https://eips.ethereum.org/EIPS/eip-7594
- **[S8] Ethereum Foundation, “Fusaka Mainnet Announcement”** — 2025-11-06 게시. Mainnet 활성화 2025-12-03 21:49:11 UTC(epoch 411392), PeerDAS 포함, BPO1/BPO2 계획.
  - https://blog.ethereum.org/2025/11/06/fusaka-mainnet-announcement
- **[S9] ethereum/consensus-specs, Fulu `das-core.md` and `p2p-interface.md`** — 공식 consensus specs, main branch 현행 내용, 확인 2026-12-08. 2,048B cell, 128 columns, samples/slot, sidecar 요청 및 proof 검증 절차.
  - https://github.com/ethereum/consensus-specs/blob/master/specs/fulu/das-core.md
  - https://github.com/ethereum/consensus-specs/blob/master/specs/fulu/p2p-interface.md
- **[S10] ethereum/consensus-specs, `configs/mainnet.yaml`** — 공식 mainnet consensus config, 확인 2026-12-08. 128 columns, SAMPLES_PER_SLOT=8 및 BPO schedule에 적힌 max blobs: BPO1 15, BPO2 21. 같은 날짜 EIP-8138 BPO3 meta 표는 활성화/수치가 비어 있어 최신 확정 수치로 사용하지 않았다.
  - https://github.com/ethereum/consensus-specs/blob/master/configs/mainnet.yaml
  - BPO3 meta: https://eips.ethereum.org/EIPS/eip-8138
- **[S11] ethereum/beacon-APIs, Fulu `DataColumnSidecar` schema 및 debug API** — 공식 Beacon API schema, 현행 master, 확인 2026-12-08. sidecar 구조에 column, commitments, KZG proofs, signed header 및 inclusion proof가 포함됨; debug endpoint 존재.
  - https://github.com/ethereum/beacon-apis/blob/master/types/fulu/data_column_sidecar.yaml
  - https://github.com/ethereum/beacon-apis/blob/master/apis/debug/data_column_sidecars.yaml

## Avail

- **[S12] Avail official docs, “Fetch specified block status and confidence if applicable” (`/v2/blocks/{block_number}`)** — API v2 문서, 확인 2026-12-08. status/confidence 응답이 무엇인지와 status가 제공하는 한계.
  - https://docs.availproject.org/docs/da/api-reference/avail-lc-api/v2-blocks
- **[S13] availproject/avail-light, `client/README.md`** — 공식 구현 README, main branch 현행 내용, 확인 2026-12-08. finalized block마다 무작위 cell 및 proof 확인, DHT 후 RPC fallback, 기본 confidence 99.9, RPC 최대 30 cells/request, 증명 검증 끄기의 신뢰 위험.
  - https://github.com/availproject/avail-light/blob/main/client/README.md
- **[S14] Avail, “Run Decentralized Networks From Your Phone: Avail's Light Client Explained”** — 공식 프로젝트 블로그, 2025-02-12. P2P light-client 방식과 KZG cell 확인 개요. 구현자의 설명이며 배터리 실측 결과로 간주하지 않았다.
  - https://blog.availproject.org/run-a-decentralized-network-from-your-phone-meet-avails-light-client/
- **[S15] Avail official Light Client API reference** — V1 deprecated 문서 및 V2 status docs, 확인 2026-12-08. V1 대신 V2를 사용하고, public API가 상태 조회이며 light client 자체가 sample 검증하는 구조임을 확인.
  - https://docs.availproject.org/docs/da/api-reference/avail-lc-api/v1-deprecated
  - https://docs.availproject.org/docs/da/api-reference/avail-lc-api/v2-ws-status

## Bitcoin

- **[S16] Bitcoin Improvement Proposal 157, “Client Side Block Filtering”** — BIP-157 deployed specification (2017), 확인 2026-12-08. Compact filter와 filter-header 프로토콜. 이 방식은 block body DA sample API가 아니다.
  - https://github.com/bitcoin/bips/blob/master/bip-0157.mediawiki
  - 읽기 쉬운 mirror: https://bips.dev/157/
- **[S17] Bitcoin Core Developer Reference: `getblock`, `getblockfilter`, BIP-141** — RPC 문서 현행 페이지 확인 2026-12-08; BIP-141 deployed consensus specification. verbosity 0의 serialized block, compact filter 응답, block-weight 제한.
  - https://developer.bitcoin.org/reference/rpc/getblock.html
  - https://developer.bitcoin.org/reference/rpc/getblockfilter.html
  - https://github.com/bitcoin/bips/blob/master/bip-0141.mediawiki

## Solana

- **[S18] Solana official Alpenglow upgrade page** — 확인 2026-12-08. Mainnet epoch 1064 활성화 일시(2026-10-21 UTC), genesis handoff 슬롯.
  - https://solana.com/uk/upgrades/alpenglow
- **[S19] Solana official RPC `getBlock`** — 현행 문서, 확인 2026-12-08. `finalized` block의 metadata/transactions 및 transaction detail/encoding 옵션.
  - https://solana.com/developers/docs/rpc/http/getblock
- **[S20] Solana official RPC `getBlockCommitment`** — 현행 문서, 확인 2026-12-08. Alpenglow에서 TowerBFT lockout commitment가 null/0이며 finalized 상태는 finalized commitment/confirmation status로 조회하라는 설명.
  - https://solana.com/id/developers/docs/rpc/http/getblockcommitment
- **[S21] Solana, “Settlement Finality and Commitment Levels”** — 현행 developer docs, 확인 2026-12-08. Alpenglow finality genesis/handoff와 최종성 설명.
  - https://solana.com/developers/docs/defi/finality

## 조사 방법과 제한

- 공개된 2026-12-08 기준 공식/1차 자료를 우선 사용했다. 제품 운영 여부·endpoint 노출은 API provider별로 달라질 수 있으므로 공용 API마다 “가능”이라고 일반화하지 않았다.
- 자료량 산출은 표본 필드 크기에서 계산한 추정이다. 실제 폰·공개 endpoint로 wire capture를 하지 않았다.
- 논문 식으로 만든 `계산표/da_sampling_probability.py`는 일반 확률 모형과 Celestia 2D-RS 유한 예시를 재현하며, 전체 네트워크의 eclipse/peer-collusion 또는 privacy 공격을 실험한 결과는 아니다.
