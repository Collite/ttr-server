# SPDX-License-Identifier: Apache-2.0
"""One approved local recipe call in the isolated worker's stdin/stdout process."""

import base64
import hashlib
import json
import os
import re
import socket
import sys
from pathlib import Path

MAX_FRAME = 1_048_576
MAX_REQUEST = 3 * MAX_FRAME
MAX_ROWS = 1024
RUNTIME_ENV = {"HOME", "HOSTNAME", "LC_CTYPE", "OMP_NUM_THREADS", "POLARS_MAX_THREADS"}
RUNTIME_MOUNTS = {"/etc/hostname", "/etc/hosts", "/etc/passwd", "/etc/group", "/run/.containerenv", "/run/secrets"}
KERNEL_FS = {"cgroup2", "devpts", "devtmpfs", "mqueue", "proc", "sysfs", "tmpfs"}


def require_confinement() -> None:
    # Podman may populate /run/secrets by default. Require the explicit empty mask and reject extra mounts.
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        mount, filesystem = line.split(" - ", 1)
        _, _, _, _, target, options, *_ = mount.split()
        if target == "/":
            if "ro" not in options.split(","):
                raise RuntimeError("writable root")
        elif target not in RUNTIME_MOUNTS:
            kernel_path = any(target == root or target.startswith(root + "/") for root in ("/dev", "/proc", "/sys"))
            if not kernel_path or filesystem.split()[0] not in KERNEL_FS:
                raise RuntimeError("extra mount")
    if not Path("/run/secrets").is_mount() or any(Path("/run/secrets").iterdir()):
        raise RuntimeError("unmasked secrets directory")
    if os.environ.keys() - RUNTIME_ENV or {name for _, name in socket.if_nameindex()} - {"lo"}:
        raise RuntimeError("ambient environment or network")

    status = dict(line.split(":", 1) for line in Path("/proc/self/status").read_text().splitlines() if ":" in line)
    if (
        os.geteuid() != 65532
        or status["NoNewPrivs"].strip() != "1"
        or status["Seccomp"].strip() != "2"
        or int(status["CapEff"], 16)
    ):
        raise RuntimeError("process privileges")
    cgroup = Path("/sys/fs/cgroup")
    quota, period = map(int, (cgroup / "cpu.max").read_text().split())
    if (
        int((cgroup / "memory.max").read_text()) > 256 * MAX_FRAME
        or int((cgroup / "pids.max").read_text()) > 32
        or quota > period
    ):
        raise RuntimeError("resource limits")


def validate_request(request: dict) -> bytes:
    if type(request) is not dict or set(request) != {
        "version", "inputName", "outputName", "body", "bodyHash",
        "inputFields", "outputFields", "keys", "input", "budgetMillis",
    }:
        raise ValueError("request fields")
    if type(request["version"]) is not int or request["version"] != 1:
        raise ValueError("request version")
    if type(request["budgetMillis"]) is not int or not 1 <= request["budgetMillis"] <= 30_000:
        raise ValueError("request budget")
    for name in (request["inputName"], request["outputName"]):
        if not isinstance(name, str) or re.fullmatch(r"[A-Za-z_][A-Za-z_0-9]{0,127}", name) is None:
            raise ValueError("port name")

    body = request["body"].encode("utf-8")
    if not 0 < len(body) <= MAX_FRAME or request["bodyHash"] != "sha256:" + hashlib.sha256(body).hexdigest():
        raise ValueError("body integrity")
    keys = request["keys"]
    if not isinstance(keys, list) or not keys or len(set(keys)) != len(keys):
        raise ValueError("keys")
    for fields in (request["inputFields"], request["outputFields"]):
        if not isinstance(fields, list) or not 1 <= len(fields) <= 32:
            raise ValueError("fields")
        names = set()
        for field in fields:
            name = field["name"]
            if (
                set(field) != {"name", "type", "physical", "required", "nullable"}
                or not isinstance(name, str) or not name or len(name) > 128 or name in names
                or field["required"] is not True or type(field["nullable"]) is not bool
                or (field["physical"], field["type"]) not in {("int64", "integer"), ("float64", "double")}
                or (name in keys and (field["nullable"] or field["physical"] != "int64"))
            ):
                raise ValueError("field declaration")
            names.add(name)
        if not names.issuperset(keys):
            raise ValueError("key fields")

    data = base64.b64decode(request["input"], validate=True)
    if not 0 < len(data) <= MAX_FRAME:
        raise ValueError("input size")
    return data


def keys_of(table, schema, keys: list[str]) -> set[tuple]:
    import pyarrow as pa
    import pyarrow.compute as pc

    if table.column_names != schema.names or len(table) > MAX_ROWS:
        raise ValueError("frame shape")
    for column, field in zip(table.columns, schema, strict=True):
        if column.type != field.type or (not field.nullable and column.null_count):
            raise ValueError("frame type")
        if pa.types.is_floating(field.type) and pc.all(pc.is_finite(column)).as_py() is False:
            raise ValueError("nonfinite float")
    key_values = {tuple(row[key] for key in keys) for row in table.select(keys).to_pylist()}
    if len(key_values) != len(table):
        raise ValueError("duplicate key")
    return key_values


def run(request: dict) -> bytes:
    import polars as pl
    import pyarrow as pa

    types = {"int64": pa.int64(), "float64": pa.float64()}

    def declared(fields):
        return pa.schema(
            [pa.field(field["name"], types[field["physical"]], nullable=field["nullable"]) for field in fields]
        )

    data = validate_request(request)
    source = pa.BufferReader(data)
    schema = declared(request["inputFields"])
    with pa.ipc.open_stream(source) as ipc:
        if not ipc.schema.equals(schema):
            raise ValueError("input schema")
        batches = []
        rows = 0
        for batch in ipc:
            rows += batch.num_rows
            if rows > MAX_ROWS:
                raise ValueError("input rows")
            batches.append(batch)
    if source.tell() != len(data):
        raise ValueError("trailing input bytes")
    frame = pa.Table.from_batches(batches, schema)
    keys = request["keys"]
    input_keys = keys_of(frame, schema, keys)

    local = {"pl": pl, "inputs": {request["inputName"]: pl.from_arrow(frame)}}
    exec(compile(request["body"], "<approved-recipe>", "exec"), local)
    output_name = request["outputName"]
    outputs = local["outputs"]
    if (
        not isinstance(outputs, dict)
        or set(outputs) != {output_name}
        or not isinstance(outputs[output_name], pl.DataFrame)
    ):
        raise ValueError("output ports")

    result = outputs[output_name].to_arrow()
    schema = declared(request["outputFields"])
    if keys_of(result, schema, keys) != input_keys:
        raise ValueError("output keys")
    result = pa.Table.from_arrays(result.columns, schema=schema)
    sink = pa.BufferOutputStream()
    with pa.ipc.new_stream(sink, schema) as ipc:
        ipc.write_table(result)
    encoded = sink.getvalue()
    if encoded.size > MAX_FRAME:
        raise ValueError("output size")
    return encoded.to_pybytes()


def main() -> int:
    try:
        require_confinement()
        if sys.argv[1:] == ["--probe"]:
            sys.stdout.buffer.write(b"confined\n")
            return 0
        if sys.argv[1:]:
            raise ValueError("unexpected worker arguments")
        request = sys.stdin.buffer.read(MAX_REQUEST + 1)
        if not 0 < len(request) <= MAX_REQUEST:
            raise ValueError("request size")
        sys.stdout.buffer.write(run(json.loads(request)))
    except Exception:
        print("local foreign worker refused the request", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
