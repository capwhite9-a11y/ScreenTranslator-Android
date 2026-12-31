#!/usr/bin/env python3
"""
Stage deduplicated B2 manga OCR assets for Android build flavors (lite / standard / full).
Verifies exact SHA-256 hashes from verified local model packs and fails hard on missing/corrupt files.
"""
import hashlib
import json
import os
import shutil
import sys
import zipfile
from pathlib import Path

REPO_ROOT = Path(r"C:\Users\zhi\.gemini\antigravity\scratch\screen-translator-android")
PACKS_DIR = Path(r"C:\Users\zhi\.gemini\antigravity\brain\d460cc76-77dd-4cf8-ad8b-1a8b48a68ad4\scratch\b2_assets\packs")

JP_ZIP = PACKS_DIR / "comic-jp-zh-v5.zip"
KO_ZIP = PACKS_DIR / "comic-ko-v5.zip"

NOTICE_TEXT = """Third-Party Model & Runtime Notices (ScreenTranslator-Android / mangaOCR B2)
==========================================================================

1. PaddleOCR / RapidOCR PP-OCRv5 Mobile Models (ch_PP-OCRv5_det_mobile, ch_PP-OCRv5_rec_mobile, korean_PP-OCRv5_rec_mobile)
   - License: Apache License 2.0
   - Source: PaddleOCR (https://github.com/PaddlePaddle/PaddleOCR) & RapidOCR (https://github.com/RapidAI/RapidOCR)
   - Converted to ONNX Runtime FlatBuffers (.ort) format for on-device offline inference.

2. ONNX Runtime Mobile (onnxruntime-android 1.20.0, arm64-v8a)
   - License: MIT License
   - Source: Microsoft ONNX Runtime (https://github.com/microsoft/onnxruntime)

3. mangaOCR Android Integration
   - Source: https://github.com/capwhite9-a11y/mangaOCR (v1.0.0)
"""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def extract_zip_map(zp: Path) -> dict[str, bytes]:
    if not zp.is_file():
        raise FileNotFoundError(f"Missing required model pack: {zp}")
    out: dict[str, bytes] = {}
    with zipfile.ZipFile(zp, "r") as zf:
        for name in ["detector.ort", "recognizer.ort", "vocab.txt", "config.json"]:
            out[name] = zf.read(name)
    return out


def write_asset(path: Path, data: bytes) -> dict:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return {"sizeBytes": len(data), "sha256": sha256_bytes(data)}


def main() -> None:
    jp_files = extract_zip_map(JP_ZIP)
    ko_files = extract_zip_map(KO_ZIP)

    det_jp_sha = sha256_bytes(jp_files["detector.ort"])
    det_ko_sha = sha256_bytes(ko_files["detector.ort"])
    shared_detector = det_jp_sha == det_ko_sha
    if not shared_detector:
        raise RuntimeError(f"Expected identical detector.ort, got jp={det_jp_sha} vs ko={det_ko_sha}")

    print(f"VERIFIED_SHARED_DETECTOR: sha256={det_jp_sha} size={len(jp_files['detector.ort'])} bytes")

    def build_flavor(flavor: str, include_jp: bool, include_ko: bool) -> None:
        base = REPO_ROOT / "app" / "src" / flavor / "assets" / "mangaocr"
        if base.exists():
            shutil.rmtree(base)
        base.mkdir(parents=True, exist_ok=True)
        (base / "NOTICE.txt").write_text(NOTICE_TEXT, encoding="utf-8")

        packs = []
        common_det_rel = "common/detector.ort"
        det_meta = None
        if include_jp or include_ko:
            det_meta = write_asset(base / common_det_rel, jp_files["detector.ort"])

        if include_jp:
            rec_meta = write_asset(base / "jp-zh/recognizer.ort", jp_files["recognizer.ort"])
            voc_meta = write_asset(base / "jp-zh/vocab.txt", jp_files["vocab.txt"])
            cfg_meta = write_asset(base / "jp-zh/config.json", jp_files["config.json"])
            packs.append({
                "id": "ppocrv5-jp-zh-mobile",
                "version": "5.0.1",
                "family": "JP_ZH_EN",
                "modelFormat": "ort",
                "minEngineVersion": 1,
                "scripts": ["JAPANESE", "CHINESE"],
                "detectorAsset": common_det_rel,
                "detectorSha256": det_meta["sha256"],
                "detectorSizeBytes": det_meta["sizeBytes"],
                "recognizerAsset": "jp-zh/recognizer.ort",
                "recognizerSha256": rec_meta["sha256"],
                "recognizerSizeBytes": rec_meta["sizeBytes"],
                "vocabAsset": "jp-zh/vocab.txt",
                "vocabSha256": voc_meta["sha256"],
                "vocabSizeBytes": voc_meta["sizeBytes"],
                "configAsset": "jp-zh/config.json",
                "configSha256": cfg_meta["sha256"],
                "configSizeBytes": cfg_meta["sizeBytes"],
                "sizeBytes": det_meta["sizeBytes"] + rec_meta["sizeBytes"] + voc_meta["sizeBytes"] + cfg_meta["sizeBytes"],
                "uniqueSizeBytes": rec_meta["sizeBytes"] + voc_meta["sizeBytes"] + cfg_meta["sizeBytes"],
            })

        if include_ko:
            rec_meta = write_asset(base / "ko/recognizer.ort", ko_files["recognizer.ort"])
            voc_meta = write_asset(base / "ko/vocab.txt", ko_files["vocab.txt"])
            cfg_meta = write_asset(base / "ko/config.json", ko_files["config.json"])
            packs.append({
                "id": "ppocrv5-ko-mobile",
                "version": "5.0.1",
                "family": "KO_EN",
                "modelFormat": "ort",
                "minEngineVersion": 1,
                "scripts": ["KOREAN"],
                "detectorAsset": common_det_rel,
                "detectorSha256": det_meta["sha256"],
                "detectorSizeBytes": det_meta["sizeBytes"],
                "recognizerAsset": "ko/recognizer.ort",
                "recognizerSha256": rec_meta["sha256"],
                "recognizerSizeBytes": rec_meta["sizeBytes"],
                "vocabAsset": "ko/vocab.txt",
                "vocabSha256": voc_meta["sha256"],
                "vocabSizeBytes": voc_meta["sizeBytes"],
                "configAsset": "ko/config.json",
                "configSha256": cfg_meta["sha256"],
                "configSizeBytes": cfg_meta["sizeBytes"],
                "sizeBytes": det_meta["sizeBytes"] + rec_meta["sizeBytes"] + voc_meta["sizeBytes"] + cfg_meta["sizeBytes"],
                "uniqueSizeBytes": rec_meta["sizeBytes"] + voc_meta["sizeBytes"] + cfg_meta["sizeBytes"],
            })

        manifest = {
            "schemaVersion": 1,
            "flavor": flavor,
            "sharedDetectorSha256": det_meta["sha256"] if det_meta else "",
            "sharedDetectorSizeBytes": det_meta["sizeBytes"] if det_meta else 0,
            "packs": packs,
        }
        (base / "bundled-manifest.json").write_text(
            json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
        total = sum(p.stat().st_size for p in base.rglob("*") if p.is_file())
        print(f"STAGED flavor={flavor:8s} packs={len(packs)} raw_assets={total/1024/1024:.2f} MiB")

    build_flavor("lite", include_jp=False, include_ko=False)
    build_flavor("standard", include_jp=True, include_ko=False)
    build_flavor("full", include_jp=True, include_ko=True)


if __name__ == "__main__":
    main()
