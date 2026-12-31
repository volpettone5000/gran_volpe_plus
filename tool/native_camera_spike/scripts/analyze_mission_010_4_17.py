#!/usr/bin/env python3
"""Derive per-configuration metrics and replay fidelity for mission 010.4.17."""
import csv, json, pathlib, statistics

ROOT = pathlib.Path(__file__).resolve().parents[3] / "dist" / "mission-010.4.17"
COMP = ROOT / "redmi-comparison" / "comparison"
DATA = ROOT / "dataset-extracted" / "replay"

def rows(path):
    with path.open(encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))

def iou(a, b):
    x1, y1 = max(a[0], b[0]), max(a[1], b[1])
    x2, y2 = min(a[2], b[2]), min(a[3], b[3])
    inter = max(0, x2-x1) * max(0, y2-y1)
    aa = max(0, a[2]-a[0]) * max(0, a[3]-a[1])
    bb = max(0, b[2]-b[0]) * max(0, b[3]-b[1])
    return inter / (aa+bb-inter) if aa+bb-inter else 0.0

def best_pairs(left, right):
    edges = sorted(((iou(a[1], b[1]), ai, bi) for ai, a in enumerate(left)
                    for bi, b in enumerate(right)), reverse=True)
    used_l, used_r, pairs = set(), set(), []
    for score, ai, bi in edges:
        if ai not in used_l and bi not in used_r:
            used_l.add(ai); used_r.add(bi); pairs.append((ai, bi, score))
    return pairs

def write_csv(path, fields, data):
    with path.open("w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=fields); w.writeheader(); w.writerows(data)

summary = rows(COMP / "summary.csv")
tracks = rows(COMP / "tracks.csv")
crossings = rows(COMP / "crossings.csv")
detections = rows(COMP / "detections.csv")
gt = json.loads((ROOT / "ground-truth-2.7-human.json").read_text(encoding="utf-8"))["events"]
positive = [g for g in gt if g.get("verified") and g.get("physicalCrossing") == "yes"
            and g.get("segmentMembership") == "yes" and g.get("direction") == "TOP_TO_BOTTOM"]

comparison = []
for base in summary[::2]:
    model, mode = base["model"], base["mode"]
    for tracker in ("STANDARD", "H"):
        ts = [r for r in tracks if r["model"] == model and r["mode"] == mode and r["tracker"] == tracker]
        cs = [r for r in crossings if r["model"] == model and r["mode"] == mode and r["tracker"] == tracker]
        definite = sorted((int(r["timestamp_ns"]) for r in cs if r["uncertain"].lower() != "true"))
        matched = set(); errors = []
        for g in sorted(positive, key=lambda x: x["timestampMinNs"]):
            lo, hi = int(g["timestampMinNs"]), int(g["timestampMaxNs"])
            candidates = [(max(lo-t, 0, t-hi), i) for i, t in enumerate(definite)
                          if i not in matched and lo-200_000_000 <= t <= hi+200_000_000]
            if candidates:
                err, i = min(candidates); matched.add(i); errors.append(err/1e6)
        tp = len(matched); fp = len(definite)-tp; fn = len(positive)-tp
        comparison.append({"model":model,"tracker":tracker,"mode":mode,
            "frames_processed":base["frames_processed"],"person_candidates":base["detections"],
            "unique_tracks":len({r["track_id"] for r in ts}),"crossings_total":len(cs),
            "crossings_uncertain":sum(r["uncertain"].lower()=="true" for r in cs),
            "definite_crossings":len(definite),"human_matches_pm200ms":tp,"fp_pm200ms":fp,"fn_pm200ms":fn,
            "precision_pm200ms":f"{tp/len(definite):.4f}" if definite else "",
            "recall_pm200ms":f"{tp/len(positive):.4f}" if positive else "",
            "median_interval_error_ms":f"{statistics.median(errors):.3f}" if errors else "",
            "elapsed_ms":base["elapsed_ms"],"latency_profile":base["latency_profile"]})
write_csv(ROOT / "configuration-comparison.csv", list(comparison[0]), comparison)

# Compare recorded live EfficientDet boxes with the same-frame EfficientDet replay.
live = {}
for line in (DATA / "detections.jsonl").open(encoding="utf-8"):
    obj = json.loads(line); live[obj["frameId"]] = [d for d in obj.get("detections", []) if d.get("classCategoryId") == 1]
replay = {}
for r in detections:
    if r["model"] == "EFFICIENTDET_LITE0_INT8" and r["mode"] == "same_frames" and int(r["class_id"]) == 1:
        replay.setdefault(int(r["frame_id"]), []).append((float(r["confidence"]),
            [float(r[k]) for k in ("left","top","right","bottom")]))
idx = {int(r["frame_id"]): r for r in rows(COMP / "frame-integrity.csv")}
ids = sorted(idx)
both, live_present, replay_present, agree, matched_ious, conf_delta = 0, 0, 0, 0, [], []
for fid in ids:
    la = [(float(d["confidence"]), d["box"]) for d in live.get(fid, [])]
    rb = replay.get(fid, [])
    live_present += bool(la); replay_present += bool(rb); agree += bool(la) == bool(rb)
    if la and rb:
        both += 1
        pairs = best_pairs(la, rb)
        matched_ious.extend(score for _,_,score in pairs)
        conf_delta.extend(abs(la[a][0]-rb[b][0]) for a,b,score in pairs)
fidelity = [
    {"metric":"common_color_frames","value":len(ids),"note":"I420 replay frames; source frame IDs compared"},
    {"metric":"live_person_frames","value":live_present,"note":"recorded production EfficientDet observations"},
    {"metric":"replay_person_frames","value":replay_present,"note":"EfficientDet rerun on 320x180 I420"},
    {"metric":"live_person_boxes","value":sum(len(live.get(fid, [])) for fid in ids),"note":"recorded production EfficientDet boxes on common color frames"},
    {"metric":"replay_person_boxes","value":sum(len(replay.get(fid, [])) for fid in ids),"note":"rerun EfficientDet boxes on common color frames"},
    {"metric":"presence_agreement_frames","value":agree,"note":f"{agree/len(ids):.4%} of common color frames"},
    {"metric":"both_present_frames","value":both,"note":"frames with a person box on both sides"},
    {"metric":"matched_box_pairs_greedy","value":len(matched_ious),"note":"per-frame one-to-one pairing by descending IoU"},
    {"metric":"matched_box_pairs_iou_ge_0_5","value":sum(v >= 0.5 for v in matched_ious),"note":"subset of greedy pairs passing IoU 0.5"},
    {"metric":"matched_box_iou_median","value":f"{statistics.median(matched_ious):.6f}" if matched_ious else "","note":"normalized boxes; dimension reduction prevents pixel equivalence"},
    {"metric":"matched_box_iou_mean","value":f"{statistics.mean(matched_ious):.6f}" if matched_ious else "","note":"normalized boxes"},
    {"metric":"matched_confidence_abs_delta_median","value":f"{statistics.median(conf_delta):.6f}" if conf_delta else "","note":"absolute score delta for paired boxes"},
    {"metric":"source_dimensions_live","value":"1280x720","note":"CameraX analysis geometry"},
    {"metric":"source_dimensions_replay","value":"320x180","note":"recorded I420 color input"},
]
write_csv(ROOT / "replay-fidelity-measured.csv", ["metric","value","note"], fidelity)
print(f"Wrote {len(comparison)} per-configuration rows and {len(fidelity)} fidelity metrics")
