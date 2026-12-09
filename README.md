# 둘러방 백엔드

둘러방은 방을 3D로 살펴보고 가구 배치를 시험할 수 있는 부동산 서비스입니다. Spring Boot API가 계정·매물·공간·가구를 관리하고, AI 워커가 촬영 데이터를 방과 가구의 3D 결과로 변환합니다.

## 구성

- Java 21, Spring Boot 4, Gradle Wrapper
- PostgreSQL 17과 Flyway 스키마 마이그레이션
- Python 3.10 이상에서 실행하는 [AI 워커](ai_worker/README.md)
- 앱 공개 경로는 `/api`, AI 워커 제어 경로는 `/api/v1/internal/ai-jobs`입니다. 앱 요청·응답은 [공개 OpenAPI](src/main/resources/contract/mobile-openapi.json)를 참고하세요.

## 로컬 실행

JDK 21과 Docker Compose를 준비합니다. [환경변수 목록](.env.example)을 참고해 DB와 서명 키를 프로세스 환경에 설정합니다. `DB_PASSWORD`는 Compose와 서버가 같은 값을 사용합니다. `JWT_SECRET`, `WORKER_JWT_SECRET`, `STORAGE_SECRET`은 각각 생성한 32자 이상의 별도 키를 사용합니다.

```bash
docker compose up -d --wait postgres
./gradlew bootRun
```

Windows에서는 `.\gradlew.bat bootRun`을 사용하거나, `powershell -File scripts/run.ps1`로 개발용 서명 키를 로컬에서 생성해 실행할 수 있습니다. 기본 서버 주소는 `http://localhost:8081`입니다. `GET /health/ready`에서 준비 상태를 확인합니다.

| 환경변수 | 용도 |
| --- | --- |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | PostgreSQL 연결. 로컬 DB는 기본 포트 5433을 사용합니다. |
| `JWT_SECRET`, `WORKER_JWT_SECRET`, `STORAGE_SECRET` | 사용자 토큰, 워커 토큰, 파일 서명 |
| `PORT`, `BASE_URL`, `V2_DATA_DIR` | API 포트, 앱이 접속할 공개 주소, 자산 저장 경로 |
| `GOOGLE_CLIENT_IDS`, `KAKAO_APP_ID`, `CORS_ORIGINS` | 소셜 로그인 대상과 웹 허용 출처 |
| `SAM3D_ENABLED`, `SAM3D_URL` | 온라인 가구 3D 생성 서비스 |
| `HOTCLIP_ENABLED`, `HOTCLIP_FFMPEG` | FFmpeg를 사용하는 핫클립 생성 |

## 빌드와 테스트

```bash
./gradlew clean build
python -m pip install -r ai_worker/requirements.txt
python -m unittest discover -s tests
```

생성한 JAR는 `build/libs/`에 있습니다. 런타임 환경변수를 주입한 뒤 `java -jar <jar>`로 실행합니다. Linux systemd 구성은 `scripts/deploy-vm.sh`에 있습니다. 운영에서는 TLS 리버스 프록시와 HTTPS 공개 주소를 설정합니다.

## 기능 경로

- 매물 조회와 검색은 `GET /api/listings`를 사용합니다. 공개 경로는 보증금 등 금액을 만원 단위로 받습니다.
- 촬영 ZIP은 `POST /api/listings/{id}/captures`나 `POST /api/furniture/{id}/captures`로 등록합니다. 방은 복원 완료 후 `GET /api/listings/{id}/space`로 조회합니다. 방 GLB, 선택적 모바일 GLB, 가구별 GLB와 점구름 주소를 제공합니다.
- `POST /api/furniture/object-imports`는 매물 소유자가 개인 가구로 분류한 이동 가능한 물체를 내 가구에 추가합니다. 가구 GLB가 있는 경우 치수에 맞춰 저장하고, 없으면 같은 크기의 상자 모델을 생성합니다.
- `GET /api/listings/{id}/hot-clips`에서 방 촬영의 최대 3개 3초 영상을 조회합니다. FFmpeg에서 H.264 인코더와 `minterpolate` 필터를 활성화해야 합니다.
- IKEA 카탈로그의 관리자 가져오기는 GCS 읽기 권한이 있는 환경에서 실행합니다. 서버와 같은 DB 및 파일 저장 설정을 제공하고 `python -m pip install -r app/requirements.txt`, `python -m app.cli import-catalog --bucket <bucket> --prefix ikea/v1`로 가져옵니다. 앱은 `/api/catalog/furniture`를 조회합니다.
- 파일의 서명 URL이 만료되면 `GET /api/assets/{fileId}/download`로 새 주소를 받습니다.

