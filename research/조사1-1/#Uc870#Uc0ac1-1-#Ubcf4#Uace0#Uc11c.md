# 조사1-1 · 휴대폰 표본 검사 설계 조사

## 결론 5줄

1. **가능한가:** 가능하다. 단, 블록 데이터가 erasure coding과 검증 가능한 표본 증거를 갖춘 체인이어야 한다.
2. **가장 현실적인 체인:** 첫 구현은 Celestia가 가장 직접적이다. Avail도 휴대폰형 경량 클라이언트를 이미 제공하지만, 자체 P2P 클라이언트 통합이 필요하다.
3. **필요한 것:** 확정된 데이터 커밋먼트, 예측 불가능한 표본 좌표, share/cell 증거 검증, 서로 다른 데이터 제공자, 지연·크기 제한이 필요하다.
4. **막힌 것:** 비트코인과 Solana Alpenglow에는 공개 API로 임의 블록 조각을 증명하는 DA 표본 규격이 없다. Ethereum PeerDAS는 blob 전용이며 P2P/KZG 구현 부담이 있다.
5. **다음 행동:** Celestia 표본 어댑터를 우선 설계하고, Android 실기기에서 데이터량·배터리·발열을 재어 하루 1% 미만 여부를 확인한다. 보장치는 아직 측정되지 않았다.

## 1. 조사 범위와 판정 기준

이 문서는 2026-12-08에 열람 가능한 공식 문서, 표준, 프로토콜 논문을 기준으로 정리했다. “표본 검증”은 서버가 준 조각의 해시를 단순 대조하는 것이 아니라, 이미 확인한 확정 헤더의 커밋먼트에 대하여 조각과 증명을 휴대폰이 직접 검증하는 경우를 뜻한다. 이 정의를 만족하지 않는 RPC의 “확정” 응답이나 서버의 자체 confidence 숫자는 표본 증명으로 세지 않았다.

데이터량은 프로토콜 필드 크기에서 계산한 추정치이며, HTTPS/JSON/SSZ framing, 재시도, 헤더 동기화, TLS 연결 비용을 포함한 휴대폰 실측값이 아니다. 배터리 1% 미만 여부는 공개 문서만으로 확인할 수 없었고, Android 실기기에서 시험해야 한다.

## 2. 데이터 가용성 표본 방식 비교

