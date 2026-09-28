#!/usr/bin/env python3
"""Reads the `LlmMetadata` protobuf out of a `.litertlm` file's header.

LiteRT-LM keeps everything that describes a model - start/stop tokens, sampler defaults, the Jinja chat
template, the thinking channels, and the `supports_function_calling` flag - in one protobuf section
(`litert.lm.proto.LlmMetadata`) rather than in the FlatBuffer. That protobuf is what the Kotlin
`LlmModelFile` reader has to walk to find the chat template, and what decides whether the runtime
advertises tool use, so this script is the ground truth the Kotlin extraction is checked against.

File layout (LiteRT-LM `schema/core/litertlm_read.cc::ReadHeaderFromLiteRTLM`):

    offset 0   char[8]  magic "LITERTLM"
    offset 8   uint32   major version
    offset 12  uint32   minor version
    offset 16  uint32   patch version
    offset 20  char[4]  padding
    offset 24  uint64   header_end_offset
    offset 32           FlatBuffer (root: LiteRTLMMetaData)

The FlatBuffer's `section_metadata.objects` then lists each section as `(data_type, begin, end)`.
Sections are laid out on 16 KiB block boundaries, so the metadata protobuf is the one typed
`LlmMetadataProto` (5).

Usage:
    python3 bench/llm/litertlm_meta.py MODEL.litertlm [--template-out FILE]
"""
from __future__ import annotations

import argparse
import struct
import sys
from pathlib import Path

#: `AnySectionDataType.LlmMetadataProto` in `schema/core/litertlm_header_schema.fbs`.
LLM_METADATA_PROTO = 5

#: `LlmMetadata` field numbers, from `runtime/proto/llm_metadata.proto`.
FIELDS = {
    1: "start_token",
    2: "stop_tokens",
    3: "prompt_templates",
    4: "sampler_params",
    5: "max_num_tokens",
    6: "llm_model_type",
    7: "jinja_prompt_template",
    8: "channels",
    9: "suppress_tokens",
    10: "kv_cache_init_value",
    11: "supports_thinking",
    12: "supports_function_calling",
    13: "pad_token",
}


def read_sections(buf: bytes) -> list[tuple[int, int, int]]:
    """The `(data_type, begin, end)` triples from the header FlatBuffer's section list."""
    def u32(off: int) -> int:
        return struct.unpack_from("<I", buf, off)[0]

    def i32(off: int) -> int:
        return struct.unpack_from("<i", buf, off)[0]

    def u64(off: int) -> int:
        return struct.unpack_from("<Q", buf, off)[0]

    def field_offsets(table: int) -> list[int]:
        vtable = table - i32(table)
        count = (struct.unpack_from("<H", buf, vtable)[0] - 4) // 2
        return [struct.unpack_from("<H", buf, vtable + 4 + 2 * i)[0] for i in range(count)]

    root = 32 + u32(32)  # FlatBuffer starts after the 32-byte preamble.
    root_fields = field_offsets(root)
    # LiteRTLMMetaData.section_metadata is field 1.
    section_table = root + root_fields[1] + i32(root + root_fields[1])
    vector_field = field_offsets(section_table)[0]
    vector = section_table + vector_field + u32(section_table + vector_field)
    count = u32(vector)

    out = []
    for i in range(count):
        obj = vector + 4 + 4 * i + i32(vector + 4 + 4 * i)
        fields = field_offsets(obj)
        # SectionObject: 0=items, 1=begin_offset, 2=end_offset, 3=data_type
        begin = u64(obj + fields[1]) if fields[1] else 0
        end = u64(obj + fields[2]) if fields[2] else 0
        dtype = buf[obj + fields[3]] if len(fields) > 3 and fields[3] else 0
        out.append((dtype, begin, end))
    return out


def parse_proto(buf: bytes, start: int, end: int) -> list[tuple[int, int, bytes | int]]:
    """Top-level `(field_number, wire_type, payload)` triples of a protobuf message."""
    pos = start
    out: list[tuple[int, int, bytes | int]] = []
    while pos < end:
        tag = 0
        shift = 0
        while True:
            byte = buf[pos]
            pos += 1
            tag |= (byte & 0x7F) << shift
            shift += 7
            if not byte & 0x80:
                break
        field, wire = tag >> 3, tag & 7
        if wire == 0:
            value = 0
            shift = 0
            while True:
                byte = buf[pos]
                pos += 1
                value |= (byte & 0x7F) << shift
                shift += 7
                if not byte & 0x80:
                    break
            out.append((field, wire, value))
        elif wire == 2:
            length = 0
            shift = 0
            while True:
                byte = buf[pos]
                pos += 1
                length |= (byte & 0x7F) << shift
                shift += 7
                if not byte & 0x80:
                    break
            out.append((field, wire, buf[pos:pos + length]))
            pos += length
        elif wire == 5:
            out.append((field, wire, buf[pos:pos + 4]))
            pos += 4
        elif wire == 1:
            out.append((field, wire, buf[pos:pos + 8]))
            pos += 8
        else:
            raise ValueError(f"unsupported wire type {wire} at offset {pos}")
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("model", type=Path)
    ap.add_argument("--template-out", type=Path, default=None)
    args = ap.parse_args()

    with args.model.open("rb") as fh:
        buf = fh.read(64 * 1024 * 1024)

    magic = buf[:8].decode("ascii", "replace")
    major, minor, patch = struct.unpack_from("<III", buf, 8)
    header_end = struct.unpack_from("<Q", buf, 24)[0]
    print(f"file={args.model.name} magic={magic!r} version={major}.{minor}.{patch} "
          f"header_end={header_end}")

    sections = read_sections(buf)
    print("sections:")
    for i, (dtype, begin, end) in enumerate(sections):
        print(f"  [{i}] data_type={dtype} begin={begin} end={end} size={end - begin}")

    meta = next((s for s in sections if s[0] == LLM_METADATA_PROTO), None)
    if meta is None:
        print("no LlmMetadataProto section", file=sys.stderr)
        return 1
    _, begin, end = meta

    template: bytes | None = None
    print("LlmMetadata:")
    for field, wire, payload in parse_proto(buf, begin, end):
        name = FIELDS.get(field, f"field{field}")
        if name == "jinja_prompt_template":
            template = payload if isinstance(payload, bytes) else None
            head = (template or b"")[:60]
            print(f"  {name}: {len(template or b'')} bytes head={head!r}")
        elif name == "channels":
            text = (payload if isinstance(payload, bytes) else b"").decode("utf-8", "replace")
            print(f"  {name}: {text!r}")
        elif wire == 0:
            print(f"  {name}: {payload}")
        elif wire == 2:
            print(f"  {name}: {len(payload)} bytes head={payload[:40]!r}")
        else:
            print(f"  {name}: <wire {wire} {len(payload)}B>")

    if template is None:
        print("\nno jinja_prompt_template: the runtime falls back to PromptTemplates affixes")
        return 0

    text = template.decode("utf-8")
    needle = "tojson(ensure_ascii"
    sites = []
    at = text.find(needle)
    while at >= 0:
        sites.append(at)
        at = text.find(needle, at + 1)
    print(f"\ntemplate: {len(template)} bytes, starts {text[:20]!r}, ends {text[-20:]!r}")
    print(f"tojson(ensure_ascii...) occurrences: {len(sites)} at template offsets {sites}")

    if args.template_out:
        args.template_out.write_bytes(template)
        print(f"wrote {args.template_out}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
