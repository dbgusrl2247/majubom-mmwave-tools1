# MajuBom · mmWave Tools

MajuBom(치매환자 낙상 위험 사전 예측 시스템)의 **mmWave 보행 분석 파트** 부속 도구 모음.
본체 서버/송신부 레포 [`b-hyoung/Majubom`](https://github.com/b-hyoung/Majubom) 의
`mmw_server.py`(Flask :5002) · `send_mmw.py`(IWR6843AOP 송신부)에 **무수정으로** 붙는다.

3중 센서 융합(WiFi CSI · ToF · mmWave) 중 mmWave는 IWR6843AOP에서 보행 지표를 추출하고,
서버가 baseline + z-score로 낙상 위험도를 4단계 판정한다. 이 레포는 그 결과를
**모니터링 · 시각화 · 녹화/재생** 하기 위한 도구들이다.

---

## 구성

| 폴더 | 도구 | 설명 |
|------|------|------|
| `java-monitor/` | `MmwMonitor.java` | 데스크톱 모니터링 GUI (Java Swing, 의존성 0). 알람·탑뷰 포인트클라우드·지표/z-score·수신 로그·CSV 내보내기. 서버 없이 동작하는 시뮬레이션 모드 포함 |
| `viz3d/` | `mmw_viz3d.html` | 3D 포인트클라우드 뷰어 (Three.js). `/mmw/live` 폴링, 마우스 회전/줌 |
| `record-replay/` | `mmw_record.py` / `mmw_replay.py` | 사전 테스트 데이터 녹화 → 시연 시 재생. 서버 공개 엔드포인트만 사용(무수정) |
| `slides/` | `*.pptx` | 발표 자료 2종(보행 분석 파트 / 작업 과정) |
| `docs/` | `*.md` | 각 도구 상세 사용법 |

---

## 빠른 시작

### 1. Java 모니터 (서버 없이 바로 확인)
```bash
cd java-monitor
javac -encoding UTF-8 MmwMonitor.java   # JDK 11+
java MmwMonitor
# 창에서 [시뮬레이션] 클릭 → 합성 데이터로 전체 화면 동작 확인
```
실서버 연결: host에 Pi IP(예 `172.30.1.98`) · port `5002` 입력 후 [연결].
자세히 → [`docs/java-monitor.md`](docs/java-monitor.md)

### 2. 3D 뷰어
`viz3d/mmw_viz3d.html` 더블클릭 → HUD에 서버 주소 입력 → [시작].
(서버에 라우트로 붙이는 방법은 문서 참고)

### 3. 녹화 / 재생 (시연용)
```bash
# (사전) 실제 보행 테스트를 녹화
python3 record-replay/mmw_record.py --server http://172.30.1.98:5002 --out demo1.jsonl

# (시연장) 서버 실행 + 대시보드/3D 뷰어 띄운 뒤 — send_mmw 는 끄고 — 재생
python3 record-replay/mmw_replay.py --file demo1.jsonl --loop
```
자세히 → [`docs/viz3d-record-replay.md`](docs/viz3d-record-replay.md)

---

## 서버 연동 계약 (요약)

본체 서버 기준 실제 형식:

- `GET /mmw/latest` → **대상별 dict** `{ "room_01": { raw, zscore, baseline, alert_level, alert_level_ko, alarm, measuring_held, ... } }`
- `GET /mmw/live` → `{ "targets": [ {tid,x,y,z,vx,vy} ], "ts": <ms> }`
- `POST /mmw` ← `{ target_id, timestamp, raw:{7지표}, quality:{reliable}, presence:{n_targets} }`
- `POST /mmw/reset` ← baseline 초기화

> z-score 대상은 6종(speed, speed_cv, sway, freeze_ratio, stride_length, stride_cv).
> `height_drop` 은 z 대상이 아니라 절대임계(>1.2m 즉시 critical)로만 쓰인다.

---

## 요구사항
- Java 도구: **JDK 11+** (개발/검증 OpenJDK 21)
- Python 도구: **Python 3** (표준 라이브러리만, 추가 설치 불필요)
- 3D 뷰어: 최신 브라우저 + 인터넷(Three.js CDN). 오프라인이면 `three.min.js` 로컬 배치

## 라이선스
내부 캡스톤 프로젝트 산출물. 사용 조건은 본체 레포 정책을 따른다.