| 방식 | 원리와 표본 | 1회 검사 데이터량 | 휴대폰 암호 연산 | 공개 API로 받을 수 있나? |
|---|---|---|---|---|
| **Celestia DAS** [S1–S4] | 원본 데이터를 2D Reed–Solomon으로 확장하고, 확장 데이터의 행·열을 NMT로 커밋한다. 라이트 노드는 확장 사각형의 무작위 좌표에서 share와 해당 Merkle/NMT proof를 요청한다. 올바른 증명을 받은 share는 네트워크에 다시 공유된다. | Mainnet Beta 문서는 share 크기/페이로드와 현재 최대 사각형을 설명하지만, proof의 전송 크기는 표본 경로·직렬화에 따라 달라진다. 대략 **표본 1개당 0.5KB share + proof 수백 바이트~약 1KB 수준으로 예상**할 수 있으나, 이는 규격으로 고정된 합계가 아니며 실측 전 추정이다. 16개면 대략 10~30KB에 헤더의 intermediate roots 및 통신 오버헤드를 더한다. 최대 사각형 설정은 256×256 EDS, 블록 용량 상한 약 32MiB이며, EDS 헤더 검증에는 데이터 크기에 비례하는 O(√block) 중간 루트가 필요하다. | 표본 share의 NMT/Merkle 경로 해시와 헤더 데이터 커밋먼트 검증. 2D RS 확장 자체를 매 표본마다 재계산하지 않는다. 잘못된 확장을 검출하는 fraud proof 검증·전파 구조도 고려해야 한다. | **가능.** Celestia Node API의 `GetSamples(height, indices)`는 좌표별 share sample을 반환한다. 공식 공개 개발용 DA RPC 예시도 있지만, 서비스 가용성·인증·요금은 제공자마다 다르다. 단일 API 제공자만 쓰면 휴대폰이 조각 증명은 검증해도 네트워크가 숨긴 다른 조각까지 가용하다고 단정하는 보안 가정이 남는다. 운영 설계는 여러 DA peer와 light node 프로토콜을 우선한다. |
| **Ethereum PeerDAS / EIP-7594** [S7–S11] | 1D erasure extension을 각 blob에 적용하고, blob들을 가로지르는 column을 표본 단위로 gossip/peer request한다. cell KZG proof와 data-column sidecar를 blob commitment 및 beacon block header에 연결한다. Fulu에서 노드는 슬롯마다 최소 8개 column을 표본화한다. PeerDAS는 blob 데이터의 가용성을 위한 것으로 일반 execution payload 전체에 대한 DA sampling은 아니다. | Cell은 2,048B. 현재 consensus mainnet config에 반영된 BPO2 max=21 blobs/block 기준, 열 하나는 최대 약 `21 × (2,048B cell + 48B KZG proof + 48B commitment) ≈ 45KB`에 sidecar/header/inclusion proof가 더해진다. 8개 열이면 약 **360KB + framing/증명 부가량**으로 추정된다. 실제 블록은 blob 수가 적으면 더 작다. 2026-12-08에 확인한 BPO3 meta 문서는 활성화/수치 칸이 비어 있어 21을 넘는 현재 파라미터를 단정하지 않았다. | cell마다 KZG opening proof 확인, signed beacon header와 commitment inclusion proof 확인. 공식 규격은 cell proof batch verification을 허용한다. Android에서는 BLS12-381/KZG 네이티브 라이브러리 통합과 실기기 CPU/배터리 측정이 필요하다. | **프로토콜 P2P로 가능.** Fulu `DataColumnSidecarsByRoot`와 `DataColumnSidecarsByRange` 요청은 원하는 열 인덱스를 지정한다. Beacon REST에는 debug data-column endpoint가 있으나, 이 endpoint 노출과 열 선택 지원은 서비스 제공자별로 확인해야 한다. 공개 execution JSON-RPC만으로 PeerDAS 검증이 되는 것은 아니다. |
| **Avail DA Light Client** [S12–S14] | 데이터 행렬에 erasure coding을 적용하고 KZG commitment를 헤더에 둔다. `avail-light`는 확정 블록마다 무작위 `{row,col}` cell을 P2P DHT에서 우선 요청하고, 실패 시 설정에 따라 Avail 노드 RPC로 받아 cell proof를 확인하고 confidence를 계산한다. | 고정된 “1 sample = N bytes” 표준 전송량은 공개 API 문서에서 찾지 못했다. 셀 값과 KZG proof, 좌표, 블록/헤더 자료가 필요하다. KZG proof만 48B인 48바이트 값으로 고정 가능한 것은 일반적인 KZG point proof 설명이며, Avail 전체 wire 크기는 아님. `avail-light` 기본 목표 confidence는 99.9%, RPC proof 요청당 최대 셀 수 기본 30, 병렬 요청 기본 8로 문서화돼 있다. 실제 1회 데이터량은 설정·행렬·헤더 동기화에 따라 실측해야 한다. | KZG cell proof와 최종성 검증, 표본 confidence 계산. 공개된 client README는 proof verification을 끄면 데이터 노드를 신뢰하는 위험이 생긴다고 명시한다. | **원본 표본은 light client로 가능.** 공식 Light Client API `/v2/blocks/{block_number}`는 status/confidence를 주지만 조각 증명 자체를 돌려주지 않는다. 이것만 조회하면 서버가 계산한 결과를 신뢰하는 셈이다. 직접 검증하려면 `avail-light` 또는 증명 응답을 주는 Avail RPC/peer가 필요하다. public light-client HTTP API 한 곳에만 의존하지 않는다. |
| **Blockene 논문의 표본 Merkle 읽기** [S5] | Blockene은 BFT 위원회 안에서 읽기/쓰기되는 대형 상태 Merkle tree의 결과를 안전하게 받기 위한 설계다. 한 Politician에게 270K key의 값(논문 예시 약 1MB)을 받고, 무작위 4,500개 key의 Merkle challenge path를 spot-check한 뒤 safe Politicians의 이견 목록으로 나머지 결과를 교차 확인한다. | 논문 예시대로면 약 1MB 값 + `4,500 × 약 300B ≈ 1.35MB`의 spot-check path, 합계 최소 약 **2.35MB**(나머지 교차검증/프로토콜 오버헤드 제외). 휴대폰 단독으로 임의 블록의 DA를 증명하는 방식이 아니다. | 약 4,500개 Merkle path의 해시 계산 및 committee 교차검증. 논문은 Billion-node tree path와 16.2M hash computation 등 전체 규모 비용을 분석한다. | 공개 체인 RPC에서 일반적으로 쓸 수 있는 API가 아니다. 논문이 정한 BFT 역할과 safe Politicians, 사전 합의된 read set을 갖춘 특수 시스템에서만 적용 가능하다. |

