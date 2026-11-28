#!/usr/bin/env python3
"""Score query–passage pairs with the local BGE reranker ONNX export."""

import argparse
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

from e5 import sha256


class Reranker:
    def __init__(self, directory, threads, batch_size):
        weights = directory / "model_int8.onnx"
        tokenizer_file = directory / "tokenizer.json"
        self.fingerprint = f"bge-reranker-v2-m3-int8:{sha256(weights)}:{sha256(tokenizer_file)}"
        self.tokenizer = Tokenizer.from_file(str(tokenizer_file))
        self.tokenizer.enable_truncation(max_length=384)
        self.tokenizer.enable_padding(pad_id=self.tokenizer.token_to_id("<pad>"), pad_token="<pad>")
        options = ort.SessionOptions()
        options.intra_op_num_threads = threads
        options.inter_op_num_threads = 1
        self.session = ort.InferenceSession(str(weights), sess_options=options, providers=["CPUExecutionProvider"])
        self.inputs = {field.name for field in self.session.get_inputs()}
        self.batch_size = batch_size

    def score(self, query, passages):
        answer = []
        for offset in range(0, len(passages), self.batch_size):
            batch = passages[offset:offset + self.batch_size]
            rows = self.tokenizer.encode_batch([(query, passage) for passage in batch])
            tensors = {
                "input_ids": np.asarray([row.ids for row in rows], dtype=np.int64),
                "attention_mask": np.asarray([row.attention_mask for row in rows], dtype=np.int64),
                "token_type_ids": np.asarray([row.type_ids for row in rows], dtype=np.int64),
            }
            (logits,) = self.session.run(["logits"], {name: tensors[name] for name in self.inputs})
            if logits.shape != (len(batch), 1) or not np.isfinite(logits).all():
                raise ValueError("Реранкер вернул неверные оценки")
            answer.extend(float(score) for score in logits[:, 0])
        return answer


def serve(reranker, port):
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(10)

        def reply(self, status, result):
            payload = json.dumps(result, ensure_ascii=False, allow_nan=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def local(self):
            allowed = self.headers.get("Host") in (f"127.0.0.1:{port}", f"localhost:{port}")
            if not allowed or self.headers.get("Origin") is not None:
                self.reply(403, {"error": "Ожидается локальный клиент JVM"})
                return False
            return True

        def do_GET(self):
            if self.local():
                if self.path == "/v1/health":
                    self.reply(200, {"fingerprint": reranker.fingerprint})
                else:
                    self.reply(404, {"error": "Неизвестный маршрут"})

        def do_POST(self):
            if not self.local():
                return
            if self.path != "/v1/rerank":
                self.reply(404, {"error": "Неизвестный маршрут"})
                return
            try:
                size = int(self.headers.get("Content-Length", 0))
                if not 0 < size <= 350000 or self.headers.get_content_type() != "application/json":
                    raise ValueError("Ожидается JSON размером до 350000 байт")
                request = json.loads(self.rfile.read(size))
                query = request["query"]
                passages = request["passages"]
                if not isinstance(query, str) or not query.strip() or len(query) > 512:
                    raise ValueError("Ожидается непустой запрос до 512 символов")
                if not isinstance(passages, list) or not 1 <= len(passages) <= 50 or not all(
                    isinstance(item, str) and item.strip() and len(item) <= 2000 for item in passages
                ):
                    raise ValueError("Нужно от 1 до 50 фрагментов длиной до 2000 символов")
            except (KeyError, TypeError, ValueError) as issue:
                self.reply(400, {"error": str(issue)})
                return
            scores = reranker.score(query, passages)
            self.reply(200, {"fingerprint": reranker.fingerprint, "scores": scores})

        def log_message(self, _format, *_args):
            pass

    with HTTPServer(("127.0.0.1", port), Handler) as server:
        print(f"Локальный реранкер доступен на http://127.0.0.1:{port}", flush=True)
        server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--port", type=int, default=18761)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--batch", type=int, default=8)
    args = parser.parse_args()
    if not 1 <= args.threads <= 32 or not 1 <= args.batch <= 16 or not 1 <= args.port <= 65535:
        parser.error("Проверьте порт, число потоков (1–32) и размер пакета (1–16)")
    serve(Reranker(args.model_dir, args.threads, args.batch), args.port)


if __name__ == "__main__":
    main()
