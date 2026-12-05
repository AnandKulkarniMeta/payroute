#!/usr/bin/env python3
"""Generate a small animated SVG excerpt from the saved Phase 4 demo output."""

from html import escape
from pathlib import Path
import re


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "docs" / "demo-output-phase4.txt"
OUTPUT = ROOT / "docs" / "assets" / "terminal-replay.svg"
ANSI_ESCAPE = re.compile(r"\x1b(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])")
SELECTED = re.compile(
    r"^(?:"
    r"Step \d+:"
    r"|PASS step \d+:"
    r"|Fresh Compose containers are healthy;"
    r"|webhook: UNKNOWN ->"
    r"|Simulator stored events="
    r"|authorization\.(?:pending|approved) \|"
    r"|tampered="
    r"|capture\.captured \| .* \| MISMATCH"
    r"|All Phase 4 demo checks passed\."
    r")"
)


def excerpt_lines(text: str, limit: int = 44) -> list[str]:
    selected: list[tuple[int, str]] = []
    for index, raw_line in enumerate(text.splitlines()):
        line = ANSI_ESCAPE.sub("", raw_line)
        if SELECTED.search(line):
            if len(line) > limit:
                line = line[: limit - 3] + "..."
            selected.append((index, line))

    excerpt: list[str] = []
    previous_index = -1
    for index, line in selected:
        if index > previous_index + 1:
            excerpt.append("...")
        excerpt.append(line)
        previous_index = index

    if not excerpt:
        raise ValueError(f"No demo lines matched in {SOURCE}")
    return excerpt


def make_svg(lines: list[str]) -> str:
    width = 1000
    first_baseline = 238
    line_height = 28
    height = max(1000, first_baseline + len(lines) * line_height + 62)
    max_reveal = 900
    definitions = []
    body = []

    for index, line in enumerate(lines):
        baseline = first_baseline + index * line_height
        clip_id = f"line-{index}"
        delay = index * 0.22
        definitions.append(
            f'''    <clipPath id="{clip_id}">
    <rect x="46" y="{baseline - 24}" width="0" height="30">
      <animate attributeName="width" values="0;{max_reveal};{max_reveal};0;0" keyTimes="0;0.06;0.72;0.84;1" dur="20s" begin="{delay:.2f}s" repeatCount="indefinite"/>
    </rect>
    </clipPath>'''
        )
        body.append(
            f'  <text x="48" y="{baseline}" clip-path="url(#{clip_id})" fill="#d9e8f7" font-family="Courier New, monospace" font-size="28" xml:space="preserve">{escape(line)}</text>'
        )

    header = "Excerpt from a real run — full output in docs/demo-output-phase4.txt"
    return f'''<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}" role="img" aria-labelledby="title desc">
  <title id="title">Animated excerpt from the saved Phase 4 demo output</title>
  <desc id="desc">Selected, ordered lines from the real saved Phase 4 transcript. Ellipses mark skipped lines. The transcript is not edited except for ANSI removal and line truncation.</desc>
  <defs>
{chr(10).join(definitions)}
  </defs>
  <rect x="8" y="8" width="{width - 16}" height="{height - 16}" rx="30" fill="#0b1423" stroke="#30425a" stroke-width="4"/>
  <rect x="30" y="30" width="{width - 60}" height="132" rx="20" fill="#142238" stroke="#30425a" stroke-width="2"/>
  <circle cx="62" cy="62" r="9" fill="#ff8d8d"/>
  <circle cx="92" cy="62" r="9" fill="#f6d17c"/>
  <circle cx="122" cy="62" r="9" fill="#6eddb1"/>
  <text x="50" y="107" fill="#f5f8ff" font-family="Arial, Helvetica, sans-serif" font-size="25" font-weight="700">{escape(header)}</text>
  <text x="50" y="142" fill="#9fb2c9" font-family="Arial, Helvetica, sans-serif" font-size="20">Selected original lines · order preserved · "..." marks skipped output</text>
  <rect x="30" y="180" width="{width - 60}" height="{height - 220}" rx="18" fill="#070d17" stroke="#26364a" stroke-width="2"/>
{chr(10).join(body)}
</svg>
'''


def main() -> None:
    text = SOURCE.read_text(encoding="utf-8-sig")
    lines = excerpt_lines(text)
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(make_svg(lines), encoding="utf-8", newline="\n")
    print(f"Wrote {OUTPUT.relative_to(ROOT)} with {len(lines)} excerpt lines.")


if __name__ == "__main__":
    main()