**Celestia와 Avail에 대한 해석:** 둘 다 처음부터 DA 표본을 위해 만든 네트워크라 N4에 적합하다. Celestia는 공개 `GetSamples` 호출과 2D RS/NMT의 검증 구조가 조사 목표와 가장 직접 맞는다. Avail은 휴대폰/경량 client를 지향하는 자체 `avail-light`가 강점이지만, 그 구현을 Android 앱에 넣거나 client와 함께 실행해야 하므로 일반 RPC만 호출하는 얇은 앱은 아니다. 공개 문서에서 휴대폰 배터리 1% 미만 실측값은 확인하지 못했다.

## 3. 일반 체인의 공개 API로 할 수 있는 범위

| 체인 | 구체적 현재 API/방법 | 가능한 것 | 표본 DA 판정 |
|---|---|---|---|
| **비트코인** [S15–S17] | Bitcoin Core RPC `getblock "<hash>" 0`은 전체 직렬화 block을 반환한다. `getblockfilter "<hash>" "basic"`은 BIP-157 compact filter를 반환한다. P2P BIP-157 `getcfilters`/`cfilter`로도 필터를 받을 수 있다. | 전체 block을 받아 로컬 검증하거나, compact filter로 관심 거래가 있을 가능성을 선별한다. | `cfilter`는 전체 block이 현재 공개돼 있는지의 무작위 조각 증명이 아니다. 관심 거래를 `getrawtransaction`/Merkle branch로 확인해도 선택한 거래 포함만 증명한다. SegWit block weight 상한은 4,000,000 WU라 raw block이 수 MB가 될 수 있다. 현재 공개 표준에 “임의 block 조각 + header-root proof” API는 없다. 따라서 수 MB 이내의 full-block 다운로드·독립 peer 교차확인 말고는 목표에 맞는 cryptographic sample이 없다. |
| **Ethereum** [S7–S11] | PeerDAS P2P: `/eth2/beacon_chain/req/data_column_sidecars_by_root/1/`에 block root와 column index를 요청. Beacon REST `GET /eth/v1/debug/beacon/data_column_sidecars/{block_id}`는 구현별 debug endpoint. 구형 blob sidecar REST는 Fulu 이후 해당 범위에서 deprecated 전환된다. | Blob을 위한 열 표본을 받은 뒤 KZG proof와 inclusion proof를 휴대폰이 확인할 수 있다. | **Blob만** 해당된다. execution payload의 모든 transaction data에 대해 이 방식이 적용된다고 보면 안 된다. 일반 공개 RPC provider가 P2P sample을 전달하지 않을 수 있으므로 Beacon Node의 Fulu API 또는 P2P 접속이 필요하다. |
| **Solana Alpenglow 이후** [S18] | Alpenglow는 mainnet epoch 1064에서 2026-10-21 활성화됐다. `getBlock(slot, {commitment:"finalized", transactionDetails:"full"})`은 확정 block의 메타데이터와 거래를 반환한다. `getBlockCommitment(slot)`은 Alpenglow에서 `commitment:null`, `totalStake:0`을 반환한다. | `finalized`로 RPC block 자료를 받거나 개별 `getTransaction`으로 거래를 조회한다. RPC 제공자 간 응답 차이/누락을 비교할 수 있다. | Alpenglow finality는 합의/최종성 증명이고, 공개 `getBlock`은 전체 자료를 반환하는 API다. 임의 transaction 조각을 block commitment에 연결하는 표준 표본 API/erasure-coded matrix를 확인하지 못했다. 몇 개 거래만 받아 확인하는 것은 미수신 거래가 없다는 증거가 아니다. 따라서 현재 공개 RPC만으로 요구한 DA 표본 증명은 불가능하다. |

## 4. 탐지 확률 계산

### 기본식

전체 인코딩 표본 공간에서 공격자가 숨긴 비율을 `q`, 서로 독립적으로 뽑은 표본 수를 `s`라고 하면, 표본을 적어도 하나 맞출 확률은 다음과 같다.

