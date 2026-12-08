# 방·가구 복원 워커

워커는 백엔드에 인증하고 지원하는 작업을 가져옵니다. 촬영 입력의 크기와 해시를 확인해 작업 폴더에 준비하고, AI 파이프라인을 실행한 뒤 결과 파일을 업로드합니다.

## 실행

Python 3.10 이상과 GPU 환경에서 [방·가구 복원 엔진](https://github.com/26-2-Capstone-Team1/dulleobang-ai-poc)을 준비합니다. 백엔드의 `WORKER_JWT_SECRET`과 같은 값을 접근 권한을 제한한 파일에 보관합니다.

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

`--furniture-repo`는 `scripts/furniture/run_furniture.sh`와 `self_check.py`를 포함하는 체크아웃입니다. 외부 실행 파일은 `--furniture-engine`으로 연결할 수 있습니다. `--types FURNITURE_RECONSTRUCTION`으로 가구 작업만 처리할 수 있습니다.

## 처리 흐름

- 방 복원은 카메라 입력과 RoomPlan을 사용합니다. 방 메시, 가구 메시, 충돌 모델과 점구름을 제출합니다.
- 가구 복원은 가구 이름과 카테고리를 읽고, 모델과 충돌 GLB를 `MODEL`·`COLLISION`으로 업로드합니다. 가로는 X축, 높이는 Y축, 깊이는 Z축입니다.
- 대기 한도는 3시간이고 한 번의 실행 시도는 업로드를 포함해 최대 2시간입니다. 작업 중에는 리스를 갱신합니다. 일시적 네트워크 장애는 재시도하며 입력 및 결과가 검증에서 거절되면 작업을 실패로 기록합니다.

GPU 작업 없이 워커 단위 테스트를 실행할 수 있습니다.

```bash
python -m unittest discover -s tests -p test_ai_worker.py
```
