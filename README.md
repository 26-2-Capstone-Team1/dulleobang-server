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

구버전 앱은 기존 `POST /api/listings/{id}/captures`로 ZIP 하나를 올릴 수 있습니다.
새 앱은 매물 소유자 토큰으로 다음 순서를 사용합니다.

1. `POST /api/listings/{id}/capture-sessions`에 UUID `Idempotency-Key`를 보냅니다. 응답의 `sessionId`, `maxChunkBytes`, `maxChunks`, `maxSessionBytes`, `expiresAt`을 저장합니다. 새 세션을 열 때 같은 매물의 기존 OPEN 세션은 취소됩니다.
2. `POST .../{sid}/chunks/{index}`에 `{byteSize, sha256}`을 보냅니다. 0부터 시작하며 묶음당 128 MiB, 60개, 세션 합계 6 GB까지입니다. 응답의 URL로 반환된 헤더를 그대로 붙여 빈 POST를 보내고, GCS가 반환한 `Location`을 저장합니다. 그 주소에 GCS resumable PUT을 사용합니다. 재개할 때는 GCS의 수신 범위를 조회하고 남은 바이트를 보냅니다. 재발급한 초기 URL로 시작하면 별도 업로드 세션이 생기므로 기존 `Location`을 먼저 사용합니다.
3. GCS가 업로드 완료를 응답하면 `PUT .../{sid}/chunks/{index}/complete`를 호출합니다. 해시나 크기가 다르면 해당 세대를 삭제하고 422를 응답합니다. 다시 올릴 때 동일한 번호와 해시를 사용합니다. 응답의 `verified=true` 또는 `GET .../{sid}`의 `chunks`에서 검증 완료를 확인할 수 있습니다.
4. `POST .../{sid}/complete`에 `{chunkCount, frameCount, chunks:[{index, sha256}]}`를 보냅니다. 202 응답의 `jobId`로 기존 AI 작업 조회를 사용합니다. 누락 시 409와 `missingChunks`를 받습니다. 이미 접수된 세션은 같은 작업 ID를 돌려줍니다. 업로드 중인 세션은 `DELETE .../{sid}`로 취소합니다.

CORS가 필요한 웹 클라이언트에서는 버킷의 허용 origin과 POST/PUT, `Location`, `Range`, resumable 헤더를 구성합니다. 알 수 없는 앱이나 제3자에게 업로드 URL과 `Location`을 전달하지 마세요. GCS XML API는 resumable 시작 POST에서 `x-goog-content-length-range`를 강제하지 않습니다. 서버는 URL 발급 전에 예약 용량을 제한하고, 완료 시 실제 크기와 SHA-256을 검사합니다. 서명된 요청은 하나의 객체와 HTTP 메서드에만 유효합니다.

새 촬영이 완료될 때까지 직전 공간을 유지합니다. 가장 늦게 연 세션만 공간을 새 버전으로 반영하고, 앞서 연 세션이 나중에 끝나면 `SUPERSEDED`로 기록합니다. 사용 중인 원본에는 임시 보관을 적용합니다. 시간 단위로 취소 및 만료 세션과, 끝난 지 하루가 지난 원본을 정리합니다. 이전 공간은 하나를 보존하고, 그보다 오래된 결과는 다른 공간 또는 입주 예상에 쓰이고 있는지 검사한 뒤 정리합니다. 서명 URL이 만료되면 공간 또는 에셋 API에서 갱신된 URL을 받습니다. 기존 ZIP 경로에서 만드는 핫클립은 계속 제공됩니다.

### GCS 구성

- 버킷 `dulleobang-capstone-files`는 비공개로 유지합니다. 백엔드 VM 서비스 계정에 버킷의 객체 생성·조회·목록·수정·삭제 권한, 서명 계정에 업로드/다운로드 권한을 부여합니다. VM 계정에 지정된 서명 계정의 `iam.serviceAccounts.signBlob`과 SHA-256 검증 서비스 호출 권한을 부여합니다. 장기 키 파일을 사용하지 않습니다.
- `capture_verifier/`를 Cloud Run에 배포하고 미인증 호출을 허용하지 않습니다. 백엔드 VM 서비스 계정에 해당 서비스의 `roles/run.invoker`를 부여합니다. HTTPS 서비스 주소와 VM에 연결된 계정의 ID 토큰으로 호출합니다. 이 검증 서비스가 서명된 세대의 바이트를 읽어 SHA-256을 계산합니다.
- `scripts/gcs-capture-lifecycle.json`의 `captures/` 7일 정리 규칙을 버킷의 기존 정책에 합칩니다. 결과 파일 경로 `results/`는 이 규칙의 적용 대상에서 제외합니다.
- VM에서 `GCS_CAPTURE_ENABLED=true`, `GCS_BUCKET`, `GCS_SIGNER_SERVICE_ACCOUNT`, `GCS_CAPTURE_VERIFIER_URL`을 설정합니다. 새 세션만 일시 중지하려면 `GCS_CAPTURE_SESSIONS_ENABLED=false`를 사용합니다. 이때 진행 중인 업로드와 기존 결과 접근을 계속 지원합니다.
- 백엔드와 워커를 올린 뒤 실제 GCS에서 소량 촬영으로 확인합니다. 시작 POST와 이어서 보내는 PUT 완료, 해시 검증, 워커 서명 GET과 결과 PUT, 앱에서 새 서명 GET으로 열기까지 확인합니다.

### 로컬 검증

기존 테스트는 `python -m unittest discover -s tests`로 실행합니다. 워커 테스트에는 `ai_worker/requirements.txt` 의존성이 필요합니다.
별도 로컬 PostgreSQL과 예시 설정을 준비한 다음 `./gradlew captureIntegrationTest`를 실행합니다. 테스트가 Flyway 마이그레이션을 적용하고 임시 사용자·매물·작업을 생성하므로 빈 검증 DB를 사용합니다. 실제 HTTP 요청을 보내며 GCS 객체만 테스트용 구현으로 대체합니다.
