# 폰드 (POND) · 휴대폰 노드 검증자

휴대폰이 공개 블록체인의 증거를 직접 내려받아 계산으로 확인하는 안드로이드 앱입니다. 블록을 만들거나 투표하지 않고, 우리 서버 없이 작동합니다. 충전 중이고 와이파이일 때만 일합니다.

| 폴더 | 하는 일 |
|---|---|
| `core` | 체인과 무관한 공통 검증 엔진과 기록 형식 |
| `adapters/bitcoin-pow` | 비트코인 작업증명 헤더 확인 |
| `adapters/ethereum-sync-committee` | 이더리움 동기화 위원회 서명 확인 |
| `adapters/solana-alpenglow` | 솔라나 확정 증명서 확인 |
| `adapters/solana-compatible` | 옛 솔라나 방식. **현재 사용 불가**, 앱에 들어가지 않음 |
| `adapters/signed-log` | 산업용 견본: 서명된 기기 기록 확인 |
| `testkit` | 모든 부품이 통과해야 하는 공통 공격 시험 |
| `android` | 폰드 앱 |

시험: 루트에서 `./gradlew test`, `android`에서 `./gradlew testDebugUnitTest assembleRelease`. 실제 공개 서버 확인은 `live`, 안드로이드 안에서의 확인은 `device` 작업이 합니다.

이어서 작업할 때는 [docs/폰드-인수인계.md](docs/폰드-인수인계.md)를, 새 부품을 만들 때는 [docs/부품-규격.md](docs/부품-규격.md)를 먼저 봅니다.
