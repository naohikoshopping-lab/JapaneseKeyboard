#!/usr/bin/env python3
"""Lemino IME 用プリセット辞書（preset_vocabulary.json）生成スクリプト。

voicebubble_vocabulary.json 形式および将来追加する Exner/Google IME 用の TSV/TXT から、
app/src/main/assets/lemino/preset_vocabulary.json を生成する。

ルール:
- 「表記 = 候補1, 候補2, ...」形式のうち、漢字を含む候補は音声認識の誤変換パターンのため読みとして採用しない。
- ひらがな・カタカナ・長音記号（ー）のみから成る候補をひらがなへ正規化して採用する。
- 読みが未指定または英語表記の語は、定義済み読みテーブルで補完する。
"""

from __future__ import annotations

import argparse
import json
import re
from pathlib import Path
from typing import Dict, Iterable, List, Tuple

# 全角ひらがな・長音記号のみ許可（ASCII や漢字・記号は不可）
HIRAGANA_ONLY_RE = re.compile(r"^[\u3041-\u3096\u30fc]+$")
KANA_ONLY_RE = re.compile(r"^[\u3041-\u3096\u30a1-\u30f6\u30fc]+$")

# 建築構造設計・ツール名などの正確なひらがな読み補完テーブル
KNOWN_READINGS: Dict[str, List[str]] = {
    "柱頭": ["ちゅうとう"],
    "柱脚": ["ちゅうきゃく"],
    "配筋": ["はいきん"],
    "主筋": ["しゅきん"],
    "小梁": ["こばり"],
    "大梁": ["おおばり"],
    "せん断補強筋": ["せんだんほきょうきん"],
    "定着長さ": ["ていちゃくながさ"],
    "かぶり厚": ["かぶりあつ"],
    "帯筋": ["おびきん"],
    "あばら筋": ["あばらきん"],
    "鉄筋径": ["てっきんけい"],
    "横補剛": ["よこほごう"],
    "アンカーボルト": ["あんかーぼると"],
    "接合部": ["せつごうぶ"],
    "独立基礎": ["どくりつきそ"],
    "基礎梁": ["きそばり"],
    "地中梁": ["ちちゅうばり"],
    "既存杭": ["きぞんぐい"],
    "二次部材": ["にじぶざい"],
    "部材リスト": ["ぶざいりすと"],
    "伏図": ["ふせず"],
    "軸組図": ["じくぐみず"],
    "積載荷重": ["せきさいかじゅう"],
    "風圧力": ["ふうあつりょく"],
    "保有水平耐力": ["ほゆうすいへいたいりょく"],
    "層間変形角": ["そうかんへんけいかく"],
    "剛性率": ["ごうせいりつ"],
    "偏心率": ["へんしんりつ"],
    "計算ルート": ["けいさんるーと"],
    "断面算定": ["だんめんさんてい"],
    "応力度": ["おうりょくど"],
    "不同沈下": ["ふどうちんか"],
    "一貫計算": ["いっかんけいさん"],
    "建築基準法施行令": ["けんちくきじゅんほうしこうれい"],
    "RC造": ["あーるしーぞう"],
    "S造": ["えすぞう"],
    "構造設計一級建築士": ["こうぞうせっけいいっきゅうけんちくし"],
    "Antigravity": ["あんちぐらびてぃ", "あんてぃぐらびてぃ"],
    "DRACAD": ["どらきゃど", "どらきゃっと"],
    "NBUS": ["えぬばす", "えぬびーゆーえす"],
    "DocuWorks": ["どきゅわーくす"],
    "LM Studio": ["えるえむすたじお"],
    "GitHub": ["ぎっとはぶ"],
    "Groq": ["ぐろっく"],
    "Whisper": ["うぃすぱー"],
    "Gemini": ["じぇみに", "じぇみない"],
    "ST-Bridge": ["えすてぃーぶりっじ"],
    "Archicad": ["あーききゃど", "あーききゃっと"],
    "構造モデラー": ["こうぞうもでらー"],
    "オルカン": ["おるかん"],
    "こどもNISA": ["こどもにーさ"],
    "ふるさと納税": ["ふるさとのうぜい"],
    "マネーフォワード": ["まねーふぉわーど"],
    "Transcribe": ["とらんすくらいぶ"],
    "清書": ["せいしょ"],
}

# 日本語品詞名と Sumire PosMapper インデックスの対応表
POS_TO_INDEX: Dict[str, int] = {
    "名詞": 0,
    "動詞": 1,
    "形容詞": 2,
    "副詞": 3,
    "助動詞": 4,
    "助詞": 5,
    "感動詞": 6,
    "接続詞": 7,
    "接頭詞": 8,
    "記号": 9,
    "連体詞": 10,
    "その他": 11,
}

DEFAULT_REGISTERED_AT = "2026-12-27T00:00:00Z"
DEFAULT_PRESET_SCORE = 1000


