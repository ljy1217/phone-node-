# N2-1-2 · 공용 휴대폰 검증 노드 JVM 엔진

이 폴더의 `N2-1-개발보고.md`는 참고용으로 함께 둔 이전 N2-1 보고서입니다. 이번 판의 결과와 판정은 `N2-1-2-개발보고.md`가 기준입니다.

`evidence/test-run.log`도 입력 ZIP에서 온 이전 N2-1의 JUnit 로그이며, 이번 판의 시험 결과가 아닙니다. 현재 판의 Gradle 실행 및 미실시 사유는 `evidence/gradle-test-attempt.log`와 `evidence/manual-jvm-test-method.txt`에 기록했습니다.

이번 결과물은 JVM에서 실행하는 체인 공통 검증 코어와 Solana 호환 어댑터, 시험 도구입니다. 블록 생성이나 합의 투표를 하지 않으며, 프로젝트 전용 서버·도메인·키를 요구하지 않습니다.

## 빠른 시작

1. Java 17 이상을 설치합니다.
2. `./gradlew test`로 시험합니다.
3. 공개 RPC 두 곳과 별도 확인한 권한 키 CSV를 이용해 `python3 tools/create_snapshot.py --rpc-a ... --rpc-b ... --authority-map ... --output trust-snapshot.json --confirm-first-time-trust`로 초안을 만듭니다.
4. genesis hash, 에포크, 계정, 권한 키와 지분을 직접 검토한 뒤 스냅샷의 `humanReviewed`를 `true`로 바꾸고 실행합니다. 검토 전 파일은 실행기가 거부합니다.
5. `./gradlew :adapters:solana-compatible:run --args="adapters/solana-compatible/config.json"`로 실행합니다.

두 RPC는 공개 서비스의 서로 독립된 주소여야 합니다. 전체 블록 거래는 첫 RPC에서만 받고, 두 번째 RPC에서는 거래 없이 blockhash만 대조합니다. 전송 한도는 20 MiB입니다. 확정 기록의 blockhash는 **RPC 출처 값**입니다.

JVM 환경에서 프록시가 필요하면 Java system property `https.proxyHost`와 `https.proxyPort`(HTTP 주소면 `http.proxyHost`와 `http.proxyPort`)를 지정합니다. 단순히 셸의 `HTTPS_PROXY` 환경 변수를 설정한 것만으로 Java `HttpClient`가 같은 프록시를 쓰는 것은 보장되지 않습니다.

## 파일

- `core/`: 체인 중립 검증 엔진, trust snapshot, Ed25519 검증 및 attestation 기록
- `adapters/solana-compatible/`: Solana JSON-RPC 어댑터와 JVM 실행 CLI
- `tools/create_snapshot.py`: 두 RPC가 일치할 때 신뢰 스냅샷 초안을 만드는 CLI
- `test-vectors/real/`: 공개 devnet에서 받은 base64 직렬화 투표 거래 원본과 목록
- `test/`: 악성 RPC·코어 보안·실제 거래 원본 시험
- `evidence/`: 실제 실행 명령과 결과 원문

신뢰 스냅샷은 자동으로 갱신하지 않습니다. 최초 신뢰는 두 RPC가 같아도 사람이 검토해야 합니다. `getVoteAccounts`는 투표 권한 키를 제공하지 않으므로 스냅샷 CLI에 별도 확인된 권한 키 CSV가 필요합니다.

## 주의

이 결과물은 실체인 전체를 신뢰할 수 있다고 보증하지 않습니다. 실제 devnet 원본 벡터로 거래 구조와 원본 메시지 서명을 확인했지만, 독립된 공개 RPC 두 곳을 동시에 확보하지 못해 end-to-end devnet 확정 판정은 미실시입니다. 세부 내용은 `N2-1-2-개발보고.md`를 봐 주세요.
