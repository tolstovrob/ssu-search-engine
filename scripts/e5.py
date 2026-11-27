#!/usr/bin/env python3
"""Generate Lucene passage embeddings and serve local E5 query embeddings."""

import argparse
import hashlib
import json
import math
import resource
import sqlite3
from contextlib import closing
from http.server import BaseHTTPRequestHandler, HTTPServer
from itertools import islice
from pathlib import Path
from tempfile import NamedTemporaryFile
from time import monotonic

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

DIMENSION = 384
CHUNK_TOKENS = 224
TITLE_TOKENS = 48
LONG_OVERLAP = 24


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


class E5:
    def __init__(self, model_dir, onnx, threads):
        model = model_dir / onnx
        tokenizer = model_dir / "tokenizer.json"
        self.fingerprint = f"e5-small:{sha256(model)}:{sha256(tokenizer)}"
        self.counter = Tokenizer.from_file(str(tokenizer))
        self.counter.no_truncation()
        self.counter.no_padding()
        self.tokenizer = Tokenizer.from_file(str(tokenizer))
        self.tokenizer.enable_truncation(max_length=512)
        self.tokenizer.enable_padding(pad_id=self.tokenizer.token_to_id("<pad>"), pad_token="<pad>")
        options = ort.SessionOptions()
        options.intra_op_num_threads = threads
        options.inter_op_num_threads = 1
        self.session = ort.InferenceSession(str(model), sess_options=options, providers=["CPUExecutionProvider"])
        self.inputs = {field.name for field in self.session.get_inputs()}
        if not {"input_ids", "attention_mask"} <= self.inputs:
            raise ValueError(f"Неподдерживаемые входы ONNX: {self.inputs}")

    def encode(self, texts):
        if not texts:
            return []
        encoded = self.tokenizer.encode_batch(texts)
        values = {
            "input_ids": np.asarray([item.ids for item in encoded], dtype=np.int64),
            "attention_mask": np.asarray([item.attention_mask for item in encoded], dtype=np.int64),
            "token_type_ids": np.asarray([item.type_ids for item in encoded], dtype=np.int64),
        }
        (tokens,) = self.session.run(["last_hidden_state"], {name: values[name] for name in self.inputs})
        mask = values["attention_mask"][..., None]
        mean = np.sum(tokens * mask, axis=1) / np.sum(mask, axis=1)
        lengths = np.linalg.norm(mean, axis=1, keepdims=True)
        if mean.shape != (len(texts), DIMENSION) or not np.isfinite(mean).all() or (lengths <= 0).any():
            raise ValueError("Модель вернула неверный размер, ноль или нечисловой вектор")
        return (mean / lengths).astype("<f4")

    def offsets(self, text):
        return self.counter.encode(text, add_special_tokens=False).offsets

    def token_count(self, text):
        return len(self.counter.encode(text).ids)


def segments(e5, passage, max_tokens):
    text = passage["text"]
    offsets = e5.offsets(text)
    if not offsets:
        return
    for first in range(0, len(offsets), max_tokens - LONG_OVERLAP):
        last = min(first + max_tokens, len(offsets))
        start = offsets[first][0]
        end = offsets[last - 1][1]
        if end > start:
            utf16_start = len(text[:start].encode("utf-16-le")) // 2
            utf16_end = utf16_start + len(text[start:end].encode("utf-16-le")) // 2
            yield text[start:end], {
                "passage_id": passage["id"], "start_utf16": utf16_start, "end_utf16": utf16_end,
            }
        if last == len(offsets):
            break


def chunks(e5, article):
    title = article["title"]
    offsets = e5.offsets(title)
    if len(offsets) > TITLE_TOKENS:
        title = title[:offsets[TITLE_TOKENS - 1][1]]
    prefix = f"passage: {title}\n\n"
    room = max(40, CHUNK_TOKENS - e5.token_count(prefix) - 5)
    pending = []
    ordinal = 0

    def size(parts):
        return e5.token_count(prefix + "\n\n".join(value for value, _ in parts))

    def result(parts):
        text = "\n\n".join(value for value, _ in parts) or title
        return {
            "article_id": article["id"], "chunk_id": f'{article["id"]}-v-{ordinal}',
            "text": text, "spans": [span for _, span in parts],
        }, prefix + text

    for passage in article["passages"]:
        if passage["kind"] != "prose":
            continue
        for part in segments(e5, passage, room):
            if pending and size([*pending, part]) > CHUNK_TOKENS:
                yield result(pending)
                ordinal += 1
                previous = pending[-1]
                overlap = previous[1]["passage_id"] != part[1]["passage_id"] and size([previous, part]) <= CHUNK_TOKENS
                pending = [previous] if overlap and size([previous]) <= 96 + e5.token_count(prefix) else []
            pending.append(part)
    if pending or ordinal == 0:
        yield result(pending)


def vector_key(e5, text):
    return hashlib.sha256(f"{e5.fingerprint}\0{text}".encode()).hexdigest()