def katakana_to_hiragana(text: str) -> str:
    """カタカナをひらがなへ正規化する（長音記号は維持）。"""
    chars: List[str] = []
    for ch in text:
        code = ord(ch)
        if 0x30A1 <= code <= 0x30F6:
            chars.append(chr(code - 0x60))
        else:
            chars.append(ch)
    return "".join(chars)


def normalize_kana_reading(raw: str) -> str | None:
    """ひらがな・カタカナ・長音記号のみから成る読みならひらがな化して返す。"""
    cleaned = raw.strip()
    if not cleaned or not KANA_ONLY_RE.match(cleaned):
        return None
    hira = katakana_to_hiragana(cleaned)
    return hira if HIRAGANA_ONLY_RE.match(hira) else None


def parse_voicebubble_json(path: Path) -> List[Tuple[str, str, str]]:
    """voicebubble_vocabulary.json から (reading, surface, pos) のリストを抽出する。"""
    data = json.loads(path.read_text(encoding="utf-8"))
    words = data.get("words", [])
    results: List[Tuple[str, str, str]] = []

    for item in words:
        if not isinstance(item, str):
            continue
        line = item.strip()
        if not line:
            continue
        if "=" in line:
            surface_part, alias_part = line.split("=", 1)
            surface = surface_part.strip()
            aliases = [a.strip() for a in alias_part.split(",") if a.strip()]
        else:
            surface = line
            aliases = []

        if not surface:
            continue

        readings: List[str] = []
        # 定義済み読みテーブルを優先的に追加
        for known in KNOWN_READINGS.get(surface, []):
            norm = normalize_kana_reading(known)
            if norm and norm not in readings:
                readings.append(norm)

        # 「=」右側でかなのみの候補（漢字を含まない）も読みとして採用
        for alias in aliases:
            norm = normalize_kana_reading(alias)
            if norm and norm not in readings:
                readings.append(norm)

        if not readings:
            raise ValueError(f"読みを特定できない語が見つかりました: {surface!r}")

        for reading in readings:
            results.append((reading, surface, "名詞"))

    return results


def parse_tsv(path: Path) -> List[Tuple[str, str, str]]:
    """TSV/TXT（読み\\t表記[\\t品詞]）から (reading, surface, pos) のリストを抽出する。"""
    results: List[Tuple[str, str, str]] = []
    for raw_line in path.read_text(encoding="utf-8-sig").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        cols = raw_line.split("\t")
        if len(cols) < 2:
            continue
        reading = normalize_kana_reading(cols[0])
        surface = cols[1].strip()
        pos = cols[2].strip() if len(cols) >= 3 and cols[2].strip() else "名詞"
        if reading and surface:
            results.append((reading, surface, pos))
    return results


def build_entries(
    triples: Iterable[Tuple[str, str, str]],
    registered_at: str = DEFAULT_REGISTERED_AT,
    pos_score: int = DEFAULT_PRESET_SCORE,
) -> List[Dict[str, object]]:
    """重複を除去してプリセット辞書エントリ配列を生成・検証する。"""
    seen = set()
    entries: List[Dict[str, object]] = []
    for reading, surface, pos in triples:
        if not HIRAGANA_ONLY_RE.match(reading):
            raise ValueError(f"不正な読み（ひらがな・長音以外を含む）: {reading!r} -> {surface!r}")
        key = (reading, surface)
        if key in seen:
            continue
        seen.add(key)
        pos_index = POS_TO_INDEX.get(pos, 0)
        normalized_pos = pos if pos in POS_TO_INDEX else "名詞"
        entries.append(
            {
                "reading": reading,
                "surface": surface,
                "pos": normalized_pos,
                "posIndex": pos_index,
                "posScore": pos_score,
                "registeredAt": registered_at,
                "source": "preset",
            }
        )
    return entries


def main() -> None:
    parser = argparse.ArgumentParser(description="Lemino IME プリセット辞書 JSON を生成します")
    parser.add_argument(
        "--voicebubble-json",
        type=Path,
        required=True,
        help="VoiceBubble 形式の語彙 JSON ファイルパス",
    )
    parser.add_argument(
        "--tsv",
        type=Path,
        action="append",
        default=[],
        help="追加の TSV/TXT 辞書ファイル（複数指定可）",
    )
    parser.add_argument(
        "--version",
        type=int,
        default=1,
        help="プリセット辞書のバージョン番号（端末側の再投入判定に使用）",
    )
    parser.add_argument(
        "--output",
        type=Path,
        required=True,
        help="出力先の preset_vocabulary.json パス",
    )
    args = parser.parse_args()

    triples: List[Tuple[str, str, str]] = []
    triples.extend(parse_voicebubble_json(args.voicebubble_json))
    for tsv_path in args.tsv:
        triples.extend(parse_tsv(tsv_path))

    entries = build_entries(triples)
    payload = {
        "version": args.version,
        "entries": entries,
    }

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"GENERATED_OK: {args.output} ({len(entries)} entries, version={args.version})")


if __name__ == "__main__":
    main()
