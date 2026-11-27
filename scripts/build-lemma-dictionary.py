#!/usr/bin/env python3
"""Build a sorted, corpus-specific Russian form → lemma table for the Lucene index."""

import argparse
import json
import re
from pathlib import Path
from tempfile import NamedTemporaryFile

import pymorphy3


def build(corpus: Path) -> tuple[list[tuple[str, str]], int]:
    russian = re.compile(r"[а-яё]+")
    observed = set()
    with corpus.open(encoding="utf-8") as source:
        for line in source:
            article = json.loads(line)
            observed.update(russian.findall(article["title"].lower()))
            observed.update(russian.findall(article["body"].lower()))

    morphology = pymorphy3.MorphAnalyzer(lang="ru")
    entries = {}
    forms = set(observed)
    expanded = set()
    for word in sorted(observed):
        parsed = morphology.parse(word)[0]
        if parsed.is_known:
            entries[word] = parsed.normal_form
            if parsed.normal_form not in expanded:
                forms.update(form.word for form in parsed.lexeme if russian.fullmatch(form.word))
                expanded.add(parsed.normal_form)

    for word in sorted(forms - observed):
        parsed = morphology.parse(word)[0]
        if parsed.is_known:
            entries[word] = parsed.normal_form

    return sorted(entries.items()), len(observed)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("corpus", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    rows, observed = build(args.corpus)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=args.output.parent, delete=False) as out:
        temporary = Path(out.name)
        for form, lemma in rows:
            out.write(f"{form}\t{lemma}\n")
    try:
        temporary.replace(args.output)
    finally:
        temporary.unlink(missing_ok=True)
    print(f"Словоформ в корпусе: {observed}. Строк словаря: {len(rows)}.")


if __name__ == "__main__":
    main()