## 소스와 제출 이력

이 저장소는 둘러방 백엔드의 제출용 사본입니다. 운영 소스 기준은 `26-2-Capstone-Team1/dulleobang-backend`의 `a8f011c433fdda0346c01c6bae6e97e267db5fee`입니다. 각 커밋의 `Source-Commit`은 원본 변경을 가리키며, 제출 커밋의 시각은 사본에서 해당 변경을 재구성한 시각입니다.

## 방 촬영 묶음 직접 업로드

구버전 앱은 `POST /api/listings/{id}/captures`로 ZIP 하나를 올릴 수 있습니다. 방 촬영은 30–6,000프레임이고, 기존 방 ZIP은 압축 파일 3 GiB, 항목 20,000개, 압축 해제 후 5 GiB까지 받습니다.

1. 매물 등록 전에 촬영할 때는 `POST /api/listings/drafts`에 UUID `Idempotency-Key`를 보냅니다. 201과 `{listingId, status:"DRAFT"}`를 받습니다. 상세 입력을 저장하기 전에는 이 ID로 초안을 직접 엽니다. 촬영 뒤 `PATCH /api/listings/{id}`와 최신 `If-Match`로 정보를 채우고, `PUT /api/listings/{id}/publication`에서 공개합니다. 공개 시 위치, 가격, 전용면적, 옵션, 방 유형과 기존 공개 요건을 검사합니다.
2. `POST /api/listings/{id}/capture-sessions`에 UUID `Idempotency-Key`를 보냅니다. `sessionId`와 응답의 상한을 저장합니다. 새 세션은 방 촬영 30–2,000프레임을 받습니다. 새 세션을 열면 같은 매물의 이전 OPEN 세션을 `REPLACED` 사유로 취소합니다.
3. `POST .../{sid}/chunks/{index}`에 `{byteSize, sha256, crc32c}`를 보냅니다. 번호는 0부터 시작하며 묶음당 128 MiB, 60개, 촬영당 6 GB까지입니다. `sha256`은 소문자 16진수 64자리, `crc32c`는 빅엔디언 4바이트의 표준 Base64입니다. 응답의 `url`은 백엔드가 시작한 GCS resumable session URI입니다. 앱은 해당 주소로 PUT을 보내고, 전송이 끊기면 같은 주소의 수신 범위를 확인해 이어서 보냅니다. URI는 앱에서 보관합니다. GCS의 최대 7일 수명과 별도로 촬영 세션은 24시간 동안 활동이 없으면 만료됩니다.
4. GCS 업로드가 끝나면 `PUT .../{sid}/chunks/{index}/complete`를 호출합니다. 백엔드는 바이트를 다시 읽지 않고 GCS 객체의 크기와 CRC32C를 비교합니다. 다르면 해당 객체 세대를 삭제하고 422를 반환합니다. 이미 업로드된 묶음에 새 URI를 요청해 `CAPTURE_CHUNK_ALREADY_UPLOADED`가 오면 완료를 호출합니다. `GET .../{sid}`의 `chunks`는 검증 완료된 목록입니다.
5. `POST .../{sid}/complete`에 `{chunkCount, frameCount, chunks:[{index, sha256}]}`를 보냅니다. 접수된 요청은 작업 ID를 돌려주고, 누락 시 409와 `missingChunks`를 반환합니다. `DELETE .../{sid}`로 업로드를 취소할 수 있습니다.

