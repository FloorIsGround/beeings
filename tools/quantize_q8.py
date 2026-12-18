#!/usr/bin/env python3
"""Convert F32/F16 GGUF v2/v3 models to standard ggml Q8_0 GGUF v3 format.

Zero external dependencies (uses Python standard library only; optionally uses numpy
if installed for faster quantization with bit-identical Q8_0 block encoding).

Standard ggml Q8_0 layout (GGML_TYPE_Q8_0 = 8, block size QK8_0 = 32):
  Each 32-element block is 34 bytes:
    - 2-byte little-endian IEEE-754 float16 scale `d = max(|x|) / 127.0`
    - 32 signed int8 quants `qs[j] = clamp(round_half_away(x[j] / d), -127, 127)`

Norm tensors (`*_norm.weight` and any 1D tensor) remain F32, matching llama.cpp.
"""
from __future__ import annotations

import argparse
import array
import math
import os
import struct
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

MAGIC = b"GGUF"
TYPE_F32 = 0
TYPE_F16 = 1
TYPE_Q8_0 = 8
QK8_0 = 32
Q8_0_BLOCK_BYTES = 34  # 2-byte fp16 scale + 32 int8 quants

# llama.cpp enum llama_ftype
FTYPE_MOSTLY_Q8_0 = 7
QUANTIZATION_VERSION = 2

# GGUF metadata value types
GGUF_TYPE_UINT8 = 0
GGUF_TYPE_INT8 = 1
GGUF_TYPE_UINT16 = 2
GGUF_TYPE_INT16 = 3
GGUF_TYPE_UINT32 = 4
GGUF_TYPE_INT32 = 5
GGUF_TYPE_FLOAT32 = 6
GGUF_TYPE_BOOL = 7
GGUF_TYPE_STRING = 8
GGUF_TYPE_ARRAY = 9
GGUF_TYPE_UINT64 = 10
GGUF_TYPE_INT64 = 11
GGUF_TYPE_FLOAT64 = 12

_SCALAR_SIZES = {
    GGUF_TYPE_UINT8: 1,
    GGUF_TYPE_INT8: 1,
    GGUF_TYPE_UINT16: 2,
    GGUF_TYPE_INT16: 2,
    GGUF_TYPE_UINT32: 4,
    GGUF_TYPE_INT32: 4,
    GGUF_TYPE_FLOAT32: 4,
    GGUF_TYPE_BOOL: 1,
    GGUF_TYPE_UINT64: 8,
    GGUF_TYPE_INT64: 8,
    GGUF_TYPE_FLOAT64: 8,
}

_TYPE_NAMES = {TYPE_F32: "F32", TYPE_F16: "F16", TYPE_Q8_0: "Q8_0"}


def align_up(offset: int, alignment: int) -> int:
    return (offset + alignment - 1) // alignment * alignment


def _skip_value(data: memoryview, off: int, vtype: int) -> int:
    if vtype in _SCALAR_SIZES:
        return off + _SCALAR_SIZES[vtype]
    if vtype == GGUF_TYPE_STRING:
        (length,) = struct.unpack_from("<Q", data, off)
        return off + 8 + length
    if vtype == GGUF_TYPE_ARRAY:
        elem_type, count = struct.unpack_from("<IQ", data, off)
        off += 12
        if elem_type in _SCALAR_SIZES:
            return off + _SCALAR_SIZES[elem_type] * count
        for _ in range(count):
            off = _skip_value(data, off, elem_type)
        return off
    raise ValueError(f"Unsupported GGUF metadata value type: {vtype}")


def _read_string(data: memoryview, off: int) -> tuple[str, int]:
    (length,) = struct.unpack_from("<Q", data, off)
    off += 8
    return bytes(data[off : off + length]).decode("utf-8"), off + length


def _pack_string(s: str) -> bytes:
    raw = s.encode("utf-8")
    return struct.pack("<Q", len(raw)) + raw


