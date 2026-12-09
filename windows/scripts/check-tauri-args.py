#!/usr/bin/env python3
"""Regression guard: Tauri 2 command-arg casing (bug updater v1.0.22/v1.0.23).

Tauri 2 menerapkan camelCase pada NAMA PARAMETER command top-level.
Frontend (windows/src/main.ts) WAJIB mengirim key camelCase untuk
parameter multi-kata; field struct BERSARANG memakai nama Rust apa adanya
(snake_case) kecuali struct itu punya serde rename_all.

Contoh bug yang ditangkap guard ini:
  Rust:  download_update(url: String, asset_name: String)
  TS lama: invoke("download_update", { url, asset_name })   -> SALAH
  TS baru: invoke("download_update", { url, assetName })    -> BENAR

Guard ini membandingkan secara statis:
  1. Setiap invoke("cmd", {...}) di main.ts -- key top-level.
  2. Setiap #[tauri::command] fn di src-tauri/src/lib.rs -- parameter
     (kecuali AppHandle/State), key yang diharapkan = camelCase(param).
  3. Objek bersarang yang berupa literal di main.ts (input: {...} dan
     members.push({...})) melawan field struct Rust yang bersangkutan.

Keluar 0 bila semua cocok; keluar 1 sambil mencetak ketidakcocokan.
Jalankan dari mana saja: root repo dihitung dari lokasi script ini.
Dipakai di CI (.github/workflows/build-windows.yml).
"""

import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
LIB_RS = REPO / "windows" / "src-tauri" / "src" / "lib.rs"
STORE_RS = REPO / "windows" / "src-tauri" / "src" / "store.rs"
COOKIES_RS = REPO / "windows" / "src-tauri" / "src" / "cookies.rs"
MAIN_TS = REPO / "windows" / "src" / "main.ts"

# Command -> struct Rust untuk argumen bersarang `input: {...}`.
NESTED_STRUCT = {
    "send_room_message": ("SendMessageInput", LIB_RS),
    "decide_approval": ("DecideApprovalInput", LIB_RS),
}
STRUCT_FILES = {
    "SendMessageInput": LIB_RS,
    "DecideApprovalInput": LIB_RS,
    "MemberInput": LIB_RS,
    "Settings": STORE_RS,
    "WebviewRect": COOKIES_RS,
}


def snake_to_camel(name: str) -> str:
    parts = name.split("_")
    return parts[0] + "".join(p[:1].upper() + p[1:] for p in parts[1:])


def extract_balanced(text: str, start: int) -> tuple[str, int]:
    """Ambil objek {...} mulai dari indeks '{'; kembalikan (isi_dalam, indeks_setelah_'}')."""
    assert text[start] == "{"
    depth = 0
    i = start
    in_str = None
    esc = False
    while i < len(text):
        c = text[i]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == in_str:
                in_str = None
        else:
            if c in "\"'`":
                in_str = c
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    return text[start + 1 : i], i + 1
        i += 1
    raise ValueError("kurung kurawal tidak seimbang")


def split_top_commas(s: str) -> list[str]:
    """Pisah string pada koma depth-0 (abaikan koma di dalam <...>)."""
    parts: list[str] = []
    depth_angle = 0
    cur: list[str] = []
    for c in s:
        if c == "<":
            depth_angle += 1
        elif c == ">":
            depth_angle -= 1
        elif c == "," and depth_angle == 0:
            parts.append("".join(cur))
            cur = []
            continue
        cur.append(c)
    parts.append("".join(cur))
    return parts


