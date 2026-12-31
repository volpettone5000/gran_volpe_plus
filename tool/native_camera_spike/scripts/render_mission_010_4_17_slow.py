#!/usr/bin/env python3
"""Join ten independently annotated two-second four-way replay clips at 4x slow motion."""
import json, pathlib, subprocess, sys

root = pathlib.Path(__file__).resolve().parents[3] / "dist" / "mission-010.4.17"
video = root / "videos" / "confronto-quattro-varianti.mp4"
gt = json.loads((root / "ground-truth-2.7-human.json").read_text(encoding="utf-8"))["events"]
gt = [event for event in gt if event.get("verified") and event.get("physicalCrossing") == "yes"]
first = json.loads((root / "dataset-extracted" / "replay" / "color_index.jsonl").open(encoding="utf-8").readline())["sensorTimestampNs"]
parts, labels = [], []
for i, event in enumerate(gt):
    center = (int(event["timestampMinNs"]) + int(event["timestampMaxNs"])) / 2
    start = max(0.0, (center - first) / 1e9 - 1.0)
    end = min(120.0, start + 2.0)
    parts.append(f"[0:v]trim=start={start:.6f}:end={end:.6f},setpts=4*(PTS-STARTPTS)[v{i}]")
    labels.append(f"[v{i}]")
parts.append("".join(labels) + f"concat=n={len(labels)}:v=1:a=0[out]")
out = root / "videos" / "confronto-quattro-varianti-rallentato.mp4"
ffmpeg = r"C:\Users\agastaldi\AppData\Local\Microsoft\WinGet\Links\ffmpeg.exe"
cmd = [ffmpeg,"-hide_banner","-loglevel","error","-y","-i",str(video),"-filter_complex",";".join(parts),"-map","[out]","-an","-fps_mode","vfr","-c:v","libx264","-preset","veryfast","-crf","20","-pix_fmt","yuv420p",str(out)]
subprocess.run(cmd, check=True)
print(f"Wrote {out} from {len(gt)} human intervals; 4x slow motion")