def _quantize_chunk_q8_0(raw_floats: bytes) -> bytes:
    """Quantize a byte buffer of little-endian float32s (multiple of 32 floats) to Q8_0."""
    vals = array.array("f")
    vals.frombytes(raw_floats)
    if sys.byteorder != "little":
        vals.byteswap()
    n = len(vals)
    if n % QK8_0 != 0:
        raise ValueError(f"Q8_0 chunk length {n} is not a multiple of {QK8_0}")
    n_blocks = n // QK8_0
    out = bytearray(n_blocks * Q8_0_BLOCK_BYTES)
    pack_block = struct.Struct("<e32b").pack_into
    out_off = 0
    for b in range(0, n, QK8_0):
        blk = vals[b : b + QK8_0]
        # Fast max(|x|) via min/max on the slice
        lo = min(blk)
        hi = max(blk)
        amax = -lo if -lo > hi else hi
        if amax == 0.0:
            # Output buffer is already zero-initialized
            out_off += Q8_0_BLOCK_BYTES
            continue
        d = amax / 127.0
        inv_d = 1.0 / d
        qs = [0] * QK8_0
        for j in range(QK8_0):
            v = blk[j] * inv_d
            # Match C roundf() (half away from zero) + clamp to int8 [-127, 127]
            q = int(v + 0.5) if v >= 0.0 else int(v - 0.5)
            if q > 127:
                q = 127
            elif q < -127:
                q = -127
            qs[j] = q
        pack_block(out, out_off, d, *qs)
        out_off += Q8_0_BLOCK_BYTES
    return bytes(out)


def quantize_f32_to_q8_0(raw_floats: bytes, pool: ProcessPoolExecutor | None = None) -> bytes:
    """Quantize little-endian float32 tensor bytes into standard ggml Q8_0 bytes."""
    n_floats = len(raw_floats) // 4
    if n_floats % QK8_0 != 0:
        raise ValueError(f"Tensor element count {n_floats} is not divisible by {QK8_0}")
    # Optional numpy fast path if installed (exact same math as pure-stdlib path).
    try:
        import numpy as np  # type: ignore

        x = np.frombuffer(raw_floats, dtype="<f4").reshape(-1, QK8_0)
        amax = np.max(np.abs(x), axis=1)
        d = amax / np.float32(127.0)
        inv_d = np.where(d != 0.0, np.float32(1.0) / d, np.float32(0.0))
        scaled = x * inv_d[:, None]
        # Match C roundf() (half away from zero)
        qs = np.where(scaled >= 0.0, np.floor(scaled + 0.5), np.ceil(scaled - 0.5))
        qs = np.clip(qs, -127, 127).astype(np.int8)
        d16 = d.astype("<f2")
        out = np.empty((x.shape[0], Q8_0_BLOCK_BYTES), dtype=np.uint8)
        out[:, :2] = d16.view(np.uint8).reshape(-1, 2)
        out[:, 2:] = qs.view(np.uint8)
        return out.tobytes()
    except ImportError:
        pass

    # Pure-stdlib path (parallelize large tensors across worker processes when available).
    chunk_blocks = 8192  # 8192 blocks * 32 floats * 4 bytes = 1 MiB
    chunk_bytes = chunk_blocks * QK8_0 * 4
    if pool is None or len(raw_floats) <= chunk_bytes:
        return _quantize_chunk_q8_0(raw_floats)
    chunks = [raw_floats[i : i + chunk_bytes] for i in range(0, len(raw_floats), chunk_bytes)]
    return b"".join(pool.map(_quantize_chunk_q8_0, chunks))


def quantize_f32_to_f16(raw_floats: bytes) -> bytes:
    """Convert little-endian float32 tensor bytes to IEEE-754 float16 bytes."""
    vals = array.array("f")
    vals.frombytes(raw_floats)
    if sys.byteorder != "little":
        vals.byteswap()
    return struct.pack(f"<{len(vals)}e", *vals)


def dequantize_f16_to_f32(raw_f16: bytes) -> bytes:
    """Convert little-endian IEEE-754 float16 tensor bytes to little-endian float32 bytes."""
    n = len(raw_f16) // 2
    vals = struct.unpack(f"<{n}e", raw_f16)
    arr = array.array("f", vals)
    if sys.byteorder != "little":
        arr.byteswap()
    return arr.tobytes()


