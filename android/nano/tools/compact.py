# /// script
# requires-python = ">=3.11,<3.12"
# dependencies = [
#     "onnx==1.24.0",
#     "numpy==2.4.6",
#     "protobuf==7.37.1",
#     "ml-dtypes==0.7.0",
#     "typing-extensions==4.16.0",
# ]
# ///
"""Repack the pinned Nano ONNX pair. Usage: compact.py SOURCE EMPTY_DESTINATION."""

import argparse
import hashlib
import shutil
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper


def verify(directory, manifest):
    for row in Path(__file__).with_name(manifest).read_text().splitlines():
        expected, name = row.split()
        with (directory / name).open("rb") as source:
            actual = hashlib.file_digest(source, "sha256").hexdigest()
        if actual != expected:
            raise SystemExit(f"Unexpected SHA-256 for {name} ({manifest})")


def convert(path, out):
    model = onnx.load(path)
    graph = model.graph
    consumers = {}
    for node in graph.node:
        for index, name in enumerate(node.input):
            consumers.setdefault(name, []).append((node.op_type, index))
    count = 0
    for weight in list(graph.initializer):
        if weight.data_type != onnx.TensorProto.FLOAT or len(weight.raw_data) < 1 << 20:
            continue
        name = weight.name
        # Per output column (MatMul), channel (Conv) or embedding row (Gather).
        (consumer,) = consumers[name]
        axis = {("MatMul", 1): 1, ("Conv", 1): 0, ("Gather", 0): 0}[consumer]
        x = numpy_helper.to_array(weight)
        axes = tuple(i for i in range(x.ndim) if i != axis)
        scale = np.max(np.abs(x), axis=axes, keepdims=True) / np.float32(127)
        scale[scale == 0] = 1
        q = np.rint(x / scale).clip(-127, 127).astype(np.int8)
        scale = scale.ravel()
        zero = np.zeros(scale.shape, dtype=np.int8)
        inputs = [name + suffix for suffix in (".compact_q", ".compact_scale", ".compact_zp")]
        weight.CopyFrom(numpy_helper.from_array(q, inputs[0]))
        graph.initializer.extend([
            numpy_helper.from_array(scale, inputs[1]),
            numpy_helper.from_array(zero, inputs[2]),
        ])
        # Keep the original operator inputs and computation in floating point.
        graph.node.insert(
            0, helper.make_node("DequantizeLinear", inputs, [name], axis=axis)
        )
        count += 1
    onnx.checker.check_model(model)
    (out / path.name).write_bytes(model.SerializeToString(deterministic=True))
    print(path.name, count, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("src", type=Path)
    parser.add_argument("dst", type=Path)
    args = parser.parse_args()
    args.dst.mkdir(parents=True, exist_ok=True)
    if any(args.dst.iterdir()):
        raise SystemExit("Expected an empty destination")
    verify(args.src, "upstream.sha256")
    for part in ("encoder", "decoder"):
        convert(args.src / f"cohere-{part}.int8.onnx", args.dst)
    shutil.copyfile(args.src / "tokens.txt", args.dst / "tokens.txt")
    verify(args.dst, "compact.sha256")
    print("Verified compact Nano files.")
