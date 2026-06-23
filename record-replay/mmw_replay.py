#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mmw_replay.py — 녹화 세션을 서버로 되먹여 시연 재생 (서버 무수정 / stdlib만)

mmw_record.py 가 만든 .jsonl 세션을 읽어, 녹화된 타이밍 그대로
실행 중인 mmw_server.py 의 공개 POST 엔드포인트로 다시 보낸다.
대시보드(/mmw/dashboard)와 3D 뷰어(mmw_viz3d.html)가 실제 사람이
있는 것처럼 그대로 재생된다.

  live   프레임 → POST /mmw/live   (위치 — 포인트클라우드 재생)
  latest 프레임 → POST /mmw        (보행 지표 — 서버가 z-score/alert 재계산)

중요
  - 재생 중에는 send_mmw.py 를 동시에 돌리지 마세요(데이터 충돌).
  - latest 재생은 서버가 '현재 baseline' 으로 alert 를 재계산합니다.
    테스트 당시와 동일한 alert 를 원하면 재생 전에 baseline 을 초기화하고
    (POST /mmw/reset) 같은 세션으로 다시 학습되게 하거나, 위치만 재생하려면
    --no-metrics 를 쓰세요.

사용 예:
  python3 mmw_replay.py --file demo1.jsonl
  python3 mmw_replay.py --file demo1.jsonl --server http://172.30.1.98:5002 --speed 1.5 --loop
  python3 mmw_replay.py --file demo1.jsonl --no-metrics          # 포인트클라우드만
"""
import argparse, json, sys, time, urllib.request, urllib.error

def post_json(url, obj, timeout=2.5):
    data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, method="POST",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.status

def build_metric_payload(result):
    """latest 결과 1건(mmw_logic._result) → POST /mmw 본문(send_mmw 와 동일 형식).
       서버는 raw.speed / quality.reliable / presence.n_targets / target_id 를 읽는다."""
    return {
        "target_id": result.get("target_id", "room_01"),
        "timestamp": result.get("timestamp") or int(time.time() * 1000),
        "raw": result.get("raw", {}) or {},
        "quality": result.get("quality", {"reliable": True}),
        "presence": result.get("presence", {"n_targets": 1}),
    }

def metric_payloads(latest_body):
    """녹화된 /mmw/latest 본문(대상별 dict 또는 단일 결과) → POST 본문 리스트."""
    out = []
    if isinstance(latest_body, dict):
        if "raw" in latest_body:                       # 단일 결과
            cand = [latest_body]
        else:                                          # 대상별 dict {room_01: {...}}
            cand = [v for v in latest_body.values() if isinstance(v, dict) and "raw" in v]
        for r in cand:
            p = build_metric_payload(r)
            if p["raw"].get("speed") is not None:      # 서버 필수 필드
                out.append(p)
    return out

def load(path):
    frames = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                rec = json.loads(line)
                if "t" in rec and "kind" in rec and "body" in rec:
                    frames.append(rec)
            except ValueError:
                continue
    frames.sort(key=lambda r: r["t"])
    return frames

def main():
    ap = argparse.ArgumentParser(description="mmWave 세션 재생기")
    ap.add_argument("--file", required=True, help="녹화 세션 파일(.jsonl)")
    ap.add_argument("--server", default="http://127.0.0.1:5002", help="mmw_server 주소")
    ap.add_argument("--speed", type=float, default=1.0, help="재생 배속(2.0=2배 빠르게)")
    ap.add_argument("--loop", action="store_true", help="끝나면 처음부터 반복")
    ap.add_argument("--no-metrics", action="store_true", help="위치(live)만 재생, 지표 미전송")
    args = ap.parse_args()

    base = args.server.rstrip("/")
    live_url = base + "/mmw/live"
    metric_url = base + "/mmw"
    frames = load(args.file)
    if not frames:
        print("[PLAY] 재생할 프레임이 없습니다. 파일을 확인하세요.")
        sys.exit(1)

    n_live = sum(1 for r in frames if r["kind"] == "live")
    n_lat = sum(1 for r in frames if r["kind"] == "latest")
    dur = frames[-1]["t"] - frames[0]["t"]
    print(f"[PLAY] 파일={args.file}  서버={base}")
    print(f"[PLAY] live {n_live}, latest {n_lat}, 길이 {dur:.1f}s, 배속 {args.speed}x"
          f"{' (반복)' if args.loop else ''}{' (위치만)' if args.no_metrics else ''}")
    print("[PLAY] 재생 시작 — 중단하려면 Ctrl+C  (send_mmw 와 동시에 실행 금지)")

    try:
        loop_i = 0
        while True:
            loop_i += 1
            t_start = time.monotonic()
            t_base = frames[0]["t"]
            sent = err = 0
            for rec in frames:
                target = (rec["t"] - t_base) / max(0.01, args.speed)
                now = time.monotonic() - t_start
                if target > now:
                    time.sleep(target - now)
                try:
                    if rec["kind"] == "live":
                        post_json(live_url, rec["body"]); sent += 1
                    elif rec["kind"] == "latest" and not args.no_metrics:
                        for p in metric_payloads(rec["body"]):
                            post_json(metric_url, p); sent += 1
                except (urllib.error.URLError, ValueError, TimeoutError) as e:
                    err += 1
                    if err <= 3:
                        print(f"\n[PLAY] 전송 실패({err}): {e}")
                sys.stdout.write(f"\r[PLAY] {'반복#'+str(loop_i)+' ' if args.loop else ''}전송 {sent}  실패 {err}   ")
                sys.stdout.flush()
            print(f"\n[PLAY] 1회 재생 완료 (전송 {sent}, 실패 {err})")
            if not args.loop:
                break
    except KeyboardInterrupt:
        print("\n[PLAY] 중단됨")

if __name__ == "__main__":
    main()
