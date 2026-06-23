# MajuBom mmWave 모니터 (Java Swing)

`mmw_server.py`(Flask :5002)에 붙어 mmWave 보행 분석 결과를 **실시간 모니터링**하고
수신 로그를 **관리/내보내기**하는 데스크톱 GUI. 외부 라이브러리 없이 **JDK 표준 라이브러리만** 사용한다.

## 요구사항
- JDK **11 이상** (개발/테스트는 OpenJDK 21에서 확인). `java.net.http`, `javax.swing` 사용.

## 빌드 & 실행
```bash
# 1) 컴파일 (소스에 한글이 있으므로 UTF-8 필수)
javac -encoding UTF-8 MmwMonitor.java

# 2) 실행
java MmwMonitor
```

JDK 11+ 라면 컴파일 없이 단일 파일로 바로 실행할 수도 있다:
```bash
java MmwMonitor.java
```

비-GUI 셀프테스트(파서·시뮬레이터 점검):
```bash
java MmwMonitor.java --selftest
```

## 사용법
- **시뮬레이션** 버튼: 서버 없이 합성 데이터로 전체 화면을 바로 확인.
- **연결** 버튼: 서버 host/port 입력 후 연결. `/mmw/latest`(폴링 주기 조절 가능)와
  `/mmw/live`(0.4초)를 폴링한다.
- **baseline 초기화**: 서버 모드면 `POST /mmw/reset`, 시뮬레이션 모드면 내부 baseline 초기화.
- **CSV 내보내기**: 수신 로그를 UTF-8(BOM) CSV로 저장(Excel 한글 호환).

## 화면 구성
- 상단: 연결/시뮬레이션/폴링주기/상태 LED·지연(ms)
- 좌측: 알람 배너(등급 색상 + Σ|z| + 원인) / 탑뷰 포인트클라우드(경계박스·격자·트레일·속도벡터)
- 우측: 7개 보행 지표 값 + z-score 다이버징 바(±, 위험 방향 태그) / baseline·상태
- 하단: 수신 로그 테이블 + 컨트롤

## 서버가 돌려줘야 하는 JSON (GUI가 기대하는 계약)
`GET /mmw/latest`
```json
{
  "ts": 1718900000.0, "target_id": 1, "n_targets": 1,
  "reliable": true, "warmup": false, "baseline_n": 142,
  "alert_level": "warning", "total_abs": 7.2, "alarm": true,
  "reasons": ["speed z=-3.1", "sway z=2.8"],
  "metrics": { "speed":0.62,"speed_cv":0.31,"sway":0.08,
               "freeze_ratio":0.12,"height_drop":0.18,
               "stride_length":0.41,"stride_cv":0.22 },
  "z":       { "speed":-3.1,"speed_cv":1.2,"sway":2.8,
               "freeze_ratio":0.5,"height_drop":0.3,
               "stride_length":-1.1,"stride_cv":1.0 }
}
```
`GET /mmw/live`
```json
{
  "ts": 1718900000.3, "boundary": [-3,3,0,5,0,2.5],
  "targets": [ {"tid":1,"x":0.2,"y":2.1,"z":1.0,"vx":0.3,"vy":0.1,"vz":0.0} ]
}
```
`POST /mmw/reset` — baseline 초기화 (응답 본문 무관, 2xx면 성공)

> 필드 누락은 GUI가 기본값으로 방어한다. 서버 응답 필드명이 다르면
> `Latest.from()` / `Live.from()`의 키만 맞춰주면 된다.