`P_detect = 1 - (1 - q)^s`

표본을 전체 좌표에서 중복 없이 뽑고 총 좌표 수가 `M`, 숨긴 좌표 수가 `u`이면 정확식은 다음과 같다.

`P_detect = 1 - C(M-u, s) / C(M, s)`

예를 들어 Celestia의 2D-RS 이론은 데이터를 복구 불가능하게 만드는 특정 withholding 패턴에 대해 최소 `(k+1)^2` share가 숨겨져야 한다고 분석하고, 표본이 그 집합에 닿을 확률의 유한 공식과 큰 `k`에서의 근사 `1-(3/4)^s`를 제시한다. 이것은 임의 q에서 항상 성립하는 체인 공통 보장이 아니다. 별도 표의 10%, 25%, 50%는 단순 숨김 비율 가정 예시다. [S4, S6]

### 예시: 폰당 4개 표본, 서로 독립

확률은 복구 불가능할 정도로 숨긴 비율이 해당 `q`라고 가정할 때, 최소 하나의 숨긴 조각을 맞출 확률이다. 표본들이 완전히 독립적이고 서버/피어가 요청 위치를 보고 선택 응답하지 않는다고 가정한다.

| 폰 수 | 폰당 표본 | 총 표본 | 10% 숨김 | 25% 숨김 | 50% 숨김 |
|---:|---:|---:|---:|---:|---:|
| 1 | 4 | 4 | 34.39% | 68.36% | 93.75% |
| 2 | 4 | 8 | 56.95% | 89.99% | 99.61% |
| 4 | 4 | 16 | 81.47% | 99.00% | 99.9985% |
| 8 | 4 | 32 | 96.57% | 99.9900% | 거의 100% |

`q=25%`라면 총 17개 독립 표본에서 99%, 25개에서 99.9%를 넘는다. 반대로 숨긴 비율이 10%이면 99.9%를 위해 총 66개가 필요하다. 표본 수만 늘리면 모든 공격이 막힌다는 의미가 아니다. 숨기는 비율, RS 복구 임계, 랜덤성, 제공자 독립성, 요청 위치를 숨길 수 있는지가 함께 중요하다.

확률표를 다시 만드는 실행 파일은 `계산표/da_sampling_probability.py`이고, 저장된 출력은 `계산표/example-output.txt`이다. 표의 “폰 수 × 표본 수”는 폰들이 서로 다른 좌표를 선택한다는 가정이다. 같은 좌표를 중복 요청하면 전체 표본 수가 아니라 **서로 다른 좌표 수**가 확률을 좌우한다.

### Celestia 2D-RS 한계 패턴의 유한 예시

논문 식에 현재 문서화된 최대 EDS 변 길이 256을 예시로 넣어 `k=128`, `M=256²=65,536`, `u=(129)²=16,641`로 계산했다. 숨김 비율은 약 25.39%이고, 표본 16개는 약 99.079%, 24개는 약 99.912%, 32개는 약 99.992%가 된다. 실제 block square 크기는 block마다 작을 수 있으며, 이 수치는 논문의 특정 2D-RS 모델과 복구 불가 패턴에 한정된 예시다. 네트워크의 P2P/eclipse/잘못된 encoding 가정까지 자동으로 해결하지 않는다. [S3, S6]

## 5. 표본 요청과 개인정보·선택 응답 공격

