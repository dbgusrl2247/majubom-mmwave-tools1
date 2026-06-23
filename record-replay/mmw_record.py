#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mmw_record.py — mmWave 사전 테스트 데이터 녹화 (서버 무수정 / stdlib만)

실행 중인 mmw_server.py(:5002)의 공개 GET 엔드포인트를 폴링해서
세션 파일(JSONL)로 저장한다. 서버나 send_mmw를 전혀 건드리지 않는다.

  /mmw/live   : 실시간 target 위치(+선택적 points) → "live" 프레임
  /mmw/latest : 보행 지표 + z-score + alert        → "latest" 프레임

저장 형식(JSON Lines, 한 줄 = 한 프레임):
  {"t": 0.000, "kind": "live",   "body": { ... 서버 응답 그대로 ... }}
  {"t": 0.300, "kind": "latest", "body": { ... }}
  ( t = 녹화 시작 기준 상대 시간[초] )

사용 예:
  python3 mmw_record.py                         # 기본 127.0.0.1:5002, 100ms 폴링
  python3 mmw_record.py --server http://172.30.1.98:5002 --out demo1.jsonl
  python3 mmw_record.py --interval 80 --no-latest
  (Ctrl+C 로 종료하면 요약 출력)
"""
import argparse, json, sys, time, urllib.request, urllib.error

def get_json(url, timeout=2.0):
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))

def main():
    ap = argparse.ArgumentParser(description="mmWave 세션 녹화기")
    ap.add_argument("--server", default="http://127.0.0.1:5002", help="mmw_server 주소")
    ap.add_argument("--out", default=None, help="저장 파일(.jsonl). 미지정 시 자동 생성")
    ap.add_argument("--interval", type=int, default=100, help="폴링 주기(ms)")
    ap.add_argument("--no-latest", action="store_true", help="/mmw/latest 녹화 안 함")
    args = ap.parse_args()

    base = args.server.rstrip("/")
    out = args.out or time.strftime("mmw_session_%Y%m%d_%H%M%S.jsonl")
    dt = max(0.02, args.interval / 1000.0)

    live_url = base + "/mmw/live"
    latest_url = base + "/mmw/latest"

    n_live = n_latest = 0
    last_live_sig = None
    last_latest_sig = None
    t0 = None
    print(f"[REC] 서버={base}  파일={out}  폴링={args.interval}ms  "
          f"(latest={'off' if args.no_latest else 'on'})")
    print("[REC] 녹화 시작 — 종료하려면 Ctrl+C")

    try:
        with open(out, "w", encoding="utf-8") as f:
            while True:
                tick = time.monotonic()
                # --- live ---
                try:
                    body = get_json(live_url, timeout=2.0)
                    # 같은 프레임 중복 저장 방지(ts 또는 직렬화 결과로 비교)
                    sig = body.get("ts") if isinstance(body, dict) and body.get("ts") else json.dumps(body, sort_keys=True)
                    if sig != last_live_sig:
                        last_live_sig = sig
                        if t0 is None:
                            t0 = tick
                        rec = {"t": round(tick - t0, 3), "kind": "live", "body": body}
                        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
                        n_live += 1
                except (urllib.error.URLError, ValueError, TimeoutError):
                    pass
                # --- latest (대상별 dict: {room_01: {...}, ...}) ---
                if not args.no_latest:
                    try:
                        body = get_json(latest_url, timeout=2.0)
                        if isinstance(body, dict) and body:
                            # 각 대상의 received_at 으로 서명 → 갱신될 때만 저장
                            sig = tuple(sorted(
                                (k, (v.get("received_at") if isinstance(v, dict) else None))
                                for k, v in body.items()))
                            if sig != last_latest_sig:
                                last_latest_sig = sig
                                if t0 is None:
                                    t0 = tick
                                rec = {"t": round(tick - t0, 3), "kind": "latest", "body": body}
                                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
                                n_latest += 1
                    except (urllib.error.URLError, ValueError, TimeoutError):
                        pass

                if (n_live + n_latest) and (n_live + n_latest) % 25 == 0:
                    sys.stdout.write(f"\r[REC] live={n_live}  latest={n_latest}   ")
                    sys.stdout.flush()
                # 폴링 주기 유지
                elapsed = time.monotonic() - tick
                if elapsed < dt:
                    time.sleep(dt - elapsed)
    except KeyboardInterrupt:
        pass

    dur = (time.monotonic() - t0) if t0 else 0.0
    print(f"\n[REC] 완료 — live {n_live}프레임, latest {n_latest}프레임, "
          f"길이 {dur:.1f}s → {out}")
    if n_live == 0 and n_latest == 0:
        print("[REC] 경고: 저장된 프레임이 없습니다. 서버 주소/실행 여부를 확인하세요.")

if __name__ == "__main__":
    main()