def build(e5, corpus, output, batch_size):
    output.parent.mkdir(parents=True, exist_ok=True)
    corpus_hash = sha256(corpus)
    cache_file = output.with_suffix(".cache.sqlite")
    count = reused = 0
    start = monotonic()
    temporary = None

    def rows():
        with corpus.open(encoding="utf-8") as source:
            for line in source:
                yield from chunks(e5, json.loads(line))

    try:
        with closing(sqlite3.connect(cache_file)) as cache, NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=output.parent, delete=False
        ) as writer:
            temporary = Path(writer.name)
            cache.execute("CREATE TABLE IF NOT EXISTS embeddings (key TEXT PRIMARY KEY, vector BLOB NOT NULL)")
            header = {"schema": 1, "fingerprint": e5.fingerprint, "dimensions": DIMENSION,
                      "corpus_sha256": corpus_hash, "chunk_tokens": CHUNK_TOKENS}
            writer.write(json.dumps(header, ensure_ascii=False) + "\n")
            stream = rows()
            while batch := list(islice(stream, batch_size)):
                prepared = []
                missing = {}
                for record, text in batch:
                    key = vector_key(e5, text)
                    row = cache.execute("SELECT vector FROM embeddings WHERE key = ?", (key,)).fetchone()
                    if row and len(row[0]) == DIMENSION * 4:
                        vector = np.frombuffer(row[0], dtype="<f4")
                        if not np.isfinite(vector).all() or not math.isclose(float(np.linalg.norm(vector)), 1, abs_tol=1e-4):
                            raise ValueError("Повреждённый вектор в кеше")
                        reused += 1
                    else:
                        vector = None
                        missing[key] = text
                    prepared.append((record, key, vector))
                if missing:
                    encoded = dict(zip(missing, e5.encode(list(missing.values())), strict=True))
                    with cache:
                        cache.executemany("INSERT OR REPLACE INTO embeddings VALUES (?, ?)",
                                          ((key, value.tobytes()) for key, value in encoded.items()))
                else:
                    encoded = {}
                for record, key, vector in prepared:
                    record["vector"] = (encoded[key] if vector is None else vector).tolist()
                    writer.write(json.dumps(record, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n")
                    count += 1
        if count == 0 or sha256(corpus) != corpus_hash:
            raise ValueError("Пустой или изменившийся во время расчёта корпус")
        temporary.replace(output)
    finally:
        if temporary:
            temporary.unlink(missing_ok=True)
    print(json.dumps({"chunks": count, "cache_hits": reused, "seconds": round(monotonic() - start, 2),
                      "peak_rss_kib": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}))


def serve(e5, port):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, body):
            data = json.dumps(body, ensure_ascii=False, allow_nan=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def local(self):
            valid = self.headers.get("Host") in (f"127.0.0.1:{port}", f"localhost:{port}")
            if not valid or self.headers.get("Origin") is not None:
                self.reply(403, {"error": "Ожидается локальный клиент JVM"})
                return False
            return True

        def do_GET(self):
            if not self.local():
                return
            if self.path != "/v1/health":
                self.reply(404, {"error": "Неизвестный маршрут"})
                return
            self.reply(200, {"fingerprint": e5.fingerprint, "dimensions": DIMENSION})

        def do_POST(self):
            if not self.local():
                return
            if self.path != "/v1/embed":
                self.reply(404, {"error": "Неизвестный маршрут"})
                return
            try:
                size = int(self.headers.get("Content-Length", 0))
                if not 0 < size <= 16384 or self.headers.get_content_type() != "application/json":
                    raise ValueError("Нужен JSON размером до 16 КиБ")
                text = json.loads(self.rfile.read(size))["text"]
                if not isinstance(text, str) or not text.strip() or len(text) > 512:
                    raise ValueError("Нужен непустой запрос до 512 символов")
            except (KeyError, ValueError, TypeError) as issue:
                self.reply(400, {"error": str(issue)})
                return
            (vector,) = e5.encode([f"query: {text}"])
            self.reply(200, {"fingerprint": e5.fingerprint, "vector": vector.tolist()})

        def log_message(self, _format, *_args):
            pass

    with HTTPServer(("127.0.0.1", port), Handler) as server:
        print(f"Локальная модель E5 доступна на http://127.0.0.1:{port}", flush=True)
        server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--onnx", default="model.onnx")
    parser.add_argument("--threads", type=int, default=2)
    commands = parser.add_subparsers(dest="command", required=True)
    batch = commands.add_parser("build")
    batch.add_argument("corpus", type=Path)
    batch.add_argument("output", type=Path)
    batch.add_argument("--batch", type=int, default=8)
    service = commands.add_parser("serve")
    service.add_argument("--port", type=int, default=18760)
    args = parser.parse_args()
    if not 1 <= args.threads <= 32:
        parser.error("--threads должен быть от 1 до 32")
    if args.command == "build" and not 1 <= args.batch <= 64:
        parser.error("--batch должен быть от 1 до 64")
    model = E5(args.model_dir, args.onnx, args.threads)
    if args.command == "build":
        build(model, args.corpus, args.output, args.batch)
    else:
        serve(model, args.port)


if __name__ == "__main__":
    main()