1. **RPC 제공자는 확인 대상을 본다.** TLS는 중간자를 막지만 endpoint는 요청한 block/slot, column 또는 cell 좌표, 시간, IP 주소와 반복 주기를 볼 수 있다. 이 정보로 어떤 폰이 무엇을 확인했는지 연결할 수 있다.
2. **표본 숨기기/선택 응답:** 제작자나 RPC가 표본 위치를 먼저 알면 요청된 조각만 보내고 나머지를 감출 수 있다. 논문은 일반적인 연결 가능한 요청에서 이런 선택 응답 문제가 생기며, 익명화/mix network 가정이 보안에 영향을 준다고 지적한다. Celestia FAQ도 적어도 하나의 정직한 bridge node와 eclipse 방어를 가정한다. [S5–S6]
3. **좌표 선택은 commitment 이후에:** 확정 커밋먼트를 받은 뒤 휴대폰 CSPRNG로 새 좌표를 뽑는다. 슬롯/휴대폰 ID만으로 미리 예측 가능한 결정적 위치를 쓰지 않는다. 매 block마다 새 seed를 만들고 표본 중복을 줄인다.
4. **피어 분산과 재사용 공유:** 표본은 서로 다른 독립 DA peer/provider에서 가져오고 증명을 로컬 검증한다. 검증된 share를 다른 참여자와 재공유할 수 있는 체인에서는 재공유한다. 단일 공개 RPC가 모든 표본을 응답하게 두지 않는다.
5. **요청자 식별을 낮추기:** 기기별 안정 ID, 계정, 정확한 시각을 요청 payload에 넣지 않는다. OHTTP/프록시/믹스넷은 클라이언트 IP와 내용 요청을 서로 다른 운영자에게 분리할 수 있지만, 제공자들이 결탁하거나 gateway가 모든 요청을 보면 표본 좌표 자체는 숨기지 못한다. 더미 요청·배치·지연은 비용이 늘므로 배터리/데이터 예산 안에서 비교시험해야 한다.
6. **모바일 공격면:** P2P eclipse나 한 운영자의 다중 도메인 RPC는 “서로 다른 주소”처럼 보여도 독립 제공자가 아닐 수 있다. DNS/ASN/운영자 중복을 점검하고, 실패한 sample을 가용으로 간주하지 않는다. 응답 지연/크기 제한 및 무한 재시도 금지도 N4 설계에 포함한다.

## 6. N4 설계 제안

- 체인 공통 계층은 `확정 커밋먼트`, `무작위 표본 위치`, `표본 데이터+증명`, `독립 검증 결과`, `전송 byte 수/시간`만 받는 인터페이스로 둔다. 각 체인의 commitment 해석과 proof 검증은 adapter 안에서 분리한다.
- **1순위 구현 후보: Celestia.** 공개 `GetSamples`와 라이트노드의 실제 DAS 모델이 조사 목표에 가장 가깝다. 먼저 1 block에서 8/16/25/32개의 무작위 share를 가져와 proof 검증하는 PoC를 만든다. 25 표본은 q≈25% 예시에서 약 99.9%이지만, 배터리·헤더 크기와 peer 분산 실측 후 정한다.
- **2순위: Avail.** 이미 무작위 cell 검증, P2P DHT, RPC fallback, confidence 계산을 구현한 `avail-light`를 분석하고 Android에서 실행/네이티브 통합 가능성을 조사한다. LC `/v2/blocks`의 결과 숫자만 받아 신뢰하는 구현은 만들지 않는다.
- **Ethereum은 별도 blob adapter로 한정:** PeerDAS sidecar/column KZG 증명과 P2P 접속을 통합하고, 8 column의 데이터·검증시간을 실측한다. 블록 실행 데이터 전부가 아니라 blob data만 확인했다고 사용자에게 표시한다.
- **Bitcoin/Solana는 “DA 표본 검증 미지원”을 명확히 반환:** 전체 block 내려받기, compact filter, 개별 tx 조회를 표본 검증인 것처럼 표시하지 않는다. 미래에 체인 내 데이터 커밋먼트/분할 proof 규격이 추가되면 adapter를 다시 평가한다.
- **합격 측정:** 전원+Wi-Fi에서 24시간 반복 실행, 1회 ≤2MiB(정책상 “수 MB 이하”의 보수 시작값), 배터리 추가 소모 <1%/일, 온도·네트워크 중단 규칙, retry 상한, 악성/느린 peer 동작을 기기 로그로 확인한다. 이 기준을 지금의 조사 자료만으로 합격했다고 말할 수 없다.

## 7. 확인하지 못한 사항

- Celestia sample proof의 HTTPS/JSON-RPC 실제 평균·최대 wire bytes와 각 provider의 공용 `GetSamples` 제공 정책.
- Avail의 mainnet public managed endpoint가 raw KZG sample+proof를 직접 주는 범위와 샘플당 정확한 wire 크기.
- Android 휴대폰에서 8/16/25개 KZG 또는 NMT proof 검증의 실제 CPU 시간, 발열, 배터리 비율.
- Solana가 Alpenglow 이후 finalized block content에 대한 public DA sampling commitment/API를 추가할 계획인지 여부.
- Ethereum 2026-12-08 이후 blob schedule 변경 여부. 확인 가능한 mainnet consensus config에는 BPO2 max 21이었고, 열람한 BPO3 meta 문서에는 활성화 시각과 수치가 비어 있었다.