def top_level_keys(obj_inner: str) -> list[str]:
    """Key depth-1 dari isi objek: `key:` eksplisit atau shorthand `{ id }`.

    State machine: setelah `key:` nilai dilewati utuh (sampai koma depth-0),
    sehingga identifier di DALAM nilai (mis. `room.id`, `replyTo?.x`)
    tidak pernah dikira key.
    """
    keys: list[str] = []
    n = len(obj_inner)
    ident = re.compile(r"[A-Za-z_$][A-Za-z0-9_$]*")

    def skip_ws(j: int) -> int:
        while j < n and obj_inner[j] in " \t\n\r":
            j += 1
        return j

    def skip_value(j: int) -> int:
        depth = 0
        in_str = None
        esc = False
        while j < n:
            c = obj_inner[j]
            if in_str:
                if esc:
                    esc = False
                elif c == "\\":
                    esc = True
                elif c == in_str:
                    in_str = None
                j += 1
                continue
            if c in "\"'`":
                in_str = c
                j += 1
                continue
            if c in "{[(":
                depth += 1
            elif c in "}])":
                if depth == 0:
                    return j
                depth -= 1
            elif c == "," and depth == 0:
                return j
            j += 1
        return j

    i = 0
    while True:
        i = skip_ws(i)
        if i >= n or obj_inner[i] == "}":
            break
        m = ident.match(obj_inner, i)
        if not m:
            i = skip_value(i)
            if i < n and obj_inner[i] == ",":
                i += 1
            continue
        word = m.group(0)
        j = skip_ws(m.end())
        if j < n and obj_inner[j] == ":":
            keys.append(word)
            i = skip_value(j + 1)
        else:
            keys.append(word)  # shorthand: diikuti koma / akhir objek
            i = j
        i = skip_ws(i)
        if i < n and obj_inner[i] == ",":
            i += 1
    return keys


def find_nested_object(obj_inner: str, key: str) -> str | None:
    """Ambil isi objek bersarang `key: {...}` pada depth-1 (atau None)."""
    depth = 0
    i = 0
    in_str = None
    esc = False
    ident = re.compile(r"[A-Za-z_$][A-Za-z0-9_$]*")
    while i < len(obj_inner):
        c = obj_inner[i]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == in_str:
                in_str = None
            i += 1
            continue
        if c in "\"'`":
            in_str = c
            i += 1
            continue
        if c in "{[":
            depth += 1
            i += 1
            continue
        if c in "}]":
            depth -= 1
            i += 1
            continue
        if depth == 0:
            m = ident.match(obj_inner, i)
            if m and m.group(0) == key:
                j = m.end()
                while j < len(obj_inner) and obj_inner[j] in " \t\n":
                    j += 1
                if j < len(obj_inner) and obj_inner[j] == ":":
                    j += 1
                    while j < len(obj_inner) and obj_inner[j] in " \t\n":
                        j += 1
                    if j < len(obj_inner) and obj_inner[j] == "{":
                        inner, _ = extract_balanced(obj_inner, j)
                        return inner
                i = m.end()
                continue
        i += 1
    return None


def parse_rust_commands(lib: str) -> dict[str, list[str]]:
    """Nama command -> daftar nama parameter (tanpa AppHandle/State)."""
    commands: dict[str, list[str]] = {}
    # #[tauri::command] ... async fn name(params) — param bisa multi-baris.
    for m in re.finditer(r"#\[tauri::command\]\s*\nasync fn (\w+)\s*\(", lib):
        name = m.group(1)
        start = m.end() - 1  # posisi '('
        depth = 0
        i = start
        while i < len(lib):
            if lib[i] == "(":
                depth += 1
            elif lib[i] == ")":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        params_raw = lib[start + 1 : i]
        params: list[str] = []
        for part in split_top_commas(params_raw):
            part = part.strip()
            if not part or ":" not in part:
                continue
            pname = part.split(":", 1)[0].strip()
            if pname in ("app", "state"):
                continue
            params.append(pname)
        commands[name] = params
    return commands


def parse_rust_struct(path: Path, struct_name: str) -> dict[str, bool]:
    """Nama struct -> {field: required?}; required = tanpa #[serde(default)] dan bukan Option<...>."""
    text = path.read_text(encoding="utf-8")
    m = re.search(r"pub struct " + re.escape(struct_name) + r"\s*\{(.*?)\n\}", text, re.S)
    if not m:
        raise ValueError(f"struct {struct_name} tidak ditemukan di {path}")
    body = m.group(1)
    fields: dict[str, bool] = {}
    pending_default = False
    for line in body.splitlines():
        line = line.strip()
        if line.startswith("#[serde"):
            pending_default = "default" in line
            continue
        fm = re.match(r"pub (\w+)\s*:\s*(.+?),\s*$", line)
        if fm:
            fname, ftype = fm.group(1), fm.group(2).strip()
            required = (not pending_default) and (not ftype.startswith("Option<"))
            fields[fname] = required
        pending_default = False
    return fields


