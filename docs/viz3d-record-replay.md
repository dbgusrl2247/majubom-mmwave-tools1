# mmWave 3D 뷰어 + 녹화/재생 (시연용)

기존 `mmw_server.py` 를 **수정하지 않고** 붙이는 세 가지 도구.
서버의 공개 엔드포인트(`GET /mmw/live`, `GET /mmw/latest`, `POST /mmw/live`, `POST /mmw`)만 사용한다.

| 파일 | 역할 | 의존성 |
|------|------|--------|
| `mmw_viz3d.html` | 3D 포인트클라우드 뷰어 (브라우저) | Three.js(CDN) |
| `mmw_record.py`  | 사전 테스트 데이터 녹화 | Python 3 (stdlib) |
| `mmw_replay.py`  | 녹화 세션 재생 | Python 3 (stdlib) |

---

## 1) 3D 뷰어 — `mmw_viz3d.html`

추적 중심점(타깃)을 3D 공간에 구·속도벡터·이동 트레일로 표시하고,
경계 박스·바닥 격자·센서 원점을 함께 그린다. 마우스로 회전/줌/이동.

**여는 방법 (둘 중 하나)**

- **A. 그냥 파일 열기**: `mmw_viz3d.html` 더블클릭 → 브라우저에서 열림.
  HUD의 "서버" 칸에 주소(예 `http://127.0.0.1:5002` 또는 `http://172.30.1.98:5002`) 입력 → **시작**.
  (`flask-cors` 가 설치돼 있어 교차 출처 요청이 허용됨. 만약 CORS로 막히면 B 방식 사용.)

- **B. 서버 라우트로 추가** (mmw_server.py 에 6줄):
  ```python
  from flask import send_file
  @app.route("/mmw/viz3d")
  def mmw_viz3d():
      return send_file("mmw_viz3d.html")   # 이 파일을 서버와 같은 폴더에 둘 것
  ```
  그러면 `http://<서버>:5002/mmw/viz3d` 로 접속 (같은 출처라 CORS 불필요).

**조작**: 좌드래그=회전, 휠=줌, 우드래그=이동, ⟳ 버튼=카메라 초기화.

> **정적(밀집) 포인트클라우드**까지 보고 싶으면, send_mmw 가 `/mmw/live` 응답에
> `"points": [[x,y,z], ...]`(TLV 1020 압축 포인트클라우드 파싱 결과)를 포함해 보내면
> 뷰어가 자동으로 함께 렌더한다. 현재 시스템은 중심점 1개만 추적하므로 기본은
> 타깃(중심점) 표시이고, points 필드는 선택사항이다.

---

## 2) 녹화 — `mmw_record.py`

실제(또는 시뮬레이션) 동작 중인 서버를 폴링해 세션 파일로 저장한다. **서버/센서를 건드리지 않는다.**

```bash
# 실제 보행 테스트를 하면서, 같은 네트워크의 PC에서 실행
python3 mmw_record.py --server http://172.30.1.98:5002 --out demo1.jsonl
#  · 기본 폴링 100ms, /mmw/live + /mmw/latest 동시 녹화
#  · Ctrl+C 로 종료하면 프레임 수·길이 요약 출력
```

저장물(`demo1.jsonl`)은 JSON Lines: 한 줄에 `{"t":상대초,"kind":"live|latest","body":{...}}`.

---

## 3) 재생 — `mmw_replay.py`

녹화 세션을 **녹화된 타이밍대로** 서버의 POST 엔드포인트로 되먹인다.
대시보드와 3D 뷰어가 실제 사람이 있는 것처럼 재생된다.

```bash
python3 mmw_replay.py --file demo1.jsonl --server http://127.0.0.1:5002
python3 mmw_replay.py --file demo1.jsonl --speed 1.5 --loop      # 1.5배속·반복
python3 mmw_replay.py --file demo1.jsonl --no-metrics            # 포인트클라우드(위치)만
```

- `live` 프레임 → `POST /mmw/live` (위치 = 포인트클라우드 재생)
- `latest` 프레임 → `POST /mmw` (지표 — 서버가 z-score/alert **재계산**)

> 재생기는 녹화된 `/mmw/latest`(대상별 dict)에서 각 대상의 `raw`/`quality`/`presence`를
> 꺼내 `send_mmw.py` 와 동일한 `{"target_id","timestamp","raw","quality","presence"}` 형식으로
> `POST /mmw` 한다. (실제 서버/송신부 코드 기준으로 검증됨)

### 시연 절차 (요약)
1. (사전) 실제 테스트 중 `mmw_record.py` 로 좋은 시나리오를 녹화해 둔다.
2. (시연장) `mmw_server.py` 실행 → 브라우저로 대시보드/3D 뷰어 열기.
3. `mmw_replay.py --file demo1.jsonl --loop` 실행. **send_mmw.py 는 실행하지 않는다.**
4. 화면에서 녹화된 보행/낙상 장면이 그대로 재생된다.

### 주의
- **재생 중 send_mmw.py 동시 실행 금지** (데이터 충돌).
- `latest` 재생 시 alert 는 서버의 *현재* baseline 으로 재계산된다.
  녹화 당시와 동일한 alert 흐름을 원하면, 재생 전에 baseline 을 초기화
  (`curl -X POST http://<서버>:5002/mmw/reset`) 한 뒤 같은 세션이 다시 학습되게 하거나,
  위치만 재생하려면 `--no-metrics` 를 쓴다.
- 서버의 `POST /mmw` 입력 형식은 `send_mmw.py` 기준으로 맞춰져 있다. 향후 스키마가
  바뀌면 `mmw_replay.py` 의 `build_metric_payload()` 한 함수만 수정하면 된다.
```