업로드 요청의 409는 `UPLOAD_SESSION_CANCELLED`, `CAPTURE_SUPERSEDED`, `CAPTURE_CHUNK_CONFLICT`로 구분합니다. 이어 찍기는 재위치화에 성공한 경우에만 사용하고, 마지막 묶음의 `meta.json`에 `"resumed": [{"atFrame": 1840}]`처럼 각 재개 지점의 첫 프레임 ID를 오름차순으로 넣습니다. GPU 워커는 각 ZIP의 SHA-256을 검사한 뒤 `merge_chunks`로 촬영 폴더를 만듭니다. 워커와 AI 검증 단계에서 프레임 번호, 타임스탬프 순서, 프레임 수와 재개 지점을 확인합니다. 손상됐거나 유효하지 않은 촬영은 `INVALID_CAPTURE`로 실패하고 다시 촬영하도록 안내합니다.

방 복원은 최초 대기 8시간, 시도당 실행 및 결과 업로드 5시간까지 허용합니다. 가구 복원과 가구 제거는 최초 대기 3시간과 시도당 2시간을 적용합니다.

새 촬영이 완료될 때까지 직전 공간을 유지합니다. 가장 늦게 연 세션만 공간을 새 버전으로 반영하고, 앞서 연 세션이 나중에 끝나면 `SUPERSEDED`로 기록합니다. 사용 중인 원본에는 임시 보관을 적용합니다. 시간 단위로 취소 및 만료 세션과, 끝난 지 하루가 지난 원본을 정리합니다. 이전 공간은 하나를 보존하고, 그보다 오래된 결과는 다른 공간 또는 입주 예상에 쓰이고 있는지 검사한 뒤 정리합니다. 서명 URL이 만료되면 공간 또는 에셋 API에서 갱신된 URL을 받습니다. 기존 ZIP 경로에서 만드는 핫클립은 계속 제공됩니다.

### GCS 구성

- 버킷 `dulleobang-capstone-files`는 비공개로 유지합니다. 백엔드 VM 서비스 계정에 버킷의 객체 생성·조회·목록·수정·삭제 권한, 서명 계정에 업로드/다운로드 권한을 부여합니다. VM 계정에 지정된 서명 계정의 `iam.serviceAccounts.signBlob`을 부여합니다. 장기 키 파일을 사용하지 않습니다.
- `scripts/gcs-capture-lifecycle.json`의 `captures/` 7일 정리 규칙을 버킷의 기존 정책에 합칩니다. 결과 파일 경로 `results/`는 이 규칙의 적용 대상에서 제외합니다.
- VM에서 `GCS_CAPTURE_ENABLED=true`, `GCS_BUCKET`, `GCS_SIGNER_SERVICE_ACCOUNT`을 설정합니다. 새 세션만 일시 중지하려면 `GCS_CAPTURE_SESSIONS_ENABLED=false`를 사용합니다. 이때 진행 중인 업로드와 기존 결과 접근을 계속 지원합니다.
- 백엔드와 워커를 올린 뒤 실제 GCS에서 소량 촬영으로 확인합니다. 서버의 세션 시작과 앱의 PUT, GCS 크기·CRC32C 확인, 워커의 SHA-256과 서명 GET·PUT, 앱에서 새 서명 GET으로 열기까지 확인합니다.

### 로컬 검증

기존 테스트는 `python -m unittest discover -s tests`로 실행합니다. 워커 테스트에는 `ai_worker/requirements.txt` 의존성이 필요합니다.
별도 로컬 PostgreSQL과 예시 설정을 준비한 다음 `./gradlew captureIntegrationTest`를 실행합니다. 테스트가 Flyway 마이그레이션을 적용하고 임시 사용자·매물·작업을 생성하므로 빈 검증 DB를 사용합니다. 실제 HTTP 요청을 보내며 GCS 객체만 테스트용 구현으로 대체합니다.
