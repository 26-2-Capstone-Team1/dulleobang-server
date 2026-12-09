# 방·가구 복원 워커

워커는 백엔드에 인증하고 지원하는 작업을 가져옵니다. 촬영 입력의 크기와 해시를 확인해 작업 폴더에 준비하고, AI 파이프라인을 실행한 뒤 결과 파일을 업로드합니다.

## 실행

Python 3.10 이상과 GPU 환경에서 [방·가구 복원 엔진](https://github.com/26-2-Capstone-Team1/dulleobang-ai-server)을 준비합니다. 백엔드의 `WORKER_JWT_SECRET`과 같은 값을 접근 권한을 제한한 파일에 보관합니다.

```bash
python -m venv .venv
.venv/bin/python -m pip install -r ai_worker/requirements.txt
.venv/bin/python -m ai_worker.runner \
  --backend 'https://api.example.test' \
  --secret-file /path/to/worker-secret \
  --pr2-repo /path/to/room-engine \
  --furniture-repo /path/to/furniture-engine \
  --work-root /path/to/work
```

`--furniture-repo`는 `dulleobang_ai/furniture/pipeline.py`가 있는 체크아웃입니다. 외부 실행 파일은 `--furniture-engine`으로 연결할 수 있습니다. `--types FURNITURE_RECONSTRUCTION`으로 가구 작업만 처리할 수 있습니다.

## 처리 흐름

- 방 복원은 카메라 입력과 RoomPlan을 사용합니다. 방 메시, 가구 메시, 충돌 모델과 점구름을 제출합니다.
- 가구 복원은 가구 이름과 카테고리를 읽고, 모델과 충돌 GLB를 `MODEL`·`COLLISION`으로 업로드합니다. 가로는 X축, 높이는 Y축, 깊이는 Z축입니다.
- 방 복원은 최초 대기 8시간, 업로드를 포함해 시도당 5시간입니다. 가구 복원과 가구 제거에는 최초 대기 3시간, 시도당 2시간을 적용합니다. 작업 중에는 리스를 갱신하고 백엔드 요청마다 새 워커 인증 토큰을 발급합니다. 일시적 네트워크 장애는 재시도하며 입력 및 결과가 검증에서 거절되면 작업을 실패로 기록합니다.

GPU 작업 없이 워커 단위 테스트를 실행할 수 있습니다.

```bash
python -m unittest discover -s tests -p test_ai_worker.py
```

## 방 촬영 직접 업로드 처리

워커는 대기열에 `X-Capture-Protocol: 2`로 새 입력 지원을 알립니다. 작업을 가져오기 전에 입력 크기의 5배 이상 여유가 있는지 확인합니다. 기존 ZIP 입력도 지원합니다.

- 묶음마다 다운로드 결과를 SHA-256으로 확인합니다. 재시도 시 검증된 묶음을 재사용하고, 서명 URL이 만료되면 하트비트로 다시 받습니다. 유효하지 않은 촬영은 `INVALID_CAPTURE`로 보고하며 재시도하지 않습니다.
- `python -m dulleobang_ai.capture merge_chunks --session session.json --chunks DIR --out CAPTURE_DIR`로 촬영을 합칩니다. `meta.json`의 선택 필드 `resumed`에는 순서대로 실제 프레임 ID가 들어 있어야 합니다. 검증 후 `python -m dulleobang_ai.run_room --capture capture_<id8> --capture-dir CAPTURE_DIR --gpu $GPU_INDEX`를 실행합니다. `ART`에 AI의 데이터·모델이 준비돼 있어야 합니다.
- 내보내기를 변환하고 모든 결과의 업로드를 마친 뒤 완료를 보고합니다. 성공과 실패 모두 `python -m dulleobang_ai.run_room --capture capture_<id8> --clean`을 실행합니다. 워커 시작 시 12시간 동안 활동이 없고 다른 워커가 잠금을 보유하지 않은 작업 폴더를 정리합니다.
- AI 종료 코드 2는 재촬영이 필요한 입력 오류, 3은 재시도할 수 있는 의존성 오류입니다.