def parse_ts_invokes(ts: str) -> list[tuple[str, list[str] | None, str]]:
    """(nama_command, key_top_level_atau_None, isi_objek_atau_'')."""
    out = []
    for m in re.finditer(r"invoke(?:<[^>]*>)?\(\s*\"([^\"]+)\"", ts):
        name = m.group(1)
        i = m.end()
        while i < len(ts) and ts[i] in " \t\n":
            i += 1
        if i < len(ts) and ts[i] == ",":
            i += 1
            while i < len(ts) and ts[i] in " \t\n":
                i += 1
            if i < len(ts) and ts[i] == "{":
                inner, _ = extract_balanced(ts, i)
                out.append((name, top_level_keys(inner), inner))
                continue
        out.append((name, None, ""))
    return out


def main() -> int:
    errors: list[str] = []
    lib = LIB_RS.read_text(encoding="utf-8")
    ts = MAIN_TS.read_text(encoding="utf-8")
    commands = parse_rust_commands(lib)
    invokes = parse_ts_invokes(ts)

    struct_cache: dict[str, dict[str, bool]] = {}

    def struct_fields(sname: str) -> dict[str, bool]:
        if sname not in struct_cache:
            struct_cache[sname] = parse_rust_struct(STRUCT_FILES[sname], sname)
        return struct_cache[sname]

    for name, keys, inner in invokes:
        if name not in commands:
            errors.append(f"invoke(\"{name}\") tidak punya #[tauri::command] di lib.rs")
            continue
        if keys is None:
            if commands[name]:
                errors.append(
                    f"invoke(\"{name}\") tanpa argumen, padahal Rust mengharapkan {commands[name]}"
                )
            continue
        expected = [snake_to_camel(p) for p in commands[name]]
        missing = [k for k in expected if k not in keys]
        extra = [k for k in keys if k not in expected]
        if missing or extra:
            errors.append(
                f"invoke(\"{name}\"): key salah — hilang {missing}, berlebih {extra}; "
                f"Rust mengharapkan {expected} (dari parameter {[p for p in commands[name]]}), "
                f"frontend mengirim {keys}"
            )
        # Objek bersarang berupa literal.
        if name in NESTED_STRUCT:
            sname, _ = NESTED_STRUCT[name]
            nested = find_nested_object(inner, "input")
            if nested is None:
                errors.append(f"invoke(\"{name}\"): objek bersarang `input:` tidak ditemukan")
            else:
                fields = struct_fields(sname)
                nkeys = top_level_keys(nested)
                bad = [k for k in nkeys if k not in fields]
                miss_req = [f for f, req in fields.items() if req and f not in nkeys]
                if bad or miss_req:
                    errors.append(
                        f"invoke(\"{name}\") input: field salah — tidak dikenal {bad}, "
                        f"wajib hilang {miss_req}; struct {sname} = {sorted(fields)}"
                    )

    # members.push({...}) melawan MemberInput.
    for m in re.finditer(r"members\.push\(\s*\{", ts):
        inner, _ = extract_balanced(ts, m.end() - 1)
        keys = top_level_keys(inner)
        fields = struct_fields("MemberInput")
        bad = [k for k in keys if k not in fields]
        miss_req = [f for f, req in fields.items() if req and f not in keys]
        if bad or miss_req:
            errors.append(
                f"members.push: field salah — tidak dikenal {bad}, wajib hilang {miss_req}; "
                f"struct MemberInput = {sorted(fields)}"
            )

    if errors:
        print(f"check-tauri-args: {len(errors)} KETIDAKCOCOKAN (command Tauri vs invoke TS):")
        for e in errors:
            print(f"  - {e}")
        return 1
    print(
        f"check-tauri-args: OK — {len(invokes)} invoke cocok dengan {len(commands)} command "
        f"(top-level camelCase + field bersarang snake_case)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