def should_quantize_tensor(name: str, shape: tuple[int, ...], embd_type: str, output_type: str) -> int:
    """Return the target ggml tensor type for a tensor."""
    if len(shape) < 2:
        return TYPE_F32
    if name.endswith("_norm.weight") or "norm" in name:
        return TYPE_F32
    ne0 = shape[0]
    if name == "token_embd.weight":
        if embd_type == "f32":
            return TYPE_F32
        if embd_type == "f16":
            return TYPE_F16
        return TYPE_Q8_0 if ne0 % QK8_0 == 0 else TYPE_F32
    if name == "output.weight":
        if output_type == "f32":
            return TYPE_F32
        if output_type == "f16":
            return TYPE_F16
        return TYPE_Q8_0 if ne0 % QK8_0 == 0 else TYPE_F32
    return TYPE_Q8_0 if ne0 % QK8_0 == 0 else TYPE_F32


def convert_gguf(
    src_path: Path,
    dst_path: Path,
    embd_type: str = "q8_0",
    output_type: str = "q8_0",
    workers: int | None = None,
    verbose: bool = True,
) -> dict[str, int]:
    raw = src_path.read_bytes()
    mv = memoryview(raw)
    if mv[:4] != MAGIC:
        raise ValueError(f"{src_path} is not a GGUF file")
    version, tensor_count, kv_count = struct.unpack_from("<IQQ", mv, 4)
    if version not in (2, 3):
        raise ValueError(f"Unsupported GGUF version: {version}")

    off = 24
    alignment = 32
    kv_entries: list[tuple[str, bytes]] = []
    seen_file_type = False
    seen_quant_ver = False

    for _ in range(kv_count):
        key_start = off
        key, off = _read_string(mv, off)
        (vtype,) = struct.unpack_from("<I", mv, off)
        val_start = off + 4
        val_end = _skip_value(mv, val_start, vtype)
        if key == "general.alignment" and vtype in (GGUF_TYPE_UINT32, GGUF_TYPE_INT32, GGUF_TYPE_UINT64):
            fmt = {GGUF_TYPE_UINT32: "<I", GGUF_TYPE_INT32: "<i", GGUF_TYPE_UINT64: "<Q"}[vtype]
            (alignment,) = struct.unpack_from(fmt, mv, val_start)
        if key == "general.file_type":
            entry_bytes = _pack_string(key) + struct.pack("<II", GGUF_TYPE_UINT32, FTYPE_MOSTLY_Q8_0)
            seen_file_type = True
        elif key == "general.quantization_version":
            entry_bytes = _pack_string(key) + struct.pack("<II", GGUF_TYPE_UINT32, QUANTIZATION_VERSION)
            seen_quant_ver = True
        else:
            entry_bytes = bytes(mv[key_start:val_end])
        kv_entries.append((key, entry_bytes))
        off = val_end

    if not seen_file_type:
        kv_entries.append(
            ("general.file_type", _pack_string("general.file_type") + struct.pack("<II", GGUF_TYPE_UINT32, FTYPE_MOSTLY_Q8_0))
        )
    if not seen_quant_ver:
        kv_entries.append(
            (
                "general.quantization_version",
                _pack_string("general.quantization_version")
                + struct.pack("<II", GGUF_TYPE_UINT32, QUANTIZATION_VERSION),
            )
        )

    tensors: list[tuple[str, tuple[int, ...], int, int]] = []
    for _ in range(tensor_count):
        name, off = _read_string(mv, off)
        (ndims,) = struct.unpack_from("<I", mv, off)
        off += 4
        shape = struct.unpack_from(f"<{ndims}Q", mv, off)
        off += 8 * ndims
        ttype, toff = struct.unpack_from("<IQ", mv, off)
        off += 12
        tensors.append((name, shape, ttype, toff))

    data_start = align_up(off, alignment)

    # Convert tensors
    n_workers = workers if workers is not None else min(os.cpu_count() or 1, 8)
    pool = ProcessPoolExecutor(max_workers=n_workers) if n_workers > 1 else None
    new_tensors: list[tuple[str, tuple[int, ...], int, int, bytes]] = []
    rel_offset = 0
    counts_by_type = {TYPE_F32: 0, TYPE_F16: 0, TYPE_Q8_0: 0}

    try:
        for name, shape, src_type, src_off in tensors:
            n_elem = math.prod(shape)
            src_abs = data_start + src_off
            if src_type == TYPE_F32:
                src_bytes = bytes(mv[src_abs : src_abs + n_elem * 4])
            elif src_type == TYPE_F16:
                src_bytes = dequantize_f16_to_f32(bytes(mv[src_abs : src_abs + n_elem * 2]))
            elif src_type == TYPE_Q8_0:
                n_bytes = (n_elem // QK8_0) * Q8_0_BLOCK_BYTES
                dst_bytes = bytes(mv[src_abs : src_abs + n_bytes])
                rel_offset = align_up(rel_offset, alignment)
                new_tensors.append((name, shape, TYPE_Q8_0, rel_offset, dst_bytes))
                rel_offset += len(dst_bytes)
                counts_by_type[TYPE_Q8_0] += 1
                continue
            else:
                raise ValueError(f"Tensor {name} has unsupported source type {src_type}")

            dst_type = should_quantize_tensor(name, shape, embd_type, output_type)
            if dst_type == TYPE_Q8_0:
                dst_bytes = quantize_f32_to_q8_0(src_bytes, pool=pool)
            elif dst_type == TYPE_F16:
                dst_bytes = quantize_f32_to_f16(src_bytes)
            else:
                dst_bytes = src_bytes

            rel_offset = align_up(rel_offset, alignment)
            new_tensors.append((name, shape, dst_type, rel_offset, dst_bytes))
            rel_offset += len(dst_bytes)
            counts_by_type[dst_type] += 1
    finally:
        if pool is not None:
            pool.shutdown()

    # Assemble GGUF v3 file
    header = bytearray()
    header += MAGIC
    header += struct.pack("<IQQ", 3, len(new_tensors), len(kv_entries))
    for _, entry_bytes in kv_entries:
        header += entry_bytes
    for name, shape, dst_type, toff, _ in new_tensors:
        header += _pack_string(name)
        header += struct.pack("<I", len(shape))
        header += struct.pack(f"<{len(shape)}Q", *shape)
        header += struct.pack("<IQ", dst_type, toff)

    dst_data_start = align_up(len(header), alignment)
    header += b"\x00" * (dst_data_start - len(header))

    dst_path.parent.mkdir(parents=True, exist_ok=True)
    with dst_path.open("wb") as f:
        f.write(header)
        written = 0
        for _, _, _, toff, payload in new_tensors:
            if toff > written:
                f.write(b"\x00" * (toff - written))
                written = toff
            f.write(payload)
            written += len(payload)

    dst_size = dst_path.stat().st_size
    if verbose:
        ratio = len(raw) / dst_size if dst_size else 0.0
        print(
            f"{src_path.name} -> {dst_path.name}: "
            f"{len(raw):,} B -> {dst_size:,} B ({ratio:.2f}x smaller) | "
            f"tensors: Q8_0={counts_by_type[TYPE_Q8_0]}, F16={counts_by_type[TYPE_F16]}, F32={counts_by_type[TYPE_F32]}"
        )
    return {"src_bytes": len(raw), "dst_bytes": dst_size, **counts_by_type}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Quantize F32/F16 GGUF models to standard ggml Q8_0 GGUF v3.")
    parser.add_argument("input", type=Path, help="Input F32/F16 .gguf file")
    parser.add_argument("output", type=Path, help="Output Q8_0 .gguf file")
    parser.add_argument(
        "--embd-type",
        choices=("q8_0", "f16", "f32"),
        default="q8_0",
        help="Target type for token_embd.weight (default: q8_0)",
    )
    parser.add_argument(
        "--output-type",
        choices=("q8_0", "f16", "f32"),
        default="q8_0",
        help="Target type for output.weight (default: q8_0)",
    )
    parser.add_argument("--workers", type=int, default=None, help="Worker processes for pure-Python quantization")
    parser.add_argument("-q", "--quiet", action="store_true", help="Suppress summary output")
    args = parser.parse_args(argv)

    convert_gguf(
        args.input,
        args.output,
        embd_type=args.embd_type,
        output_type=args.output_type,
        workers=args.workers,
        verbose=not args.quiet,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
