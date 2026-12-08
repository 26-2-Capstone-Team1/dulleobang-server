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
